package org.imtp.api.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.github.pagehelper.PageHelper;
import com.github.pagehelper.PageInfo;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.shardingsphere.infra.hint.HintManager;
import org.imtp.api.config.exception.BusinessException;
import org.imtp.api.config.idwork.IdGen;
import org.imtp.api.domain.dto.UserSessionDTO;
import org.imtp.api.domain.entity.*;
import org.imtp.api.enums.MessageBoxType;
import org.imtp.api.mapper.*;
import org.imtp.api.service.UserMessageBoxService;
import org.imtp.api.service.UserSocialService;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.SystemNotifyType;
import org.imtp.common.packet.body.*;
import org.imtp.common.packet.common.MessageDTO;
import org.imtp.common.packet.common.MessageSaveResult;
import org.imtp.common.packet.common.SystemNotifyEvent;
import org.imtp.common.utils.ConversationIdUtil;
import org.imtp.common.utils.JsonUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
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

    private static final int DEFAULT_SESSION_PAGE_SIZE = 50;
    private static final int MAX_SESSION_PAGE_SIZE = 100;
    private static final int MAX_BATCH_SYNC_ITEMS = 30;
    private static final int MAX_BATCH_SYNC_PER_ITEM = 100;
    private static final int MAX_BATCH_SYNC_TOTAL = 500;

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

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public List<UserSessionInfo> findSessionByUserId(String userId) {
        List<UserSessionInfo> list = sessionMapper.findSessionByUserId(userId);
        return enrichSessionInfos(list);
    }

    @Override
    public List<UserSessionInfo> findSessionPageByUserId(String userId, Long cursorTime, Long cursorId, Integer limit) {
        int safeLimit = limit == null || limit <= 0
                ? DEFAULT_SESSION_PAGE_SIZE
                : Math.min(limit, MAX_SESSION_PAGE_SIZE);
        List<UserSessionInfo> list = sessionMapper.findSessionPageByUserId(userId, cursorTime, cursorId, safeLimit);
        return enrichSessionInfos(list);
    }

    private List<UserSessionInfo> enrichSessionInfos(List<UserSessionInfo> userSessionInfos) {
        if (userSessionInfos == null || userSessionInfos.isEmpty()) {
            return List.of();
        }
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
                long maxSeq = 0L;
                if (convId != null) {
                    maxSeq = seqMap.getOrDefault(convId, 0L);
                    if (maxSeq <= 0 && info.getLastMsgTime() != null && info.getLastMsgTime() > 0) {
                        Long fallback = messageMapper.findMaxSeqByConversationId(convId);
                        if (fallback != null && fallback > 0) {
                            maxSeq = fallback;
                            seqMap.put(convId, maxSeq);
                        }
                    }
                    info.setMaxSeq(maxSeq);
                }
                long readSeq = info.getReadSeq() != null ? info.getReadSeq() : 0L;
                info.setReadSeq(readSeq);
                int unread = maxSeq > readSeq ? (int) Math.min(Integer.MAX_VALUE, maxSeq - readSeq) : 0;
                info.setUnreadMessageCount(unread);
            }
        }
        return userSessionInfos;
    }

    @Override
    public Long createUserSessionByUserId(String userId, UserSessionDTO userSessionDTO) {
        String receiverUserId = userSessionDTO.getReceiverUserId();
        long nowMs = System.currentTimeMillis();
        QueryWrapper<Session> sessionQueryWrapper = new QueryWrapper<>();
        sessionQueryWrapper.select("id", "is_deleted", "last_msg_time");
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
                    .readSeq(0L)
                    .lastMsgTime(nowMs)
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
        if (Boolean.TRUE.equals(session.getIsDeleted())) {
            UpdateWrapper<Session> sessionUpdateWrapper = new UpdateWrapper<>();
            sessionUpdateWrapper.set("is_deleted", false);
            if (session.getLastMsgTime() == null || session.getLastMsgTime() <= 0) {
                sessionUpdateWrapper.set("last_msg_time", nowMs);
            }
            sessionUpdateWrapper.eq("id", session.getId());
            sessionMapper.update(null, sessionUpdateWrapper);
        }

        return session.getId();
    }

    @Override
    public Boolean deleteSessionById(String sessionId) {
        return deleteSessionById(null, sessionId);
    }

    @Override
    public Boolean deleteSessionById(String userId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        UpdateWrapper<Session> sessionUpdateWrapper = new UpdateWrapper<>();
        sessionUpdateWrapper.set("is_deleted", true);
        sessionUpdateWrapper.eq("id", sessionId);
        if (userId != null && !userId.isBlank()) {
            sessionUpdateWrapper.eq("user_id", userId);
        }
        int updated = sessionMapper.update(null, sessionUpdateWrapper);
        if (updated > 0 && userId != null && !userId.isBlank()) {
            publishUserNotify(
                    Long.valueOf(userId),
                    SystemNotifyType.SESSION_DELETE,
                    JsonUtil.toJSONString(Map.of("sessionId", Long.valueOf(sessionId)))
            );
        }
        return updated > 0;
    }

    @Override
    public SessionReadInfo markSessionRead(String userId, SessionReadInfo readInfo) {
        if (userId == null || userId.isBlank() || readInfo == null) {
            return readInfo;
        }
        Long uid = Long.valueOf(userId);
        Session session = null;
        if (readInfo.getSessionId() != null) {
            session = sessionMapper.selectOne(new QueryWrapper<Session>()
                    .eq("id", readInfo.getSessionId())
                    .eq("user_id", uid));
        } else if (readInfo.getConversationId() != null && !readInfo.getConversationId().isBlank()) {
            session = findSessionByConversation(uid, readInfo.getConversationId());
        }
        if (session == null) {
            return readInfo;
        }
        String convId = ConversationIdUtil.of(session.getUserId(), session.getReceiverUserId(), session.getDeliveryMethod());
        long targetSeq = readInfo.getReadSeq() != null ? readInfo.getReadSeq() : 0L;
        if (targetSeq <= 0) {
            targetSeq = findMaxSeq(convId);
        }
        if (targetSeq > 0) {
            sessionMapper.advanceReadSeq(uid, session.getId(), targetSeq);
        }
        long currentReadSeq = Math.max(session.getReadSeq() != null ? session.getReadSeq() : 0L, targetSeq);
        SessionReadInfo result = new SessionReadInfo(session.getId(), convId, currentReadSeq);
        if (currentReadSeq > 0) {
            publishUserNotify(uid, SystemNotifyType.SESSION_READ, JsonUtil.toJSONString(result));
        }
        return result;
    }

    private void publishUserNotify(Long targetUserId, SystemNotifyType notifyType, String content) {
        if (stringRedisTemplate == null || targetUserId == null || notifyType == null) {
            return;
        }
        try {
            SystemNotifyEvent event = new SystemNotifyEvent(targetUserId, notifyType, content);
            stringRedisTemplate.convertAndSend(SystemNotifyEvent.REDIS_TOPIC, JsonUtil.toJSONString(event));
        } catch (Exception e) {
            log.warn("Publish SystemNotifyEvent failed: userId={}, type={}, err={}",
                    targetUserId, notifyType, e.getMessage());
        }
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
    @Transactional(rollbackFor = Exception.class)
    public MessageSaveResult saveMessage(MessageDTO messageDTO) {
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
        long nowMs = System.currentTimeMillis();
        Long msgSeq = messageDTO.getSeq();
        Long clientMsgId = messageDTO.getClientMsgId() != null && messageDTO.getClientMsgId() > 0
                ? messageDTO.getClientMsgId()
                : null;

        // 消息保存（通过 uk_sender_client_msg / 主键 / uk_conv_seq 实现数据库级最终幂等防重）
        Message message = new Message();
        message.setId(msgId);
        message.setClientMsgId(clientMsgId);
        message.setSenderUserId(messageDTO.getSenderUserId());
        message.setReceiverUserId(messageDTO.getReceiverUserId());
        message.setConversationId(conversationId);
        message.setSeq(msgSeq);
        message.setType(messageDTO.getType());
        message.setContent(messageDTO.getContent());
        message.setContentMetadata(messageDTO.getContentMetadata());
        message.setSendTime(new Date(nowMs));
        message.setDeliveryMethod(messageDTO.getDeliveryMethod());
        try {
            int insert = messageMapper.insert(message);
            if (insert == 0) {
                throw new BusinessException("saveMessage error");
            }
        } catch (DuplicateKeyException e) {
            Message existing = findExistingDuplicateMessage(
                    messageDTO.getSenderUserId(), clientMsgId, msgId, conversationId, msgSeq);
            if (existing != null) {
                log.info("DB idempotent hit: sender={}, clientMsgId={} -> existing msgId={}, seq={}",
                        messageDTO.getSenderUserId(), clientMsgId, existing.getId(), existing.getSeq());
                return new MessageSaveResult(existing.getId(), existing.getSeq(), true);
            }
            log.debug("Duplicate message ignored: id={}, conversationId={}, seq={}",
                    msgId, conversationId, msgSeq);
            return new MessageSaveResult(msgId, msgSeq, true);
        }
        if (conversationId != null && msgSeq != null && msgSeq > 0) {
            conversationSeqMapper.upsertMaxSeq(conversationId, msgSeq);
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
        // 发件箱：发送方自己发的视为已读（推进 read_seq = msgSeq），同时更新 last_msg_id / last_msg_time
        Long senderSessionId = ensureAndTouchSession(
                sessionByUserId.get(messageDTO.getSenderUserId()),
                messageDTO.getSenderUserId(),
                messageDTO.getReceiverUserId(),
                messageDTO.getDeliveryMethod(),
                msgId,
                nowMs,
                msgSeq);
        UserMessageBox outboxUserMessageBox = UserMessageBox
                .builder()
                .id(IdGen.genId())
                .userId(messageDTO.getSenderUserId())
                .sessionId(senderSessionId)
                .msgId(message.getId())
                .boxType(MessageBoxType.OUTBOX)
                .build();
        userMessageBoxes.add(outboxUserMessageBox);

        // 收件箱：接收方仅刷新 last_msg_id / last_msg_time 与复活会话，不推进 read_seq
        List<String> userIds = getUserIdByDeliveryMethod(messageDTO.getReceiverUserId().toString(), messageDTO.getDeliveryMethod());
        for (String userId : userIds) {
            if (userId.equals(messageDTO.getSenderUserId().toString())) {
                continue;
            }
            Long targetUid = Long.valueOf(userId);
            Long peerId = messageDTO.getDeliveryMethod().equals(DeliveryMethod.SINGLE)
                    ? messageDTO.getSenderUserId()
                    : messageDTO.getReceiverUserId();
            Long receiverSessionId = ensureAndTouchSession(
                    sessionByUserId.get(targetUid),
                    targetUid,
                    peerId,
                    messageDTO.getDeliveryMethod(),
                    msgId,
                    nowMs,
                    null);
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
        return new MessageSaveResult(message.getId(), msgSeq, false);
    }

    private Message findExistingDuplicateMessage(
            Long senderUserId,
            Long clientMsgId,
            long msgId,
            String conversationId,
            Long seq) {
        if (senderUserId != null && clientMsgId != null && clientMsgId > 0) {
            QueryWrapper<Message> qw = new QueryWrapper<>();
            qw.select("id", "seq")
                    .eq("sender_user_id", senderUserId)
                    .eq("client_msg_id", clientMsgId)
                    .last("LIMIT 1");
            Message found = messageMapper.selectOne(qw);
            if (found != null) {
                return found;
            }
        }
        if (msgId > 0) {
            Message byId = messageMapper.selectById(msgId);
            if (byId != null) {
                return byId;
            }
        }
        if (conversationId != null && !conversationId.isBlank() && seq != null && seq > 0) {
            QueryWrapper<Message> qw = new QueryWrapper<>();
            qw.select("id", "seq")
                    .eq("conversation_id", conversationId)
                    .eq("seq", seq)
                    .last("LIMIT 1");
            return messageMapper.selectOne(qw);
        }
        return null;
    }

    private Long ensureAndTouchSession(
            Session existing,
            Long userId,
            Long receiverUserId,
            DeliveryMethod deliveryMethod,
            Long lastMsgId,
            long lastMsgTime,
            Long advanceReadSeq) {
        if (existing != null) {
            sessionMapper.touchSessionOnMessage(existing.getId(), lastMsgId, lastMsgTime, advanceReadSeq);
            return existing.getId();
        }
        Session created = Session.builder()
                .id(IdGen.genId())
                .userId(userId)
                .receiverUserId(receiverUserId)
                .deliveryMethod(deliveryMethod)
                .isDeleted(false)
                .readSeq(advanceReadSeq != null && advanceReadSeq > 0 ? advanceReadSeq : 0L)
                .lastMsgId(lastMsgId)
                .lastMsgTime(lastMsgTime)
                .build();
        int inserted = sessionMapper.insertIgnore(created);
        if (inserted > 0) {
            return created.getId();
        }
        try (HintManager hintManager = HintManager.getInstance()) {
            hintManager.setWriteRouteOnly();
            QueryWrapper<Session> qw = new QueryWrapper<Session>()
                    .select("id")
                    .eq("user_id", userId)
                    .eq("receiver_user_id", receiverUserId);
            Session concurrent = sessionMapper.selectOne(qw);
            if (concurrent != null) {
                sessionMapper.touchSessionOnMessage(concurrent.getId(), lastMsgId, lastMsgTime, advanceReadSeq);
                return concurrent.getId();
            }
        }
        throw new BusinessException("Failed to create or locate session for user=" + userId + ", receiver=" + receiverUserId);
    }

    private List<String> getUserIdByDeliveryMethod(String id, DeliveryMethod deliveryMethod) {
        if (deliveryMethod.equals(DeliveryMethod.SINGLE)) {
            return List.of(id);
        } else {
            return findUserIdByGroupId(id);
        }
    }

    @Override
    public PageInfo<MessageInfo> findMessages(String userId, String sessionId, String prevMsgId, Integer pageNum, Integer pageSize) {
        return findMessages(userId, sessionId, prevMsgId, null, pageNum, pageSize);
    }

    @Override
    public PageInfo<MessageInfo> findMessages(
            String userId,
            String sessionId,
            String prevMsgId,
            Long beforeSeq,
            Integer pageNum,
            Integer pageSize) {
        int safeSize = pageSize == null || pageSize <= 0 ? 20 : Math.min(pageSize, 100);
        Long uid = Long.valueOf(userId);
        Long sid = Long.valueOf(sessionId);

        Session session = sessionMapper.selectOne(new QueryWrapper<Session>()
                .eq("id", sid)
                .eq("user_id", uid));
        if (session == null || session.getReceiverUserId() == null || session.getDeliveryMethod() == null) {
            return PageInfo.of(new ArrayList<>());
        }

        String conversationId = ConversationIdUtil.of(uid, session.getReceiverUserId(), session.getDeliveryMethod());
        Long effectiveBeforeSeq = beforeSeq;
        boolean needLegacyFallback = false;

        // 兼容老版 web-ui 仅传 prevMsgId 的场景：自动换算为对应消息的 seq
        if ((effectiveBeforeSeq == null || effectiveBeforeSeq <= 0) && prevMsgId != null && !prevMsgId.isBlank()) {
            try {
                Long prevIdVal = Long.valueOf(prevMsgId);
                Long resolvedSeq = messageMapper.findSeqByBoxOrMsgId(uid, sid, prevIdVal);
                if (resolvedSeq != null && resolvedSeq > 0) {
                    effectiveBeforeSeq = resolvedSeq;
                } else {
                    needLegacyFallback = true;
                }
            } catch (NumberFormatException e) {
                needLegacyFallback = true;
            }
        }

        if (!needLegacyFallback) {
            List<MessageInfo> rows = messageMapper.findSessionMessagesBeforeSeq(
                    uid, sid, conversationId, effectiveBeforeSeq, safeSize + 1);
            if (rows != null && !rows.isEmpty()) {
                boolean hasNext = rows.size() > safeSize;
                List<MessageInfo> pageList = hasNext ? new ArrayList<>(rows.subList(0, safeSize)) : rows;
                sanitizeClientMsgId(pageList, uid);
                PageInfo<MessageInfo> pageInfo = new PageInfo<>();
                pageInfo.setList(pageList);
                pageInfo.setPageNum(1);
                pageInfo.setPageSize(safeSize);
                pageInfo.setHasNextPage(hasNext);
                // 保持与客户端现有 total > list.size() 判断兼容，省去一次 COUNT(*)
                pageInfo.setTotal(hasNext ? pageList.size() + 1L : pageList.size());
                return pageInfo;
            }
            // 若已指定 beforeSeq 但查无更早数据，直接返回空页（不走旧表）
            if (effectiveBeforeSeq != null && effectiveBeforeSeq > 0) {
                PageInfo<MessageInfo> empty = new PageInfo<>();
                empty.setList(new ArrayList<>());
                empty.setPageNum(1);
                empty.setPageSize(safeSize);
                empty.setHasNextPage(false);
                empty.setTotal(0);
                return empty;
            }
        }

        // 历史无 seq / 无 conversation_id 老数据兜底
        return findMessagesLegacy(userId, sessionId, prevMsgId, pageNum != null ? pageNum : 1, safeSize);
    }

    private PageInfo<MessageInfo> findMessagesLegacy(String userId, String sessionId, String prevMsgId, Integer pageNum, Integer pageSize) {
        PageHelper.startPage(pageNum, pageSize);
        QueryWrapper<UserMessageBox> userMessageBoxQueryWrapper = new QueryWrapper<>();
        userMessageBoxQueryWrapper.select("id", "msg_id");
        userMessageBoxQueryWrapper.eq("user_id", userId);
        userMessageBoxQueryWrapper.eq("session_id", sessionId);
        if (prevMsgId != null && !prevMsgId.isBlank()) {
            userMessageBoxQueryWrapper.lt("id", prevMsgId);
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
        sanitizeClientMsgId(messageInfos, Long.valueOf(userId));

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
        if (messageId == null || messageId.isBlank()) {
            return false;
        }
        UserMessageBox targetBox = null;
        if (userId != null && !userId.isBlank()) {
            targetBox = userMessageBoxMapper.selectOne(new QueryWrapper<UserMessageBox>()
                    .eq("user_id", userId)
                    .eq("msg_id", messageId)
                    .last("LIMIT 1"));
            if (targetBox == null) {
                targetBox = userMessageBoxMapper.selectOne(new QueryWrapper<UserMessageBox>()
                        .eq("id", messageId)
                        .eq("user_id", userId)
                        .last("LIMIT 1"));
            }
        } else {
            targetBox = userMessageBoxMapper.selectById(messageId);
        }
        if (targetBox == null) {
            return false;
        }
        boolean deleted = userMessageBoxMapper.deleteById(targetBox.getId()) > 0;
        if (deleted && targetBox.getSessionId() != null) {
            refreshSessionLastMessageIfDeleted(targetBox.getUserId(), targetBox.getSessionId(), targetBox.getMsgId());
        }
        return deleted;
    }

    private void refreshSessionLastMessageIfDeleted(Long userId, Long sessionId, Long deletedMsgId) {
        try {
            Session session = sessionMapper.selectById(sessionId);
            if (session == null || deletedMsgId == null || !deletedMsgId.equals(session.getLastMsgId())) {
                return;
            }
            UserMessageBox latestBox = userMessageBoxMapper.selectOne(new QueryWrapper<UserMessageBox>()
                    .eq("user_id", userId)
                    .eq("session_id", sessionId)
                    .orderByDesc("id")
                    .last("LIMIT 1"));
            if (latestBox == null) {
                sessionMapper.refreshSessionLastMessage(sessionId, null, 0L);
                return;
            }
            Message latestMsg = messageMapper.selectById(latestBox.getMsgId());
            long ts = latestMsg != null && latestMsg.getSendTime() != null ? latestMsg.getSendTime().getTime() : 0L;
            sessionMapper.refreshSessionLastMessage(sessionId, latestBox.getMsgId(), ts);
        } catch (Exception e) {
            log.warn("Refresh session last_msg_id after delete failed: sessionId={}, err={}", sessionId, e.getMessage());
        }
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
        return syncMessages(null, conversationId, afterSeq, limit);
    }

    @Override
    public List<MessageInfo> syncMessages(String userId, String conversationId, Long afterSeq, Integer limit) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        long startSeq = afterSeq != null && afterSeq >= 0 ? afterSeq : 0L;
        int safeLimit = limit == null ? 100 : Math.min(Math.max(limit, 1), 200);
        if (userId != null && !userId.isBlank()) {
            Long uid = Long.valueOf(userId);
            Session session = findSessionByConversation(uid, conversationId);
            if (session == null) {
                return List.of();
            }
            List<MessageInfo> list = messageMapper.findSessionMessagesAfterSeq(uid, session.getId(), conversationId, startSeq, safeLimit);
            sanitizeClientMsgId(list, uid);
            return list != null ? list : List.of();
        }
        List<MessageInfo> list = messageMapper.findMessagesAfterSeq(conversationId, startSeq, safeLimit);
        sanitizeClientMsgId(list, null);
        return list != null ? list : List.of();
    }

    @Override
    public BatchSyncResponse batchSyncMessages(String userId, BatchSyncRequest request) {
        if (userId == null || userId.isBlank() || request == null || request.getItems() == null || request.getItems().isEmpty()) {
            return new BatchSyncResponse(Map.of());
        }
        Long uid = Long.valueOf(userId);
        List<BatchSyncRequest.Item> items = request.getItems().size() > MAX_BATCH_SYNC_ITEMS
                ? request.getItems().subList(0, MAX_BATCH_SYNC_ITEMS)
                : request.getItems();

        Map<String, BatchSyncResponse.ConversationSyncResult> resultMap = new LinkedHashMap<>();
        int remainingBudget = MAX_BATCH_SYNC_TOTAL;

        for (BatchSyncRequest.Item item : items) {
            if (item == null || remainingBudget <= 0) {
                continue;
            }
            Session session = null;
            if (item.getSessionId() != null) {
                session = sessionMapper.selectOne(new QueryWrapper<Session>()
                        .eq("id", item.getSessionId())
                        .eq("user_id", uid));
            }
            String convId = item.getConversationId();
            if (session == null && convId != null && !convId.isBlank()) {
                session = findSessionByConversation(uid, convId);
            }
            if (session == null || session.getReceiverUserId() == null || session.getDeliveryMethod() == null) {
                continue;
            }
            if (convId == null || convId.isBlank()) {
                convId = ConversationIdUtil.of(uid, session.getReceiverUserId(), session.getDeliveryMethod());
            }

            long afterSeq = item.getAfterSeq() != null && item.getAfterSeq() >= 0 ? item.getAfterSeq() : 0L;
            int perLimit = item.getLimit() == null || item.getLimit() <= 0
                    ? 50
                    : Math.min(item.getLimit(), MAX_BATCH_SYNC_PER_ITEM);
            int effectiveLimit = Math.min(perLimit, remainingBudget);

            List<MessageInfo> rows = messageMapper.findSessionMessagesAfterSeq(
                    uid, session.getId(), convId, afterSeq, effectiveLimit + 1);
            boolean hasMore = rows != null && rows.size() > effectiveLimit;
            List<MessageInfo> trimmed = rows == null
                    ? List.of()
                    : (hasMore ? new ArrayList<>(rows.subList(0, effectiveLimit)) : rows);
            sanitizeClientMsgId(trimmed, uid);

            long maxSeq = afterSeq;
            for (MessageInfo m : trimmed) {
                if (m.getSeq() != null && m.getSeq() > maxSeq) {
                    maxSeq = m.getSeq();
                }
            }
            remainingBudget -= trimmed.size();
            resultMap.put(convId, new BatchSyncResponse.ConversationSyncResult(trimmed, hasMore, maxSeq));
        }
        return new BatchSyncResponse(resultMap);
    }

    @Override
    public MessageAroundResponse findMessagesAround(
            String userId,
            String sessionId,
            Long targetSeq,
            Long targetMsgId,
            Integer before,
            Integer after) {
        if (userId == null || userId.isBlank() || sessionId == null || sessionId.isBlank()) {
            return new MessageAroundResponse(List.of(), false, false, false, 0L);
        }
        int safeBefore = before == null || before < 0 ? 15 : Math.min(before, 50);
        int safeAfter = after == null || after < 0 ? 15 : Math.min(after, 50);
        Long uid = Long.valueOf(userId);
        Long sid = Long.valueOf(sessionId);

        Session session = sessionMapper.selectOne(new QueryWrapper<Session>()
                .eq("id", sid)
                .eq("user_id", uid));
        if (session == null || session.getReceiverUserId() == null || session.getDeliveryMethod() == null) {
            return new MessageAroundResponse(List.of(), false, false, false, 0L);
        }
        String conversationId = ConversationIdUtil.of(uid, session.getReceiverUserId(), session.getDeliveryMethod());

        Long resolvedSeq = targetSeq;
        if ((resolvedSeq == null || resolvedSeq <= 0) && targetMsgId != null && targetMsgId > 0) {
            resolvedSeq = messageMapper.findSeqByBoxOrMsgId(uid, sid, targetMsgId);
            if (resolvedSeq == null || resolvedSeq <= 0) {
                Message direct = messageMapper.selectById(targetMsgId);
                if (direct != null && conversationId.equals(direct.getConversationId()) && direct.getSeq() != null) {
                    resolvedSeq = direct.getSeq();
                }
            }
        }
        if (resolvedSeq == null || resolvedSeq <= 0) {
            return new MessageAroundResponse(List.of(), false, false, false, 0L);
        }

        // 查询 <= resolvedSeq（最多取 target + safeBefore + 1 条探针）
        List<MessageInfo> beforeRaw = messageMapper.findSessionMessagesAtOrBeforeSeq(
                uid, sid, conversationId, resolvedSeq, safeBefore + 2);
        MessageInfo targetMsg = null;
        List<MessageInfo> olderList = new ArrayList<>();
        if (beforeRaw != null) {
            for (MessageInfo m : beforeRaw) {
                if (m.getSeq() != null && m.getSeq().equals(resolvedSeq) && targetMsg == null) {
                    targetMsg = m;
                } else {
                    olderList.add(m);
                }
            }
        }
        boolean hasOlder = olderList.size() > safeBefore;
        if (hasOlder) {
            olderList = new ArrayList<>(olderList.subList(0, safeBefore));
        }
        java.util.Collections.reverse(olderList);

        // 查询 > resolvedSeq（最多取 safeAfter + 1 条探针）
        List<MessageInfo> afterRaw = messageMapper.findSessionMessagesAfterSeq(
                uid, sid, conversationId, resolvedSeq, safeAfter + 1);
        boolean hasNewer = afterRaw != null && afterRaw.size() > safeAfter;
        List<MessageInfo> newerList = afterRaw == null
                ? List.of()
                : (hasNewer ? new ArrayList<>(afterRaw.subList(0, safeAfter)) : afterRaw);

        List<MessageInfo> combined = new ArrayList<>(olderList.size() + (targetMsg != null ? 1 : 0) + newerList.size());
        combined.addAll(olderList);
        if (targetMsg != null) {
            combined.add(targetMsg);
        }
        combined.addAll(newerList);
        sanitizeClientMsgId(combined, uid);

        return new MessageAroundResponse(combined, hasOlder, hasNewer, targetMsg != null, resolvedSeq);
    }

    /**
     * 仅对本人发送的消息保留 clientMsgId，供客户端在 ACK 丢失且消息先由 HTTP 同步回来的场景按 (senderId, clientMsgId) 精准合并；
     * 非本人发送的消息置空，避免泄露其他用户的本地客户端 ID。
     */
    private void sanitizeClientMsgId(List<MessageInfo> list, Long viewerUserId) {
        if (list == null || list.isEmpty()) {
            return;
        }
        for (MessageInfo info : list) {
            if (info == null) {
                continue;
            }
            if (viewerUserId == null || !viewerUserId.equals(info.getSenderUserId())) {
                info.setClientMsgId(null);
            }
        }
    }

    private Session findSessionByConversation(Long userId, String conversationId) {
        if (userId == null || conversationId == null || conversationId.isBlank()) {
            return null;
        }
        Long receiverId = null;
        if (conversationId.startsWith("G:")) {
            try {
                receiverId = Long.valueOf(conversationId.substring(2));
            } catch (NumberFormatException ignored) {
                return null;
            }
        } else if (conversationId.startsWith("S:")) {
            String[] parts = conversationId.substring(2).split("_");
            if (parts.length != 2) {
                return null;
            }
            try {
                long u1 = Long.parseLong(parts[0]);
                long u2 = Long.parseLong(parts[1]);
                if (userId.equals(u1)) {
                    receiverId = u2;
                } else if (userId.equals(u2)) {
                    receiverId = u1;
                } else {
                    return null;
                }
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (receiverId == null) {
            return null;
        }
        return sessionMapper.selectOne(new QueryWrapper<Session>()
                .eq("user_id", userId)
                .eq("receiver_user_id", receiverId)
                .last("LIMIT 1"));
    }
}
