package org.imtp.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.Getter;

/**
 * 传输层协议大类指令（与具体业务消息类型解耦）
 */
@Getter
public enum Command {

    AUTHORIZATION_REQ((byte) 120, "授权请求"),
    AUTHORIZATION_RES((byte) -120, "授权响应"),

    CHAT_MESSAGE((byte) 0x20, "聊天消息"),
    SIGNALING((byte) 0x21, "WebRTC信令"),
    SYSTEM_NOTIFY((byte) 0x22, "系统通知"),

    MSG_RES((byte) -1, "通用消息响应"),

    HEARTBEAT_PING((byte) 127, "心跳请求"),
    HEARTBEAT_PONG((byte) -127, "心跳响应"),
    ;

    private final byte cmdCode;
    private final String desc;

    Command(byte cmdCode, String desc) {
        this.cmdCode = cmdCode;
        this.desc = desc;
    }

    @JsonCreator
    public static Command find(byte c) {
        for (Command command : Command.values()) {
            if (command.cmdCode == c) {
                return command;
            }
        }
        return null;
    }

    public static Command find(int c) {
        return find((byte) c);
    }

    @JsonValue
    public byte getCmdCode() {
        return cmdCode;
    }
}
