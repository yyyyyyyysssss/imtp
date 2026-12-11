package org.imtp.api.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.*;

import java.util.Date;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("im_conversation_seq")
public class ConversationSeq {

    @TableId(value = "conversation_id", type = IdType.INPUT)
    private String conversationId;

    @TableField("max_seq")
    private Long maxSeq;

    @TableField("update_time")
    private Date updateTime;
}
