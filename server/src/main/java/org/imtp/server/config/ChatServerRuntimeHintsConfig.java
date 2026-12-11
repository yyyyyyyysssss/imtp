package org.imtp.server.config;

import org.imtp.common.packet.*;
import org.imtp.common.packet.base.Header;
import org.imtp.common.packet.common.MessageDTO;
import org.imtp.server.handler.*;
import org.imtp.server.mq.ChatMessageDelegate;
import org.imtp.server.mq.ForwardMessage;
import org.imtp.server.restclient.ChatApi;
import org.imtp.server.service.ChannelSessionManager;
import org.imtp.server.service.MessageRouterService;
import org.imtp.server.service.MessageSequenceService;
import org.imtp.server.service.impl.UserStatusServiceImpl;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;

@Configuration
@ImportRuntimeHints(ChatServerRuntimeHintsConfig.class)
public class ChatServerRuntimeHintsConfig implements RuntimeHintsRegistrar {

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        Class<?>[] types = {
                ChatApi.class,
                UserStatusServiceImpl.class,
                ChannelSessionManager.class,
                MessageRouterService.class,
                MessageSequenceService.class,
                AuthenticationHandler.class,
                WebSocketAdapterHandler.class,
                PacketDispatchHandler.class,
                ChatMessageHandler.class,
                SignalingHandler.class,
                HeartbeatHandler.class,
                ChatMessageDelegate.class,
                ForwardMessage.class,
                Header.class,
                ChatMessagePacket.class,
                SignalingPacket.class,
                MessageStateResponse.class,
                AuthenticationRequest.class,
                AuthenticationResponse.class,
                HeartbeatPingMessage.class,
                HeartbeatPongMessage.class,
                WebSocketMessage.class,
                MessageMetadata.class,
                MessageQuote.class,
                MessageDTO.class
        };
        for (Class<?> type : types) {
            hints.reflection().registerType(type, MemberCategory.values());
        }
        hints.resources().registerPattern("config/application.yaml");
    }
}
