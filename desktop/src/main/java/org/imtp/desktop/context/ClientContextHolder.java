package org.imtp.desktop.context;

import io.netty.channel.Channel;
import org.imtp.common.packet.body.TokenInfo;
import org.imtp.common.packet.body.UserInfo;
import org.imtp.desktop.Client;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

public class ClientContextHolder {

    private static volatile ClientContext clientContext;
    private static final Lock LOCK = new ReentrantLock();

    public static ClientContext createClientContext(Channel channel, Client client, TokenInfo tokenInfo) {
        return createClientContext(channel, client, null, tokenInfo);
    }

    public static ClientContext createClientContext(Channel channel, Client client, UserInfo userInfo, TokenInfo tokenInfo) {
        if (clientContext == null) {
            LOCK.lock();
            try {
                if (clientContext == null) {
                    clientContext = new DefaultClientUserChannelContext(channel, client, userInfo, tokenInfo);
                }
            } finally {
                LOCK.unlock();
            }
        }
        return clientContext;
    }

    public static ClientContext clientContext() {
        return clientContext;
    }

    public static void remove() {
        LOCK.lock();
        try {
            clientContext = null;
        } finally {
            LOCK.unlock();
        }
    }
}
