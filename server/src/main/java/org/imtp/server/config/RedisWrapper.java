package org.imtp.server.config;

import jakarta.annotation.Resource;
import org.imtp.common.utils.JsonUtil;
import org.imtp.server.mq.Topic;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;

@Component
public class RedisWrapper {

    @Resource
    private RedisTemplate<String, Object> redisTemplate;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public <T> void publishMsg(T message) {
        publishMsg(Topic.MESSAGE_FORWARD, message);
    }

    public <T> void publishMsg(String topic, T message) {
        String payload = (message instanceof String s) ? s : JsonUtil.toJSONString(message);
        stringRedisTemplate.convertAndSend(topic, payload);
    }

    public void setValue(String key, Object object) {
        redisTemplate.opsForValue().set(key, object);
    }

    public void addSet(String key, Object... values) {
        redisTemplate.opsForSet().add(key, values);
    }

    public Set<Object> getSet(String key) {
        return redisTemplate.opsForSet().members(key);
    }

    public List<Object> getSet(Collection<String> keys) {
        StringRedisSerializer keySerializer = (StringRedisSerializer) redisTemplate.getKeySerializer();
        return redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            for (String key : keys) {
                connection.setCommands().sMembers(Objects.requireNonNull(keySerializer.serialize(key)));
            }
            return null;
        });
    }

    public void removeSet(String key, Object... values) {
        redisTemplate.opsForSet().remove(key, values);
    }

    public void setValue(String key, Object object, Duration duration) {
        redisTemplate.opsForValue().set(key, object, duration);
    }

    public Object getValue(String key) {
        return redisTemplate.opsForValue().get(key);
    }

    public List<Object> getMultiValue(Collection<String> keys) {
        return redisTemplate.opsForValue().multiGet(keys);
    }

    public boolean delete(String... keys) {
        return Optional.ofNullable(redisTemplate.delete(Arrays.asList(keys))).orElse(-1L) == keys.length;
    }
}
