package org.imtp.server.service;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.idwork.SnowflakeIdWorker;
import org.imtp.common.packet.ChatMessagePacket;
import org.imtp.common.response.Result;
import org.imtp.server.config.RedisKey;
import org.imtp.server.restclient.ChatApi;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * 全局消息 ID（msgId）、会话递增序号（seq）与客户端 ackId 幂等去重服务
 *
 * 热路径合并为单次原子 Lua 脚本（1 次 Redis RTT 完成查重 + INCR + 写入去重键），
 * 彻底避免多次远端 Redis 往返与并发竞态。
 */
@Slf4j
@Service
public class MessageSequenceService {

    public record AssignedMeta(long msgId, long seq, boolean duplicate) {
    }

    private static final long DEDUP_TTL_SECONDS = 300L;
    private static final Duration SEQ_LOCK_TTL = Duration.ofSeconds(5);
    private static final int MAX_LOCK_RETRIES = 20;

    /**
     * KEYS[1] = dedupKey（无 ackId 时为空串 ""），KEYS[2] = seqKey
     * ARGV[1] = candidateMsgId，ARGV[2] = dedupTtlSeconds
     * 返回值：
     * - "DUP:<msgId>:<seq>" 命中去重
     * - "OK:<msgId>:<seq>" 新分配成功
     * - "MISS" seqKey 不存在，需回源 DB 初始化
     */
    private static final DefaultRedisScript<String> ASSIGN_OR_REUSE_SCRIPT = new DefaultRedisScript<>(
            "if KEYS[1] ~= '' then " +
                    "  local existing = redis.call('GET', KEYS[1]) " +
                    "  if existing then return 'DUP:' .. existing end " +
                    "end " +
                    "if redis.call('EXISTS', KEYS[2]) == 0 then return 'MISS' end " +
                    "local seq = redis.call('INCR', KEYS[2]) " +
                    "local val = ARGV[1] .. ':' .. tostring(seq) " +
                    "if KEYS[1] ~= '' then redis.call('SET', KEYS[1], val, 'EX', tonumber(ARGV[2])) end " +
                    "return 'OK:' .. val",
            String.class);

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
            Long.class);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private SnowflakeIdWorker snowflakeIdWorker;

    @Resource
    private ChatApi chatApi;

    public AssignedMeta assignOrReuse(ChatMessagePacket packet) {
        long sender = packet.getSender() != null ? packet.getSender() : 0L;
        long ackId = packet.getAckId();
        String conversationId = packet.conversationId();

        String dedupKey = (ackId > 0) ? (RedisKey.MSG_DEDUP + sender + ":" + ackId) : "";
        String seqKey = RedisKey.CONV_SEQ + conversationId;
        String candidateMsgId = String.valueOf(snowflakeIdWorker.nextId());

        String result = stringRedisTemplate.execute(
                ASSIGN_OR_REUSE_SCRIPT,
                List.of(dedupKey, seqKey),
                candidateMsgId,
                String.valueOf(DEDUP_TTL_SECONDS));

        if ("MISS".equals(result)) {
            initializeSeqFromDb(conversationId, seqKey);
            result = stringRedisTemplate.execute(
                    ASSIGN_OR_REUSE_SCRIPT,
                    List.of(dedupKey, seqKey),
                    candidateMsgId,
                    String.valueOf(DEDUP_TTL_SECONDS));
        }

        AssignedMeta parsed = parseLuaResult(result);
        if (parsed != null) {
            if (parsed.duplicate()) {
                log.debug("Dedup hit for sender={}, ackId={} -> msgId={}, seq={}",
                        sender, ackId, parsed.msgId(), parsed.seq());
            }
            return parsed;
        }
        // 极端降级
        long fallbackSeq = Boolean.TRUE.equals(stringRedisTemplate.hasKey(seqKey))
                ? safeIncrement(seqKey)
                : 1L;
        return new AssignedMeta(Long.parseLong(candidateMsgId), fallbackSeq, false);
    }

    public long nextSeq(String conversationId) {
        String seqKey = RedisKey.CONV_SEQ + conversationId;
        String res = stringRedisTemplate.execute(
                ASSIGN_OR_REUSE_SCRIPT,
                List.of("", seqKey),
                "0",
                String.valueOf(DEDUP_TTL_SECONDS)
        );
        if ("MISS".equals(res)) {
            initializeSeqFromDb(conversationId, seqKey);
            res = stringRedisTemplate.execute(
                    ASSIGN_OR_REUSE_SCRIPT,
                    List.of("", seqKey),
                    "0",
                    String.valueOf(DEDUP_TTL_SECONDS)
            );
        }
        AssignedMeta meta = parseLuaResult(res);
        return meta != null ? meta.seq() : safeIncrement(seqKey);
    }

    private long safeIncrement(String seqKey) {
        Long val = stringRedisTemplate.opsForValue().increment(seqKey);
        return val != null ? val : 1L;
    }

    private void initializeSeqFromDb(String conversationId, String seqKey) {
        String lockKey = RedisKey.CONV_SEQ_LOCK + conversationId;
        String lockToken = UUID.randomUUID().toString();

        for (int attempt = 0; attempt < MAX_LOCK_RETRIES; attempt++) {
            Boolean locked = stringRedisTemplate.opsForValue().setIfAbsent(lockKey, lockToken, SEQ_LOCK_TTL);
            if (Boolean.TRUE.equals(locked)) {
                try {
                    if (Boolean.TRUE.equals(stringRedisTemplate.hasKey(seqKey))) {
                        return;
                    }
                    long maxSeq = fetchMaxSeqFromApi(conversationId);
                    stringRedisTemplate.opsForValue().setIfAbsent(seqKey, String.valueOf(maxSeq));
                    log.info("Initialized Redis seq from DB: conversationId={}, maxSeq={}", conversationId, maxSeq);
                    return;
                } finally {
                    stringRedisTemplate.execute(UNLOCK_SCRIPT, List.of(lockKey), lockToken);
                }
            }
            if (Boolean.TRUE.equals(stringRedisTemplate.hasKey(seqKey))) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        long maxSeq = fetchMaxSeqFromApi(conversationId);
        stringRedisTemplate.opsForValue().setIfAbsent(seqKey, String.valueOf(maxSeq));
    }

    @CircuitBreaker(name = "commonBreaker", fallbackMethod = "fetchMaxSeqFallback")
    public long fetchMaxSeqFromApi(String conversationId) {
        Result<Long> result = chatApi.conversationMaxSeq(conversationId);
        if (result != null && result.isSucceed() && result.getData() != null && result.getData() >= 0) {
            return result.getData();
        }
        return 0L;
    }

    @SuppressWarnings("unused")
    private long fetchMaxSeqFallback(String conversationId, Throwable throwable) {
        log.error("Fetch maxSeq fallback for conversationId={}: {}", conversationId, throwable.getMessage());
        return 0L;
    }

    private AssignedMeta parseLuaResult(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        boolean duplicate;
        String payload;
        if (raw.startsWith("DUP:")) {
            duplicate = true;
            payload = raw.substring(4);
        } else if (raw.startsWith("OK:")) {
            duplicate = false;
            payload = raw.substring(3);
        } else {
            return null;
        }
        int sep = payload.indexOf(':');
        if (sep <= 0 || sep >= payload.length() - 1) {
            return null;
        }
        try {
            long msgId = Long.parseLong(payload.substring(0, sep));
            long seq = Long.parseLong(payload.substring(sep + 1));
            return new AssignedMeta(msgId, seq, duplicate);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
