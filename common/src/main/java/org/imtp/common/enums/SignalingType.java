package org.imtp.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.Getter;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * WebRTC 信令子类型（承载于 Command.SIGNALING 的 Body 内）
 */
@Getter
public enum SignalingType {

    PRE_OFFER(1, "预提案"),
    OFFER(2, "提案"),
    ANSWER(3, "应答"),
    CANDIDATE(4, "候选地址"),
    BUSY(5, "忙线"),
    CLOSE(6, "关闭"),
    ;

    private final Integer value;
    private final String desc;

    private static final Map<Integer, SignalingType> VALUE_MAP = Stream.of(values())
            .collect(Collectors.toUnmodifiableMap(SignalingType::getValue, v -> v));

    SignalingType(int value, String desc) {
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
    public static SignalingType findByValue(Integer value) {
        if (value == null) {
            return null;
        }
        SignalingType type = VALUE_MAP.get(value);
        if (type == null) {
            throw new IllegalArgumentException("Unknown SignalingType value: " + value);
        }
        return type;
    }
}
