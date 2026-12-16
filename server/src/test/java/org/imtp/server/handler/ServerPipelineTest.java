package org.imtp.server.handler;

import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateEvent;
import org.imtp.common.enums.Command;
import org.imtp.common.enums.MessageState;
import org.imtp.common.enums.MessageType;
import org.imtp.common.enums.SignalingType;
import org.imtp.common.packet.ChatMessagePacket;
import org.imtp.common.packet.HeartbeatPingMessage;
import org.imtp.common.packet.HeartbeatPongMessage;
import org.imtp.common.packet.SignalingPacket;
import org.imtp.common.packet.body.UserInfo;
import org.imtp.common.packet.common.MessageDTO;
import org.imtp.common.packet.common.MessageSaveResult;
import org.imtp.common.response.ResultGenerator;
import org.imtp.server.config.RedisWrapper;
import org.imtp.server.context.ChannelContextHolder;
import org.imtp.server.context.IMChannelSession;
import org.imtp.server.mq.ForwardMessage;
import org.imtp.server.restclient.ChatApi;
import org.imtp.server.service.ChannelSessionManager;
import org.imtp.server.service.MessageRouterService;
import org.imtp.server.service.MessageSequenceService;
import org.imtp.server.service.UserStatusService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ServerPipelineTest {

    @Mock
    private UserStatusService userStatusService;

    @Mock
    private ChatApi chatApi;

    @Mock
    private RedisWrapper redisWrapper;

    @Mock
    private ChannelSessionManager sessionManager;

    @InjectMocks
    private MessageRouterService routerService;

    @AfterEach
    void cleanup() {
        for (var s : ChannelContextHolder.channelContext().getAllChannel().stream().toList()) {
            ChannelContextHolder.channelContext().removeChannel(s.id());
        }
    }

    @Test
    void testWebSocketAdapterDirectlyProducesTypedPackets() {
        WebSocketAdapterHandler adapter = new WebSocketAdapterHandler();
        ReflectionTestUtils.setField(adapter, "sessionManager", sessionManager);
        when(sessionManager.getLoginUserId(any())).thenReturn("1001");

        EmbeddedChannel ch = new EmbeddedChannel(adapter);

        String chatJson = "{\"cmd\":32,\"ackId\":555,\"msgType\":1,\"receiver\":2002,\"deliveryMethod\":\"SINGLE\",\"content\":\"hi\"}";
        assertTrue(ch.writeInbound(new TextWebSocketFrame(chatJson)));
        ChatMessagePacket chat = ch.readInbound();
        assertNotNull(chat);
        assertEquals(MessageType.TEXT, chat.getMessageType());
        assertEquals(1001L, chat.getSender());
        assertEquals(2002L, chat.getReceiver());
        assertEquals("hi", chat.getContent());

        String sigJson = "{\"cmd\":33,\"signalType\":2,\"receiver\":2002,\"deliveryMethod\":\"SINGLE\",\"content\":\"sdp-offer\"}";
        assertTrue(ch.writeInbound(new TextWebSocketFrame(sigJson)));
        SignalingPacket sig = ch.readInbound();
        assertNotNull(sig);
        assertEquals(SignalingType.OFFER, sig.getSignalingType());
        assertEquals("sdp-offer", sig.getContent());
        ch.finishAndReleaseAll();
    }

    @Test
    void testDispatchHeartbeatAndIdleEvents() {
        HeartbeatHandler heartbeatHandler = new HeartbeatHandler();
        PacketDispatchHandler dispatchHandler = new PacketDispatchHandler(List.of(heartbeatHandler));
        ReflectionTestUtils.setField(dispatchHandler, "sessionManager", sessionManager);

        EmbeddedChannel ch = new EmbeddedChannel(dispatchHandler);
        IMChannelSession session = new IMChannelSession(ch, "1001");
        ChannelContextHolder.channelContext().addChannel(session.id(), session);

        ch.writeInbound(new HeartbeatPingMessage());
        assertInstanceOf(HeartbeatPongMessage.class, ch.readOutbound());

        ch.pipeline().fireUserEventTriggered(IdleStateEvent.WRITER_IDLE_STATE_EVENT);
        assertInstanceOf(HeartbeatPingMessage.class, ch.readOutbound());

        ch.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);
        assertFalse(ch.isOpen());
        ch.finishAndReleaseAll();
    }

    @Test
    void testRouterMultiDeviceSyncAndClusterForwardAndMessageDtoType() {
        EmbeddedChannel senderCh = new EmbeddedChannel(DefaultChannelId.newInstance());
        EmbeddedChannel senderOtherDevice = new EmbeddedChannel(DefaultChannelId.newInstance());
        EmbeddedChannel receiverLocalCh = new EmbeddedChannel(DefaultChannelId.newInstance());

        IMChannelSession s1 = new IMChannelSession(senderCh, "1001");
        IMChannelSession s2 = new IMChannelSession(senderOtherDevice, "1001");
        IMChannelSession r1 = new IMChannelSession(receiverLocalCh, "2002");
        ChannelContextHolder.channelContext().addChannel(s1.id(), s1);
        ChannelContextHolder.channelContext().addChannel(s2.id(), s2);
        ChannelContextHolder.channelContext().addChannel(r1.id(), r1);

        when(userStatusService.fetchActiveChannelIdByUserIds(List.of("2002", "1001")))
                .thenReturn(Map.of(
                        "1001", Set.of(s1.id(), s2.id()),
                        "2002", Set.of(r1.id(), "remote-ch-999")
                ));

        ChatMessagePacket packet = new ChatMessagePacket(
                MessageType.IMAGE, "https://img/a.png", null, 1001L, 2002L, 777L, false
        );
        packet.setMsgId(9001L);
        packet.setSeq(15L);

        routerService.routeAndForward(senderCh, packet, true);

        // 发送者当前连接不回推
        assertNull(senderCh.readOutbound());
        // 发送者的其他设备收到同步
        assertSame(packet, senderOtherDevice.readOutbound());
        // 接收者本地连接直推
        assertSame(packet, receiverLocalCh.readOutbound());
        // 接收者远端连接走 Redis Pub/Sub
        ArgumentCaptor<ForwardMessage> captor = ArgumentCaptor.forClass(ForwardMessage.class);
        verify(redisWrapper).publishMsg(captor.capture());
        assertEquals(List.of("remote-ch-999"), captor.getValue().getChannelIds());
        assertEquals(Command.CHAT_MESSAGE, captor.getValue().getCmd());

        // 验证落库 MessageDTO 携带真实 msgId、clientMsgId、conversationId、seq 与业务 MessageType(4=IMAGE)
        when(chatApi.message(any(MessageDTO.class)))
                .thenReturn(ResultGenerator.ok(new MessageSaveResult(9001L, 15L, false)));
        MessageSaveResult saved = routerService.saveChatMessage(packet);
        assertNotNull(saved);
        assertEquals(9001L, saved.getMsgId());
        assertEquals(15L, saved.getSeq());
        assertFalse(saved.isDuplicate());
        ArgumentCaptor<MessageDTO> dtoCaptor = ArgumentCaptor.forClass(MessageDTO.class);
        verify(chatApi).message(dtoCaptor.capture());
        assertEquals(9001L, dtoCaptor.getValue().getId());
        assertEquals(777L, dtoCaptor.getValue().getClientMsgId());
        assertEquals("S:1001_2002", dtoCaptor.getValue().getConversationId());
        assertEquals(15L, dtoCaptor.getValue().getSeq());
        assertEquals(MessageType.IMAGE.getValue(), dtoCaptor.getValue().getType());
        assertEquals("https://img/a.png", dtoCaptor.getValue().getContent());

        senderCh.finishAndReleaseAll();
        senderOtherDevice.finishAndReleaseAll();
        receiverLocalCh.finishAndReleaseAll();
    }

    @Test
    void testWebSocketHandshakeHttpOnlyCookieAuthentication() {
        AuthenticationHandler authHandler = new AuthenticationHandler();
        ReflectionTestUtils.setField(authHandler, "chatApi", chatApi);
        ReflectionTestUtils.setField(authHandler, "sessionManager", sessionManager);
        ReflectionTestUtils.setField(authHandler, "businessExecutor", new AbstractExecutorService() {
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        });

        UserInfo userInfo = new UserInfo();
        userInfo.setId(1001L);
        userInfo.setNickname("kakarot");
        when(chatApi.tokenValid("cookie-jwt-token")).thenReturn(ResultGenerator.ok(userInfo));

        EmbeddedChannel ch = new EmbeddedChannel(authHandler);
        DefaultHttpHeaders headers = new DefaultHttpHeaders();
        headers.set(HttpHeaderNames.COOKIE, "accessToken=cookie-jwt-token; other=abc");
        ch.pipeline().fireUserEventTriggered(new WebSocketServerProtocolHandler.HandshakeComplete("/im", headers, null));
        ch.runPendingTasks();

        verify(chatApi).tokenValid("cookie-jwt-token");
        verify(sessionManager).bind(any());
        assertNull(ch.pipeline().get(AuthenticationHandler.class));
        TextWebSocketFrame resFrame = ch.readOutbound();
        assertNotNull(resFrame);
        assertTrue(resFrame.text().contains("\"authenticated\":true"));
        resFrame.release();
        ch.finishAndReleaseAll();
    }

    @Test
    void testChatMessageHandlerPersistBeforeAckAndDbIdempotency() {
        MessageRouterService mockRouter = mock(MessageRouterService.class);
        MessageSequenceService mockSeq = mock(MessageSequenceService.class);
        ChannelSessionManager mockSessionMgr = mock(ChannelSessionManager.class);

        ChatMessageHandler handler = new ChatMessageHandler();
        ReflectionTestUtils.setField(handler, "messageRouterService", mockRouter);
        ReflectionTestUtils.setField(handler, "messageSequenceService", mockSeq);
        ReflectionTestUtils.setField(handler, "sessionManager", mockSessionMgr);
        ReflectionTestUtils.setField(handler, "businessExecutor", new AbstractExecutorService() {
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        });

        EmbeddedChannel ch = new EmbeddedChannel();
        var ctx = mock(io.netty.channel.ChannelHandlerContext.class);
        when(ctx.channel()).thenReturn(ch);
        when(mockSessionMgr.getLoginUserId(ch)).thenReturn("1001");

        // 场景 1：落库失败 -> 不写入 Redis 去重键 + 返回 FAILED ACK + 不转发
        ChatMessagePacket failPkt = new ChatMessagePacket(MessageType.TEXT, "hi", null, 1001L, 2002L, 888L, false);
        when(mockSeq.assignOrReuse(failPkt)).thenReturn(new MessageSequenceService.AssignedMeta(9001L, 101L, false));
        when(mockRouter.saveChatMessage(failPkt)).thenReturn(null);
        handler.handle(ctx, failPkt);

        verify(mockSeq, never()).cacheDedup(anyLong(), eq(888L), anyLong(), anyLong());
        verify(mockRouter).sendAck(ch, MessageState.FAILED, 2002L, 888L, 0L, 0L);
        verify(mockRouter, never()).routeAndForward(eq(ch), eq(failPkt), anyBoolean());

        // 场景 2：命中 DB uk_sender_client_msg 幂等 -> 回填 Redis + 补发原 (msgId, seq) ACK + 不重复转发
        ChatMessagePacket dupPkt = new ChatMessagePacket(MessageType.TEXT, "hi", null, 1001L, 2002L, 889L, false);
        when(mockSeq.assignOrReuse(dupPkt)).thenReturn(new MessageSequenceService.AssignedMeta(9999L, 105L, false));
        when(mockRouter.saveChatMessage(dupPkt)).thenReturn(new MessageSaveResult(500L, 98L, true));
        handler.handle(ctx, dupPkt);

        verify(mockSeq).cacheDedup(1001L, 889L, 500L, 98L);
        verify(mockRouter).sendAck(ch, 2002L, 889L, 500L, 98L);
        verify(mockRouter, never()).routeAndForward(eq(ch), eq(dupPkt), anyBoolean());

        // 场景 3：正常落库成功 -> 先落库提交 -> 再写入 Redis 去重 -> 回 DELIVERED ACK + 转发
        ChatMessagePacket okPkt = new ChatMessagePacket(MessageType.TEXT, "ok", null, 1001L, 2002L, 890L, false);
        when(mockSeq.assignOrReuse(okPkt)).thenReturn(new MessageSequenceService.AssignedMeta(9002L, 102L, false));
        when(mockRouter.saveChatMessage(okPkt)).thenReturn(new MessageSaveResult(9002L, 102L, false));
        handler.handle(ctx, okPkt);

        var order = inOrder(mockRouter, mockSeq);
        order.verify(mockRouter).saveChatMessage(okPkt);
        order.verify(mockSeq).cacheDedup(1001L, 890L, 9002L, 102L);
        order.verify(mockRouter).sendAck(ch, 2002L, 890L, 9002L, 102L);
        order.verify(mockRouter).routeAndForward(ch, okPkt, true);

        ch.finishAndReleaseAll();
    }
}
