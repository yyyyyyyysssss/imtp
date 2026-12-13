package org.imtp.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.Getter;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 系统通知子类型（承载于 Command.SYSTEM_NOTIFY 的 Body 内）
 */
@Getter
public enum SystemNotifyType {

    SESSION_READ(1, "会话已读多端同步"),
    SESSION_DELETE(2, "会话删除多端同步"),
    ;

    private final Integer value;
    private final String desc;

    private static final Map<Integer, SystemNotifyType> VALUE_MAP = Stream.of(values())
            .collect(Collectors.toUnmodifiableMap(SystemNotifyType::getValue, v -> v));

    SystemNotifyType(int value, String desc) {
        this.value = value;
        this.desc = desc;
    }

    @JsonValue
    public Integer getValue() {
        return value;
    }

    public byte getByteValue() {
        return value.byteValue();
    }

    @JsonCreator
    public static SystemNotifyType findByValue(Integer value) {
        if (value == null) {
            return null;
        }
        SystemNotifyType type = VALUE_MAP.get(value);
        if (type == null) {
            throw new IllegalArgumentException("Unknown SystemNotifyType value: " + value);
        }
        return type;
    }
}
