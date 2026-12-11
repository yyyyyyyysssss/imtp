package org.imtp.server.mq;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/**
 * Redis Pub/Sub 集群消息转发配置（纯 UTF-8 JSON，无 @class 耦合）
 */
@Configuration
@Slf4j
public class RedisMQConfig {

    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(
            RedisConnectionFactory redisConnectionFactory,
            MessageListenerAdapter messageListenerAdapter) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(redisConnectionFactory);
        container.addMessageListener(messageListenerAdapter, ChannelTopic.of(Topic.MESSAGE_FORWARD));
        return container;
    }

    @Bean
    public MessageDelegate messageDelegate() {
        return new ChatMessageDelegate();
    }

    @Bean
    public MessageListenerAdapter messageListenerAdapter(MessageDelegate messageDelegate) {
        MessageListenerAdapter adapter = new MessageListenerAdapter(messageDelegate, "handleMessage");
        adapter.setSerializer(new StringRedisSerializer());
        return adapter;
    }
}
