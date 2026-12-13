package org.imtp.api.controller;

import com.github.pagehelper.PageInfo;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.api.domain.dto.IdOnlyDTO;
import org.imtp.api.domain.dto.UserSessionDTO;
import org.imtp.api.domain.entity.User;
import org.imtp.api.service.UserSocialService;
import org.imtp.common.packet.body.BatchSyncRequest;
import org.imtp.common.packet.body.BatchSyncResponse;
import org.imtp.common.packet.body.MessageAroundResponse;
import org.imtp.common.packet.body.MessageInfo;
import org.imtp.common.packet.body.SessionReadInfo;
import org.imtp.common.packet.body.UserFriendInfo;
import org.imtp.common.packet.body.UserGroupInfo;
import org.imtp.common.packet.body.UserSessionInfo;
import org.imtp.common.response.Result;
import org.imtp.common.response.ResultGenerator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * @Description
 * @Author ys
 * @Date 2024/9/3 17:37
 */
@Slf4j
@RestController
@RequestMapping("/api/social")
public class UserSocialController extends BaseController {

    @Resource
    private UserSocialService userSocialService;

    @GetMapping("/userInfo/{userId}")
    @CircuitBreaker(name = "commonBreaker", fallbackMethod = "userSocialFallbackMethod")
    public Result<User> userInfo(@PathVariable(name = "userId") String userId) throws AccessDeniedException {
        return ResultGenerator.ok(getCurrentUser());
    }

    @GetMapping("/userSession/{userId}")
    @CircuitBreaker(name = "commonBreaker", fallbackMethod = "userSessionFallbackMethod")
    public Result<List<UserSessionInfo>> userSession(
            @PathVariable(name = "userId") String userId,
            @RequestParam(name = "cursorTime", required = false) Long cursorTime,
            @RequestParam(name = "cursorId", required = false) Long cursorId,
            @RequestParam(name = "limit", required = false, defaultValue = "50") Integer limit) throws AccessDeniedException {
        List<UserSessionInfo> userSessionInfos = userSocialService.findSessionPageByUserId(userId, cursorTime, cursorId, limit);
        return ResultGenerator.ok(userSessionInfos);
    }

    @PostMapping("/userSession/{userId}")
    @CircuitBreaker(name = "slowCallBreaker")
    public Result<Long> userSession(@PathVariable(name = "userId") String userId, @RequestBody @Validated UserSessionDTO userSessionDTO) {
        Long id = userSocialService.createUserSessionByUserId(userId, userSessionDTO);
        return ResultGenerator.ok(id);
    }

    @DeleteMapping("/userSession/{userId}")
    @CircuitBreaker(name = "slowCallBreaker")
    public Result<Boolean> userSession(@PathVariable(name = "userId") String userId, @RequestBody @Validated IdOnlyDTO idOnlyDTO) {
        Boolean deleted = userSocialService.deleteSessionById(userId, idOnlyDTO.getId());
        return deleted ? ResultGenerator.ok() : ResultGenerator.failed();
    }

    @PostMapping("/userSession/{userId}/read")
    public Result<SessionReadInfo> markSessionRead(
            @PathVariable(name = "userId") String userId,
            @RequestBody SessionReadInfo readInfo) {
        return ResultGenerator.ok(userSocialService.markSessionRead(userId, readInfo));
    }

    @GetMapping("/userFriend/{userId}")
    @CircuitBreaker(name = "commonBreaker", fallbackMethod = "userSocialFallbackMethod")
    public Result<List<UserFriendInfo>> userFriend(@PathVariable(name = "userId") String userId) throws AccessDeniedException {
        List<UserFriendInfo> userFriendInfos = userSocialService.findUserFriendByUserId(userId);
        return ResultGenerator.ok(userFriendInfos);
    }

    @GetMapping("/userGroup/{userId}")
    @CircuitBreaker(name = "commonBreaker", fallbackMethod = "userSocialFallbackMethod")
    public Result<List<UserGroupInfo>> userGroup(@PathVariable(name = "userId") String userId) throws AccessDeniedException {
        List<UserGroupInfo> groupInfos = userSocialService.findUserGroupByUserId(userId);
        return ResultGenerator.ok(groupInfos);
    }

    @GetMapping("/userMessage/{userId}")
    public Result<PageInfo<MessageInfo>> userMessage(
            @PathVariable(name = "userId") String userId,
            @RequestParam(name = "sessionId") String sessionId,
            @RequestParam(name = "prevMsgId", required = false) String prevMsgId,
            @RequestParam(name = "beforeSeq", required = false) Long beforeSeq,
            @RequestParam(name = "pageNum", required = false, defaultValue = "1") Integer pageNum,
            @RequestParam(name = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
        PageInfo<MessageInfo> messageInfoPageInfo = userSocialService.findMessages(userId, sessionId, prevMsgId, beforeSeq, pageNum, pageSize);
        return ResultGenerator.ok(messageInfoPageInfo);
    }

    @DeleteMapping("/userMessage/{userId}")
    public Result<Boolean> userMessage(@PathVariable(name = "userId") String userId, @RequestBody @Validated IdOnlyDTO idOnlyDTO) {
        Boolean deleted = userSocialService.deleteMessage(userId, idOnlyDTO.getId());
        return ResultGenerator.ok(deleted);
    }

    @GetMapping("/userMessage/{userId}/sync")
    public Result<List<MessageInfo>> syncMessages(
            @PathVariable(name = "userId") String userId,
            @RequestParam(name = "conversationId") String conversationId,
            @RequestParam(name = "afterSeq", defaultValue = "0") Long afterSeq,
            @RequestParam(name = "limit", defaultValue = "100") Integer limit) {
        return ResultGenerator.ok(userSocialService.syncMessages(userId, conversationId, afterSeq, limit));
    }

    @PostMapping("/userMessage/{userId}/sync/batch")
    public Result<BatchSyncResponse> batchSyncMessages(
            @PathVariable(name = "userId") String userId,
            @RequestBody BatchSyncRequest request) {
        return ResultGenerator.ok(userSocialService.batchSyncMessages(userId, request));
    }

    @GetMapping("/userMessage/{userId}/around")
    public Result<MessageAroundResponse> messagesAround(
            @PathVariable(name = "userId") String userId,
            @RequestParam(name = "sessionId") String sessionId,
            @RequestParam(name = "targetSeq", required = false) Long targetSeq,
            @RequestParam(name = "targetMsgId", required = false) Long targetMsgId,
            @RequestParam(name = "before", required = false, defaultValue = "15") Integer before,
            @RequestParam(name = "after", required = false, defaultValue = "15") Integer after) {
        return ResultGenerator.ok(userSocialService.findMessagesAround(
                userId, sessionId, targetSeq, targetMsgId, before, after));
    }

    public Result<?> userSocialFallbackMethod(String userId, Exception exception) {
        log.error("用户:[{}]社交关系查询接口异常: ", userId, exception);
        return ResultGenerator.failed("social service is unavailable");
    }

    public Result<List<UserSessionInfo>> userSessionFallbackMethod(
            String userId, Long cursorTime, Long cursorId, Integer limit, Exception exception) {
        log.error("用户:[{}]会话分页查询接口异常: ", userId, exception);
        return ResultGenerator.failed("social service is unavailable");
    }

}
