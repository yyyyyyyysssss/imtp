package org.imtp.common.enums;

import lombok.Getter;

/**
 * Header.reserved bit 1..2 编码格式标识
 */
@Getter
public enum CodecType {

    BINARY((byte) 0),
    JSON((byte) 1),
    PROTOBUF((byte) 2),
    ;

    private final byte code;

    CodecType(byte code) {
        this.code = code;
    }

    public static CodecType find(int code) {
        for (CodecType type : values()) {
            if (type.code == code) {
                return type;
            }
        }
        return BINARY;
    }
}
