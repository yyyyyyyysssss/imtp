package org.imtp.common.packet.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.imtp.common.enums.SystemNotifyType;

/**
 * api -> server 跨服务多端系统通知事件（经由共用 Redis Pub/Sub 投递）
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class SystemNotifyEvent {

    public static final String REDIS_TOPIC = "im_system_notify";

    private Long targetUserId;
    private SystemNotifyType notifyType;
    private String content;
}
