package org.imtp.server.service;

import io.netty.channel.embedded.EmbeddedChannel;
import org.imtp.server.config.RedisKey;
import org.imtp.server.config.RedisWrapper;
import org.imtp.server.context.ChannelContextHolder;
import org.imtp.server.context.IMChannelSession;
import org.imtp.server.service.impl.UserStatusServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class UserStatusServiceTest {

    @Mock
    private RedisWrapper redisWrapper;

    @InjectMocks
    private UserStatusServiceImpl userStatusService;

    @AfterEach
    void cleanup() {
        for (var session : ChannelContextHolder.channelContext().getAllChannel().stream().toList()) {
            ChannelContextHolder.channelContext().removeChannel(session.id());
        }
    }

    @Test
    public void testUserOnline() {
        userStatusService.userOnline("1001", "ch-1");
        verify(redisWrapper).addSet(RedisKey.USER_ONLINE + "1001", "ch-1");
    }

    @Test
    public void testUserOfflineIgnoresNullUser() {
        userStatusService.userOffline(null, "ch-1");
        verifyNoInteractions(redisWrapper);
    }

    @Test
    public void testAllUserOfflineOnlyRemovesLocalChannels() {
        EmbeddedChannel ch = new EmbeddedChannel();
        IMChannelSession session = new IMChannelSession(ch, "1001");
        ChannelContextHolder.channelContext().addChannel(session.id(), session);

        userStatusService.allUserOffline();

        verify(redisWrapper).removeSet(eq(RedisKey.USER_ONLINE + "1001"), eq(new Object[]{session.id()}));
        verify(redisWrapper, never()).delete(any());
        ch.finishAndReleaseAll();
    }
}
