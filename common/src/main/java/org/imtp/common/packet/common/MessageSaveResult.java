package org.imtp.common.packet.common;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 内部消息持久化结果（api -> server）：
 * 区分首次落库与命中数据库唯一索引（uk_sender_client_msg / uk_conv_seq）幂等返回，
 * 以便 server 补发正确的 (msgId, seq) ACK 且不重复转发。
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class MessageSaveResult {

    private Long msgId;
    private Long seq;
    private boolean duplicate;
}
