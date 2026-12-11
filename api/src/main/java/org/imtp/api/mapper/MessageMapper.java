package org.imtp.api.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.imtp.api.domain.entity.Message;
import org.imtp.common.packet.body.MessageInfo;

import java.util.Collection;
import java.util.List;

@Mapper
public interface MessageMapper extends BaseMapper<Message> {

    List<MessageInfo> findMessageByIds(@Param("msgIds") List<Long> msgIds);

    List<MessageInfo> findLatestMessageInfoByIds(@Param("messageIds") Collection<Long> messageIds);

    List<MessageInfo> findMessagesAfterSeq(
            @Param("conversationId") String conversationId,
            @Param("afterSeq") Long afterSeq,
            @Param("limit") Integer limit);

    Long findMaxSeqByConversationId(@Param("conversationId") String conversationId);
}
