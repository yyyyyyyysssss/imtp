package org.imtp.desktop.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.packet.body.MessageInfo;
import org.imtp.common.packet.body.TokenInfo;
import org.imtp.common.packet.body.UserFriendInfo;
import org.imtp.common.packet.body.UserGroupInfo;
import org.imtp.common.packet.body.UserSessionInfo;
import org.imtp.common.response.Result;
import org.imtp.desktop.component.OKHttpClientHelper;
import org.imtp.desktop.context.ClientContextHolder;
import org.imtp.desktop.context.DefaultClientUserChannelContext;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
public class ApiService {

    private static final ExecutorService API_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    public static CompletableFuture<Result<TokenInfo>> login(String username, String password) {
        return CompletableFuture.supplyAsync(() -> {
            Map<String, String> body = new LinkedHashMap<>();
            body.put("username", username);
            body.put("credential", password);
            body.put("clientType", "APP");
            return OKHttpClientHelper.getInstance().doPost("/login", body, new TypeReference<>() {});
        }, API_EXECUTOR);
    }

    public static CompletableFuture<Void> logout() {
        return CompletableFuture.runAsync(() -> {
            try {
                OKHttpClientHelper.getInstance().doPost("/logout", null, new TypeReference<Result<Object>>() {});
            } catch (Exception e) {
                log.debug("Logout request ignored: {}", e.getMessage());
            }
        }, API_EXECUTOR);
    }

    public static CompletableFuture<List<UserSessionInfo>> fetchUserSessions() {
        return CompletableFuture.supplyAsync(() -> {
            Result<List<UserSessionInfo>> result = OKHttpClientHelper.getInstance()
                    .doGet("/api/social/userSession/" + getUserId(), new TypeReference<>() {});
            return result != null && result.getData() != null ? result.getData() : Collections.emptyList();
        }, API_EXECUTOR);
    }

    public static CompletableFuture<Long> createUserSession(Long receiverUserId, DeliveryMethod deliveryMethod) {
        return CompletableFuture.supplyAsync(() -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("receiverUserId", receiverUserId);
            body.put("deliveryMethod", deliveryMethod.name());
            Result<Long> result = OKHttpClientHelper.getInstance()
                    .doPost("/api/social/userSession/" + getUserId(), body, new TypeReference<>() {});
            return result != null ? result.getData() : null;
        }, API_EXECUTOR);
    }

    public static CompletableFuture<Boolean> deleteUserSession(Long sessionId) {
        return CompletableFuture.supplyAsync(() -> {
            Map<String, Object> body = Map.of("id", sessionId);
            Result<Boolean> result = OKHttpClientHelper.getInstance()
                    .doDelete("/api/social/userSession/" + getUserId(), body, new TypeReference<>() {});
            return result != null && Boolean.TRUE.equals(result.getData());
        }, API_EXECUTOR);
    }

    public static CompletableFuture<List<UserFriendInfo>> fetchUserFriends() {
        return CompletableFuture.supplyAsync(() -> {
            Result<List<UserFriendInfo>> result = OKHttpClientHelper.getInstance()
                    .doGet("/api/social/userFriend/" + getUserId(), new TypeReference<>() {});
            return result != null && result.getData() != null ? result.getData() : Collections.emptyList();
        }, API_EXECUTOR);
    }

    public static CompletableFuture<List<UserGroupInfo>> fetchUserGroups() {
        return CompletableFuture.supplyAsync(() -> {
            Result<List<UserGroupInfo>> result = OKHttpClientHelper.getInstance()
                    .doGet("/api/social/userGroup/" + getUserId(), new TypeReference<>() {});
            return result != null && result.getData() != null ? result.getData() : Collections.emptyList();
        }, API_EXECUTOR);
    }

    public static CompletableFuture<MessagePage> fetchMessages(Long sessionId, Long prevMsgId, int pageSize) {
        return CompletableFuture.supplyAsync(() -> {
            StringBuilder url = new StringBuilder("/api/social/userMessage/")
                    .append(getUserId())
                    .append("?sessionId=").append(sessionId)
                    .append("&pageNum=1&pageSize=").append(pageSize);
            if (prevMsgId != null) {
                url.append("&prevMsgId=").append(prevMsgId);
            }
            Result<MessagePage> result = OKHttpClientHelper.getInstance()
                    .doGet(url.toString(), new TypeReference<>() {});
            return result != null && result.getData() != null ? result.getData() : new MessagePage();
        }, API_EXECUTOR);
    }

    public static CompletableFuture<List<MessageInfo>> syncMessages(String conversationId, long afterSeq, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            String encodedConv = URLEncoder.encode(conversationId, StandardCharsets.UTF_8);
            String url = "/api/social/userMessage/" + getUserId()
                    + "/sync?conversationId=" + encodedConv
                    + "&afterSeq=" + afterSeq
                    + "&limit=" + limit;
            Result<List<MessageInfo>> result = OKHttpClientHelper.getInstance()
                    .doGet(url, new TypeReference<>() {});
            return result != null && result.getData() != null ? result.getData() : Collections.emptyList();
        }, API_EXECUTOR);
    }

    public static CompletableFuture<Boolean> deleteMessage(Long messageId) {
        return CompletableFuture.supplyAsync(() -> {
            Map<String, Object> body = Map.of("id", messageId);
            Result<Boolean> result = OKHttpClientHelper.getInstance()
                    .doDelete("/api/social/userMessage/" + getUserId(), body, new TypeReference<>() {});
            return result != null && Boolean.TRUE.equals(result.getData());
        }, API_EXECUTOR);
    }

    private static Long getUserId() {
        DefaultClientUserChannelContext clientContext =
                (DefaultClientUserChannelContext) ClientContextHolder.clientContext();
        TokenInfo tokenInfo = clientContext.getTokenInfo();
        return tokenInfo.getUserId();
    }

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MessagePage {
        private List<MessageInfo> list = Collections.emptyList();
        private long total;
        private boolean hasNextPage;
    }
}
