package org.imtp.server.service;

import org.imtp.common.enums.MessageType;
import org.imtp.common.idwork.SnowflakeIdWorker;
import org.imtp.common.packet.ChatMessagePacket;
import org.imtp.common.response.ResultGenerator;
import org.imtp.common.utils.ConversationIdUtil;
import org.imtp.server.config.RedisKey;
import org.imtp.server.restclient.ChatApi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MessageSequenceServiceTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private SnowflakeIdWorker snowflakeIdWorker;

    @Mock
    private ChatApi chatApi;

    @InjectMocks
    private MessageSequenceService sequenceService;

    @Test
    void testConversationIdSymmetry() {
        assertEquals("S:1001_2002", ConversationIdUtil.single(1001L, 2002L));
        assertEquals("S:1001_2002", ConversationIdUtil.single(2002L, 1001L));
        assertEquals("G:50001", ConversationIdUtil.group(50001L));
    }

    @Test
    void testDedupHitReturnsExistingMetaInSingleRedisCall() {
        when(snowflakeIdWorker.nextId()).thenReturn(99999L);
        when(stringRedisTemplate.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.MSG_DEDUP + "1001:999", RedisKey.CONV_SEQ + "S:1001_2002")),
                eq("99999"),
                eq("300")
        )).thenReturn("DUP:88888:12");

        ChatMessagePacket packet = new ChatMessagePacket(MessageType.TEXT, "retry", null, 1001L, 2002L, 999L, false);
        MessageSequenceService.AssignedMeta meta = sequenceService.assignOrReuse(packet);

        assertTrue(meta.duplicate());
        assertEquals(88888L, meta.msgId());
        assertEquals(12L, meta.seq());
        verifyNoInteractions(chatApi);
    }

    @Test
    void testHotPathAssignsNewMsgIdAndSeqInSingleLuaCall() {
        when(snowflakeIdWorker.nextId()).thenReturn(70001L);
        when(stringRedisTemplate.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.MSG_DEDUP + "1001:777", RedisKey.CONV_SEQ + "S:1001_2002")),
                eq("70001"),
                eq("300")
        )).thenReturn("OK:70001:5");

        ChatMessagePacket packet = new ChatMessagePacket(MessageType.TEXT, "hello", null, 1001L, 2002L, 777L, false);
        MessageSequenceService.AssignedMeta meta = sequenceService.assignOrReuse(packet);

        assertFalse(meta.duplicate());
        assertEquals(70001L, meta.msgId());
        assertEquals(5L, meta.seq());
    }

    @Test
    void testColdStartBackfillsFromApiWithLock() {
        String convId = "G:50001";
        String seqKey = RedisKey.CONV_SEQ + convId;
        String lockKey = RedisKey.CONV_SEQ_LOCK + convId;

        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(stringRedisTemplate.execute(
                any(RedisScript.class),
                eq(List.of("", seqKey)),
                eq("0"),
                eq("300")
        )).thenReturn("MISS", "OK:0:101");
        when(valueOperations.setIfAbsent(eq(lockKey), anyString(), any(Duration.class))).thenReturn(true);
        when(stringRedisTemplate.hasKey(seqKey)).thenReturn(false);
        when(chatApi.conversationMaxSeq(convId)).thenReturn(ResultGenerator.ok(100L));
        when(valueOperations.setIfAbsent(seqKey, "100")).thenReturn(true);

        long seq = sequenceService.nextSeq(convId);

        assertEquals(101L, seq);
        verify(chatApi).conversationMaxSeq(convId);
        verify(stringRedisTemplate).execute(any(RedisScript.class), eq(List.of(lockKey)), any());
    }
}
