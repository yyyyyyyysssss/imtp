package org.imtp.api.service;

import com.github.pagehelper.PageInfo;
import org.imtp.api.domain.dto.UserSessionDTO;
import org.imtp.common.packet.body.BatchSyncRequest;
import org.imtp.common.packet.body.BatchSyncResponse;
import org.imtp.common.packet.body.MessageAroundResponse;
import org.imtp.common.packet.body.MessageInfo;
import org.imtp.common.packet.body.SessionReadInfo;
import org.imtp.common.packet.body.UserFriendInfo;
import org.imtp.common.packet.body.UserGroupInfo;
import org.imtp.common.packet.body.UserSessionInfo;
import org.imtp.common.packet.common.MessageDTO;
import org.imtp.common.packet.common.MessageSaveResult;

import java.util.List;

public interface UserSocialService {

    List<UserSessionInfo> findSessionByUserId(String userId);

    List<UserSessionInfo> findSessionPageByUserId(String userId, Long cursorTime, Long cursorId, Integer limit);

    Long createUserSessionByUserId(String userId, UserSessionDTO userSessionDTO);

    Boolean deleteSessionById(String sessionId);

    Boolean deleteSessionById(String userId, String sessionId);

    SessionReadInfo markSessionRead(String userId, SessionReadInfo readInfo);

    List<UserFriendInfo> findUserFriendByUserId(String userId);

    List<UserGroupInfo> findUserGroupByUserId(String userId);

    List<String> findUserIdByGroupId(String groupId);

    MessageSaveResult saveMessage(MessageDTO messageDTO);

    PageInfo<MessageInfo> findMessages(String userId, String sessionId, String prevMsgId, Integer pageNum, Integer pageSize);

    PageInfo<MessageInfo> findMessages(String userId, String sessionId, String prevMsgId, Long beforeSeq, Integer pageNum, Integer pageSize);

    Boolean deleteMessage(String messageId);

    Boolean deleteMessage(String userId, String messageId);

    Long findMaxSeq(String conversationId);

    List<MessageInfo> syncMessages(String conversationId, Long afterSeq, Integer limit);

    List<MessageInfo> syncMessages(String userId, String conversationId, Long afterSeq, Integer limit);

    BatchSyncResponse batchSyncMessages(String userId, BatchSyncRequest request);

    MessageAroundResponse findMessagesAround(
            String userId,
            String sessionId,
            Long targetSeq,
            Long targetMsgId,
            Integer before,
            Integer after);

}
