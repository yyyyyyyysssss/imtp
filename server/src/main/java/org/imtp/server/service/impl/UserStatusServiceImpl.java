package org.imtp.server.service.impl;

import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.server.config.RedisKey;
import org.imtp.server.config.RedisWrapper;
import org.imtp.server.context.ChannelContextHolder;
import org.imtp.server.context.ChannelSession;
import org.imtp.server.service.UserStatusService;
import org.springframework.stereotype.Service;

import java.util.*;

@Slf4j
@Service
public class UserStatusServiceImpl implements UserStatusService {

    @Resource
    private RedisWrapper redisWrapper;

    @Override
    public void userOnline(String userId, String channelId) {
        if (userId == null || userId.isBlank() || channelId == null || channelId.isBlank()) {
            return;
        }
        redisWrapper.addSet(RedisKey.USER_ONLINE + userId, channelId);
    }

    @Override
    public void userOffline(String userId, String channelId) {
        if (userId == null || userId.isBlank() || channelId == null || channelId.isBlank()) {
            return;
        }
        redisWrapper.removeSet(RedisKey.USER_ONLINE + userId, channelId);
    }

    @Override
    public void allUserOffline() {
        Collection<ChannelSession> allChannels = ChannelContextHolder.channelContext().getAllChannel();
        if (allChannels == null || allChannels.isEmpty()) {
            return;
        }
        // 仅按本节点持有的 channelId 执行 SREM，避免集群停机误删其他节点上同一用户的在线会话
        Map<String, List<String>> userChannels = new HashMap<>();
        for (ChannelSession session : allChannels) {
            String userId = session.userId();
            if (userId != null && !userId.isBlank()) {
                userChannels.computeIfAbsent(userId, k -> new ArrayList<>()).add(session.id());
            }
        }
        userChannels.forEach((userId, channelIds) ->
                redisWrapper.removeSet(RedisKey.USER_ONLINE + userId, channelIds.toArray()));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Set<String>> fetchActiveChannelIdByUserIds(List<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> keys = userIds.stream().map(m -> RedisKey.USER_ONLINE + m).toList();
        List<Object> results = redisWrapper.getSet(keys);
        Map<String, Set<String>> map = new HashMap<>(userIds.size());
        for (int i = 0; i < keys.size(); i++) {
            Set<String> channelIds = (Set<String>) results.get(i);
            String userId = userIds.get(i);
            if (channelIds == null || channelIds.isEmpty()) {
                map.put(userId, null);
            } else {
                map.put(userId, channelIds);
            }
        }
        return map;
    }
}
