package org.imtp.api.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.imtp.api.domain.entity.ConversationSeq;

import java.util.Collection;
import java.util.List;

@Mapper
public interface ConversationSeqMapper extends BaseMapper<ConversationSeq> {

    Long findMaxSeq(@Param("conversationId") String conversationId);

    List<ConversationSeq> findByConversationIds(@Param("conversationIds") Collection<String> conversationIds);

    int upsertMaxSeq(@Param("conversationId") String conversationId, @Param("seq") Long seq);
}
