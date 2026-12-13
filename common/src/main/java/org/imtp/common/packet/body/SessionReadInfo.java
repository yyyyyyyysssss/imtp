package org.imtp.common.packet.body;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 会话已读游标同步载荷（用于 REST 上报与 SYSTEM_NOTIFY 多端广播）
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class SessionReadInfo {

    private Long sessionId;
    private String conversationId;
    private Long readSeq;
}
