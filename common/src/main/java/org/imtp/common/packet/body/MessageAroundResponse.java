package org.imtp.common.packet.body;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.Collections;
import java.util.List;

/**
 * 按目标 seq/msgId 拉取前后上下文窗口响应（messages 按 seq 升序排列）
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class MessageAroundResponse {

    private List<MessageInfo> messages = Collections.emptyList();
    private boolean hasOlder;
    private boolean hasNewer;
    private boolean targetExists;
    private Long targetSeq;
}
