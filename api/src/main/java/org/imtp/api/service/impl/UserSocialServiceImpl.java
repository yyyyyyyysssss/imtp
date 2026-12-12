package org.imtp.api.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.github.pagehelper.PageHelper;
import com.github.pagehelper.PageInfo;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.shardingsphere.infra.hint.HintManager;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.MessageType;
import org.imtp.common.packet.body.*;
import org.imtp.common.packet.common.MessageDTO;
import org.imtp.common.utils.ConversationIdUtil;
import org.imtp.api.config.exception.BusinessException;
import org.imtp.api.config.idwork.IdGen;
import org.imtp.api.domain.dto.UserSessionDTO;
import org.imtp.api.domain.entity.*;
import org.imtp.api.enums.MessageBoxType;
import org.imtp.api.mapper.*;
import org.imtp.api.service.UserMessageBoxService;
import org.imtp.api.service.UserSocialService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * @Description
 * @Author ys
 * @Date 2024/9/4 11:08
 */
@Service
@Slf4j
public class UserSocialServiceImpl implements UserSocialService {

    @Resource
    private SessionMapper sessionMapper;

    @Resource
    private UserFriendMapper userFriendMapper;

    @Resource
    private GroupMapper groupMapper;

    @Resource
    private GroupUserMapper groupUserMapper;

    @Resource
    private MessageMapper messageMapper;

    @Resource
    private UserMessageBoxMapper userMessageBoxMapper;

    @Resource
    private UserMessageBoxService userMessageBoxService;

    @Resource
    private ConversationSeqMapper conversationSeqMapper;

    @Override
    public List<UserSessionInfo> findSessionByUserId(String userId) {
        List<UserSessionInfo> userSessionInfos = sessionMapper.findSessionByUserId(userId);
        if (userSessionInfos.isEmpty()) {
            return List.of();
        }
        List<Long> sessionIds = userSessionInfos.stream().map(UserSessionInfo::getId).toList();
        // 获取每个会话关联的最新消息（即使暂无消息，也不可提前返回，需继续填充 conversationId 与 maxSeq）
        List<UserMessageBox> latestMessageIdsBySessionIds = userMessageBoxMapper.findLatestMessage(sessionIds);
        if (latestMessageIdsBySessionIds != null && !latestMessageIdsBySessionIds.isEmpty()) {
            Map<Long, Long> sessionMesageMap = latestMessageIdsBySessionIds.stream()
                    .collect(Collectors.toMap(UserMessageBox::getSessionId, UserMessageBox::getMsgId, (a, b) -> a));
            List<MessageInfo> latestMessageInfos = messageMapper.findLatestMessageInfoByIds(sessionMesageMap.values());
            if (latestMessageInfos != null && !latestMessageInfos.isEmpty()) {
                Map<Long, MessageInfo> latestMessageInfoMap = latestMessageInfos.stream()
                        .collect(Collectors.toMap(MessageInfo::getId, a -> a, (a, b) -> a));
                userSessionInfos = userSessionInfos.stream().peek(p -> {
                    Long messageId = sessionMesageMap.get(p.getId());
                    if (messageId != null) {
                        MessageInfo messageInfo = latestMessageInfoMap.get(messageId);
                        if (messageInfo != null) {
                            p.setLastMsgType(MessageType.findByValue(messageInfo.getType()));
                            p.setLastMsgContent(messageInfo.getContent());
                            p.setLastMsgTime(messageInfo.getSendTime());
                            p.setLastUserName(messageInfo.getName());
                            p.setLastMessageMetadata(messageInfo.getContentMetadata());
                        }
                    }
                }).toList();
            }
        }
        // 填充逻辑会话 ID 与最新 maxSeq（优先查 conversation_seq，缺失时回源 im_msg 兜底）
        List<String> convIds = new ArrayList<>(userSessionInfos.size());
        for (UserSessionInfo info : userSessionInfos) {
            if (info.getUserId() != null && info.getReceiverUserId() != null && info.getDeliveryMethod() != null) {
                String convId = ConversationIdUtil.of(info.getUserId(), info.getReceiverUserId(), info.getDeliveryMethod());
                info.setConversationId(convId);
                convIds.add(convId);
            }
        }
        if (!convIds.isEmpty()) {
            List<ConversationSeq> seqList = conversationSeqMapper.findByConversationIds(convIds);
            Map<String, Long> seqMap = seqList == null ? new HashMap<>() : seqList.stream()
                    .filter(c -> c != null && c.getConversationId() != null && c.getMaxSeq() != null)
                    .collect(Collectors.toMap(ConversationSeq::getConversationId, ConversationSeq::getMaxSeq, Math::max));
            for (UserSessionInfo info : userSessionInfos) {
                String convId = info.getConversationId();
                if (convId != null) {
                    long maxSeq = seqMap.getOrDefault(convId, 0L);
                    if (maxSeq <= 0 && info.getLastMsgTime() != null) {
                        Long fallback = messageMapper.findMaxSeqByConversationId(convId);
                        if (fallback != null && fallback > 0) {
                            maxSeq = fallback;
                            seqMap.put(convId, maxSeq);
                        }
                    }
                    info.setMaxSeq(maxSeq);
                }
            }
        }
        userSessionInfos = userSessionInfos.stream()
                .sorted(Comparator.comparing(UserSessionInfo::getLastMsgTime, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(UserSessionInfo::getId, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        return userSessionInfos;
    }

    @Override
    public Long createUserSessionByUserId(String userId, UserSessionDTO userSessionDTO) {
        String receiverUserId = userSessionDTO.getReceiverUserId();
        QueryWrapper<Session> sessionQueryWrapper = new QueryWrapper<>();
        sessionQueryWrapper.select("id", "is_deleted");
        sessionQueryWrapper.eq("user_id", userId);
        sessionQueryWrapper.eq("receiver_user_id", receiverUserId);
        Session session = sessionMapper.selectOne(sessionQueryWrapper);
        if (session == null) {
            session = Session
                    .builder()
                    .id(IdGen.genId())
                    .userId(Long.valueOf(userId))
                    .receiverUserId(Long.valueOf(receiverUserId))
                    .deliveryMethod(userSessionDTO.getDeliveryMethod())
                    .isDeleted(false)
                    .build();
            try {
                int insert = sessionMapper.insert(session);
                if (insert <= 0) {
                    throw new BusinessException("create user session fail: [" + userId + "]");
                }
                return session.getId();
            } catch (DuplicateKeyException duplicateKeyException) {
                try (HintManager hintManager = HintManager.getInstance()) {
                    hintManager.setWriteRouteOnly();
                    session = sessionMapper.selectOne(sessionQueryWrapper);
                    if (session != null) {
                        return session.getId();
                    } else {
                        throw duplicateKeyException;
                    }
                }
            }
        }
        if (session.getIsDeleted()) {
            UpdateWrapper<Session> sessionUpdateWrapper = new UpdateWrapper<>();
            sessionUpdateWrapper.set("is_deleted", false);
            sessionUpdateWrapper.eq("id", session.getId());
            sessionMapper.update(null, sessionUpdateWrapper);
        }

        return session.getId();
    }

    @Override
    public Boolean deleteSessionById(String sessionId) {
        UpdateWrapper<Session> sessionUpdateWrapper = new UpdateWrapper<>();
        sessionUpdateWrapper.set("is_deleted", true);
        sessionUpdateWrapper.eq("id", sessionId);
        int updated = sessionMapper.update(null, sessionUpdateWrapper);
        return updated > 0;
    }

    @Override
    public List<UserFriendInfo> findUserFriendByUserId(String userId) {
        return userFriendMapper.findUserFriendByUserId(userId);
    }

    @Override
    public List<UserGroupInfo> findUserGroupByUserId(String userId) {
        List<Group> groups = groupMapper.findGroupByUserId(userId);
        if (groups.isEmpty()) {
            return List.of();
        }
        List<Long> groupIds = groups.stream().map(Group::getId).toList();
        List<GroupUserInfo> groupUserInfos = groupMapper.findGroupUserInfoByGroupIdsAndUserId(groupIds, Long.valueOf(userId));
        if (groupUserInfos.isEmpty()) {
            throw new BusinessException("userId[" + userId + "] find group exception");
        }
        Map<Long, List<GroupUserInfo>> groupIdMap = groupUserInfos.stream().collect(Collectors.groupingBy(GroupUserInfo::getGroupId));
        List<UserGroupInfo> userGroupInfos = new ArrayList<>();
        for (Group group : groups) {
            Long id = group.getId();
            List<GroupUserInfo> groupUserInfoList = groupIdMap.get(id);
            UserGroupInfo userGroupInfo = UserGroupInfo
                    .builder()
                    .id(id)
                    .groupName(group.getName())
                    .note(group.getName())
                    .avatar(group.getAvatar())
                    .groupUserInfos(groupUserInfoList)
                    .build();
            userGroupInfos.add(userGroupInfo);
        }
        return userGroupInfos;
    }

    @Override
    public List<String> findUserIdByGroupId(String groupId) {
        Wrapper<GroupUser> groupQueryWrapper = new QueryWrapper<GroupUser>()
                .select("user_id").eq("group_id", groupId);
        List<GroupUser> groupUsers = groupUserMapper.selectList(groupQueryWrapper);
        if (groupUsers.isEmpty()) {
            return List.of();
        }
        return groupUsers.stream().map(m -> m.getUserId().toString()).toList();
    }

    @Override
    public Long saveMessage(MessageDTO messageDTO) {
        String conversationId = messageDTO.getConversationId();
        if ((conversationId == null || conversationId.isBlank())
                && messageDTO.getSenderUserId() != null
                && messageDTO.getReceiverUserId() != null
                && messageDTO.getDeliveryMethod() != null) {
            conversationId = ConversationIdUtil.of(
                    messageDTO.getSenderUserId(),
                    messageDTO.getReceiverUserId(),
                    messageDTO.getDeliveryMethod());
        }
        long msgId = messageDTO.getId() != null && messageDTO.getId() > 0
                ? messageDTO.getId()
                : IdGen.genId();

        //消息保存（支持按 msgId / uk_conv_seq 幂等防重）
        Message message = new Message();
        message.setId(msgId);
        message.setSenderUserId(messageDTO.getSenderUserId());
        message.setReceiverUserId(messageDTO.getReceiverUserId());
        message.setConversationId(conversationId);
        message.setSeq(messageDTO.getSeq());
        message.setType(messageDTO.getType());
        message.setContent(messageDTO.getContent());
        message.setContentMetadata(messageDTO.getContentMetadata());
        message.setSendTime(new Date());
        message.setDeliveryMethod(messageDTO.getDeliveryMethod());
        try {
            int insert = messageMapper.insert(message);
            if (insert == 0) {
                throw new BusinessException("saveMessage error");
            }
        } catch (DuplicateKeyException e) {
            log.debug("Duplicate message ignored: id={}, conversationId={}, seq={}",
                    msgId, conversationId, messageDTO.getSeq());
            return msgId;
        }
        if (conversationId != null && messageDTO.getSeq() != null && messageDTO.getSeq() > 0) {
            conversationSeqMapper.upsertMaxSeq(conversationId, messageDTO.getSeq());
        }
        // 获取所有参与方的会话记录（包含已逻辑删除的会话，确保离线消息到达时自动创建或复活会话）
        QueryWrapper<Session> sessionQueryWrapper = new QueryWrapper<>();
        sessionQueryWrapper.select("id", "user_id", "is_deleted");
        if (messageDTO.getDeliveryMethod().equals(DeliveryMethod.SINGLE)) {
            sessionQueryWrapper
                    .eq("user_id", messageDTO.getSenderUserId())
                    .eq("receiver_user_id", messageDTO.getReceiverUserId())
                    .or()
                    .eq("user_id", messageDTO.getReceiverUserId())
                    .eq("receiver_user_id", messageDTO.getSenderUserId());
        } else {
            sessionQueryWrapper.eq("receiver_user_id", messageDTO.getReceiverUserId());
        }
        List<Session> existingSessions = sessionMapper.selectList(sessionQueryWrapper);
        Map<Long, Session> sessionByUserId = new HashMap<>();
        if (existingSessions != null) {
            for (Session s : existingSessions) {
                if (s != null && s.getUserId() != null) {
                    sessionByUserId.putIfAbsent(s.getUserId(), s);
                }
            }
        }

        List<UserMessageBox> userMessageBoxes = new ArrayList<>();
        // 发件箱：确保发送方会话存在且未删除
        Long senderSessionId = ensureActiveSessionId(
                sessionByUserId.get(messageDTO.getSenderUserId()),
                messageDTO.getSenderUserId(),
                messageDTO.getReceiverUserId(),
                messageDTO.getDeliveryMethod());
        UserMessageBox outboxUserMessageBox = UserMessageBox
                .builder()
                .id(IdGen.genId())
                .userId(messageDTO.getSenderUserId())
                .sessionId(senderSessionId)
                .msgId(message.getId())
                .boxType(MessageBoxType.OUTBOX)
                .build();
        userMessageBoxes.add(outboxUserMessageBox);

        // 收件箱：确保每个接收方会话存在且未删除（解决离线收消息/曾删会话上线看不到的问题）
        List<String> userIds = getUserIdByDeliveryMethod(messageDTO.getReceiverUserId().toString(), messageDTO.getDeliveryMethod());
        for (String userId : userIds) {
            if (userId.equals(messageDTO.getSenderUserId().toString())) {
                continue;
            }
            Long targetUid = Long.valueOf(userId);
            Long peerId = messageDTO.getDeliveryMethod().equals(DeliveryMethod.SINGLE)
                    ? messageDTO.getSenderUserId()
                    : messageDTO.getReceiverUserId();
            Long receiverSessionId = ensureActiveSessionId(
                    sessionByUserId.get(targetUid),
                    targetUid,
                    peerId,
                    messageDTO.getDeliveryMethod());
            UserMessageBox inboxUserMessageBox = UserMessageBox
                    .builder()
                    .id(IdGen.genId())
                    .userId(targetUid)
                    .sessionId(receiverSessionId)
                    .msgId(message.getId())
                    .boxType(MessageBoxType.INBOX)
                    .build();
            userMessageBoxes.add(inboxUserMessageBox);
        }
        userMessageBoxService.saveBatch(userMessageBoxes);
        return message.getId();
    }

    private Long ensureActiveSessionId(Session existing, Long userId, Long receiverUserId, DeliveryMethod deliveryMethod) {
        if (existing != null) {
            if (Boolean.TRUE.equals(existing.getIsDeleted())) {
                UpdateWrapper<Session> revive = new UpdateWrapper<>();
                revive.eq("id", existing.getId()).set("is_deleted", false);
                sessionMapper.update(null, revive);
            }
            return existing.getId();
        }
        Session created = Session.builder()
                .id(IdGen.genId())
                .userId(userId)
                .receiverUserId(receiverUserId)
                .deliveryMethod(deliveryMethod)
                .isDeleted(false)
                .build();
        try {
            sessionMapper.insert(created);
            return created.getId();
        } catch (DuplicateKeyException e) {
            try (HintManager hintManager = HintManager.getInstance()) {
                hintManager.setWriteRouteOnly();
                QueryWrapper<Session> qw = new QueryWrapper<Session>()
                        .select("id", "is_deleted")
                        .eq("user_id", userId)
                        .eq("receiver_user_id", receiverUserId);
                Session concurrent = sessionMapper.selectOne(qw);
                if (concurrent != null) {
                    if (Boolean.TRUE.equals(concurrent.getIsDeleted())) {
                        UpdateWrapper<Session> revive = new UpdateWrapper<>();
                        revive.eq("id", concurrent.getId()).set("is_deleted", false);
                        sessionMapper.update(null, revive);
                    }
                    return concurrent.getId();
                }
            }
            throw e;
        }
    }

    private List<String> getUserIdByDeliveryMethod(String id, DeliveryMethod deliveryMethod) {
        if (deliveryMethod.equals(DeliveryMethod.SINGLE)) {
            return List.of(id);
        } else {
            return findUserIdByGroupId(id);
        }
    }

    @Override
    public PageInfo<MessageInfo> findMessages(String userId, String sessionId,String prevMsgId, Integer pageNum, Integer pageSize) {
        PageHelper.startPage(pageNum, pageSize);
        QueryWrapper<UserMessageBox> userMessageBoxQueryWrapper = new QueryWrapper<>();
        userMessageBoxQueryWrapper.select("id","msg_id");
        userMessageBoxQueryWrapper.eq("user_id", userId);
        userMessageBoxQueryWrapper.eq("session_id", sessionId);
        if(prevMsgId != null){
            userMessageBoxQueryWrapper.lt("id",prevMsgId);
        }
        userMessageBoxQueryWrapper.orderByDesc("id");
        List<UserMessageBox> userMessageBoxes = userMessageBoxMapper.selectList(userMessageBoxQueryWrapper);
        if (userMessageBoxes == null || userMessageBoxes.isEmpty()) {
            return PageInfo.of(new ArrayList<>());
        }
        PageInfo<UserMessageBox> userMessageBoxPageInfo = PageInfo.of(userMessageBoxes);
        List<Long> msgIds = userMessageBoxes.stream().map(UserMessageBox::getMsgId).toList();
        List<MessageInfo> messageInfos = messageMapper.findMessageByIds(msgIds);
        if (messageInfos == null || messageInfos.isEmpty()) {
            return PageInfo.of(new ArrayList<>());
        }
        Map<Long,Long> userMessageBoxMap = userMessageBoxes.stream().collect(Collectors.toMap(UserMessageBox::getMsgId, UserMessageBox::getId));
        messageInfos.forEach(m -> m.setId(userMessageBoxMap.get(m.getId())));

        PageInfo<MessageInfo> messageInfoPageInfo = new PageInfo<>();
        messageInfoPageInfo.setList(messageInfos);
        messageInfoPageInfo.setPageNum(pageNum);
        messageInfoPageInfo.setPageSize(pageSize);
        messageInfoPageInfo.setTotal(userMessageBoxPageInfo.getTotal());
        messageInfoPageInfo.setHasNextPage(userMessageBoxPageInfo.isHasNextPage());
        return messageInfoPageInfo;
    }

    @Override
    public Boolean deleteMessage(String messageId) {
        return userMessageBoxMapper.deleteById(messageId) > 0;
    }

    @Override
    public Boolean deleteMessage(String userId, String messageId) {
        if (userMessageBoxMapper.deleteById(messageId) > 0) {
            return true;
        }
        // 兼容实时收发/增量同步消息传入 message.id（对应 user_message_box.msg_id）的场景
        if (userId != null && !userId.isBlank() && messageId != null && !messageId.isBlank()) {
            QueryWrapper<UserMessageBox> wrapper = new QueryWrapper<>();
            wrapper.eq("user_id", userId).eq("msg_id", messageId);
            return userMessageBoxMapper.delete(wrapper) > 0;
        }
        return false;
    }

    @Override
    public Long findMaxSeq(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return 0L;
        }
        // 强制路由到主库，避免读写分离主从延迟导致 Redis 回源读到旧 maxSeq
        try (HintManager hintManager = HintManager.getInstance()) {
            hintManager.setWriteRouteOnly();
            Long maxSeq = conversationSeqMapper.findMaxSeq(conversationId);
            if (maxSeq != null) {
                return maxSeq;
            }
            Long fallback = messageMapper.findMaxSeqByConversationId(conversationId);
            return fallback != null ? fallback : 0L;
        }
    }

    @Override
    public List<MessageInfo> syncMessages(String conversationId, Long afterSeq, Integer limit) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        long startSeq = afterSeq != null && afterSeq >= 0 ? afterSeq : 0L;
        int safeLimit = limit == null ? 100 : Math.min(Math.max(limit, 1), 200);
        List<MessageInfo> list = messageMapper.findMessagesAfterSeq(conversationId, startSeq, safeLimit);
        return list != null ? list : List.of();
    }
}
