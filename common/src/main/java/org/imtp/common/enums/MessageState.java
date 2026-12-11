package org.imtp.common.enums;

/**
 * 消息回执状态
 */
public enum MessageState {

    DELIVERED,
    READ,
    FAILED;

    public static MessageState find(byte s) {
        for (MessageState state : MessageState.values()) {
            if ((byte) state.ordinal() == s) {
                return state;
            }
        }
        return null;
    }
}
