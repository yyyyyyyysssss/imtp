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

    private static final long DEDUP_TTL_SECONDS = 86_400L; // 24小时热路径去重，叠加 DB uk_sender_client_msg 永久兜底
    private static final Duration SEQ_LOCK_TTL = Duration.ofSeconds(5);
    private static final int MAX_LOCK_RETRIES = 20;

    /**
     * KEYS[1] = dedupKey（无 ackId 时为空串 ""），KEYS[2] = seqKey
     * ARGV[1] = candidateMsgId
     * 重要：此处仅读取已提交的去重键、绝不提前写入去重键；
     * 去重键由 ChatMessageHandler 在数据库事务提交成功后通过 cacheDedup 写入，
     * 彻底消除“未落库前并发重试命中 Redis 返回假 ACK”及“落库前进程宕机残留脏键”窗口。
     * 返回值：
     * - "DUP:<msgId>:<seq>" 命中已落库去重记录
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
                    "return 'OK:' .. ARGV[1] .. ':' .. tostring(seq)",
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
                candidateMsgId);

        if ("MISS".equals(result)) {
            initializeSeqFromDb(conversationId, seqKey);
            result = stringRedisTemplate.execute(
                    ASSIGN_OR_REUSE_SCRIPT,
                    List.of(dedupKey, seqKey),
                    candidateMsgId);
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

    public void cacheDedup(long sender, long ackId, long msgId, long seq) {
        if (ackId <= 0 || msgId <= 0) {
            return;
        }
        try {
            String dedupKey = RedisKey.MSG_DEDUP + sender + ":" + ackId;
            stringRedisTemplate.opsForValue().set(
                    dedupKey,
                    msgId + ":" + seq,
                    Duration.ofSeconds(DEDUP_TTL_SECONDS)
            );
        } catch (Exception e) {
            log.debug("Backfill Redis dedup key failed: sender={}, ackId={}, err={}", sender, ackId, e.getMessage());
        }
    }

    public void evictDedup(long sender, long ackId) {
        if (ackId <= 0) {
            return;
        }
        try {
            stringRedisTemplate.delete(RedisKey.MSG_DEDUP + sender + ":" + ackId);
        } catch (Exception e) {
            log.debug("Evict Redis dedup key failed: sender={}, ackId={}, err={}", sender, ackId, e.getMessage());
        }
    }

    public long nextSeq(String conversationId) {
        String seqKey = RedisKey.CONV_SEQ + conversationId;
        String res = stringRedisTemplate.execute(
                ASSIGN_OR_REUSE_SCRIPT,
                List.of("", seqKey),
                "0"
        );
        if ("MISS".equals(res)) {
            initializeSeqFromDb(conversationId, seqKey);
            res = stringRedisTemplate.execute(
                    ASSIGN_OR_REUSE_SCRIPT,
                    List.of("", seqKey),
                    "0"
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
