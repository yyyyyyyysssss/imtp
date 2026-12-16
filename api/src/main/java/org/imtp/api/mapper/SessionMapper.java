package org.imtp.api.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.imtp.common.packet.body.UserSessionInfo;
import org.imtp.api.domain.entity.Session;

import java.util.List;

@Mapper
public interface SessionMapper extends BaseMapper<Session> {

    List<UserSessionInfo> findSessionByUserId(@Param("userId") String userId);

    List<UserSessionInfo> findSessionPageByUserId(
            @Param("userId") String userId,
            @Param("cursorTime") Long cursorTime,
            @Param("cursorId") Long cursorId,
            @Param("limit") Integer limit);

    int advanceReadSeq(
            @Param("userId") Long userId,
            @Param("sessionId") Long sessionId,
            @Param("readSeq") Long readSeq);

    int insertIgnore(Session session);

    int touchSessionOnMessage(
            @Param("sessionId") Long sessionId,
            @Param("lastMsgId") Long lastMsgId,
            @Param("lastMsgTime") Long lastMsgTime,
            @Param("advanceReadSeq") Long advanceReadSeq);

    int refreshSessionLastMessage(
            @Param("sessionId") Long sessionId,
            @Param("lastMsgId") Long lastMsgId,
            @Param("lastMsgTime") Long lastMsgTime);

}
