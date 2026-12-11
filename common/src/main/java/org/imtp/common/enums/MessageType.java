package org.imtp.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.Getter;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 业务聊天消息内容类型（与协议层 Command 解耦，值与数据库 im_msg.type 一致）
 */
@Getter
public enum MessageType {

    TEXT(1, "文本"),
    VOICE(2, "语音"),
    MEME(3, "表情包"),
    IMAGE(4, "图片"),
    VIDEO(5, "视频"),
    FILE(6, "文件"),
    VOICE_CALL(7, "语音通话"),
    VIDEO_CALL(8, "视频通话"),
    ;

    private final Integer value;
    private final String desc;

    private static final Map<Integer, MessageType> VALUE_MAP = Stream.of(values())
            .collect(Collectors.toUnmodifiableMap(MessageType::getValue, v -> v));

    MessageType(int value, String desc) {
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
    public static MessageType findByValue(Integer value) {
        if (value == null) {
            return null;
        }
        MessageType type = VALUE_MAP.get(value);
        if (type == null) {
            throw new IllegalArgumentException("Unknown MessageType value: " + value);
        }
        return type;
    }

    public static MessageType findMessageTypeByValue(Integer value) {
        return findByValue(value);
    }
}
