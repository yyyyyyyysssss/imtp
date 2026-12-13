package org.imtp.common.packet.body;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 多会话批量增量同步响应 DTO
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class BatchSyncResponse {

    private Map<String, ConversationSyncResult> results = Collections.emptyMap();

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ConversationSyncResult {
        private List<MessageInfo> messages = Collections.emptyList();
        private boolean hasMore;
        private Long maxSeq;
    }
}
