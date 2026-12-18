package org.imtp.protocol.enums

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

@Serializable(with = CommandSerializer::class)
enum class Command(val cmdCode: Byte, val desc: String) {
    AUTHORIZATION_REQ(120.toByte(), "授权请求"),
    AUTHORIZATION_RES((-120).toByte(), "授权响应"),
    CHAT_MESSAGE(0x20.toByte(), "聊天消息"),
    SIGNALING(0x21.toByte(), "WebRTC信令"),
    SYSTEM_NOTIFY(0x22.toByte(), "系统通知"),
    MSG_RES((-1).toByte(), "通用消息响应"),
    HEARTBEAT_PING(127.toByte(), "心跳请求"),
    HEARTBEAT_PONG((-127).toByte(), "心跳响应"),
    ;

    companion object {
        fun find(code: Byte): Command? = entries.firstOrNull { it.cmdCode == code }
        fun find(code: Int): Command? = find(code.toByte())
    }
}

object CommandSerializer : KSerializer<Command> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("org.imtp.protocol.enums.Command", PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: Command) {
        encoder.encodeInt(value.cmdCode.toInt())
    }

    override fun deserialize(decoder: Decoder): Command {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonPrimitive) {
                element.intOrNull?.let { code ->
                    return Command.find(code)
                        ?: throw IllegalArgumentException("Unknown Command code: $code")
                }
                val content = element.content
                return Command.entries.firstOrNull { it.name.equals(content, ignoreCase = true) }
                    ?: content.toIntOrNull()?.let { Command.find(it) }
                    ?: throw IllegalArgumentException("Unknown Command: $content")
            }
        }
        val code = decoder.decodeInt()
        return Command.find(code) ?: throw IllegalArgumentException("Unknown Command code: $code")
    }
}

@Serializable(with = MessageTypeSerializer::class)
enum class MessageType(val value: Int, val desc: String) {
    TEXT(1, "文本"),
    VOICE(2, "语音"),
    MEME(3, "表情包"),
    IMAGE(4, "图片"),
    VIDEO(5, "视频"),
    FILE(6, "文件"),
    VOICE_CALL(7, "语音通话"),
    VIDEO_CALL(8, "视频通话"),
    ;

    val byteValue: Byte get() = value.toByte()

    companion object {
        private val byValue = entries.associateBy { it.value }
        fun findByValue(value: Int): MessageType? = byValue[value]
        fun requireByValue(value: Int): MessageType =
            byValue[value] ?: throw IllegalArgumentException("Unknown MessageType value: $value")
    }
}

object MessageTypeSerializer : KSerializer<MessageType> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("org.imtp.protocol.enums.MessageType", PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: MessageType) {
        encoder.encodeInt(value.value)
    }

    override fun deserialize(decoder: Decoder): MessageType {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonPrimitive) {
                element.intOrNull?.let { return MessageType.requireByValue(it) }
                val content = element.content
                return MessageType.entries.firstOrNull { it.name.equals(content, ignoreCase = true) }
                    ?: content.toIntOrNull()?.let { MessageType.requireByValue(it) }
                    ?: throw IllegalArgumentException("Unknown MessageType: $content")
            }
        }
        return MessageType.requireByValue(decoder.decodeInt())
    }
}

/**
 * 消息回执状态：使用显式固定 wire code（禁止依赖 ordinal 隐式变化）
 */
@Serializable
enum class MessageState(val code: Byte) {
    DELIVERED(0),
    READ(1),
    FAILED(2),
    ;

    companion object {
        fun find(code: Byte): MessageState? = entries.firstOrNull { it.code == code }
    }
}

@Serializable
enum class DeliveryMethod {
    SINGLE,
    GROUP,
}

@Serializable(with = SignalingTypeSerializer::class)
enum class SignalingType(val value: Int, val desc: String) {
    PRE_OFFER(1, "预提案"),
    OFFER(2, "提案"),
    ANSWER(3, "应答"),
    CANDIDATE(4, "候选地址"),
    BUSY(5, "忙线"),
    CLOSE(6, "关闭"),
    ;

    val byteValue: Byte get() = value.toByte()

    companion object {
        private val byValue = entries.associateBy { it.value }
        fun findByValue(value: Int): SignalingType? = byValue[value]
        fun requireByValue(value: Int): SignalingType =
            byValue[value] ?: throw IllegalArgumentException("Unknown SignalingType value: $value")
    }
}

object SignalingTypeSerializer : KSerializer<SignalingType> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("org.imtp.protocol.enums.SignalingType", PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: SignalingType) {
        encoder.encodeInt(value.value)
    }

    override fun deserialize(decoder: Decoder): SignalingType {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonPrimitive) {
                element.intOrNull?.let { return SignalingType.requireByValue(it) }
                val content = element.content
                return SignalingType.entries.firstOrNull { it.name.equals(content, ignoreCase = true) }
                    ?: content.toIntOrNull()?.let { SignalingType.requireByValue(it) }
                    ?: throw IllegalArgumentException("Unknown SignalingType: $content")
            }
        }
        return SignalingType.requireByValue(decoder.decodeInt())
    }
}

@Serializable(with = SystemNotifyTypeSerializer::class)
enum class SystemNotifyType(val value: Int, val desc: String) {
    SESSION_READ(1, "会话已读多端同步"),
    SESSION_DELETE(2, "会话删除多端同步"),
    ;

    val byteValue: Byte get() = value.toByte()

    companion object {
        private val byValue = entries.associateBy { it.value }
        fun findByValue(value: Int): SystemNotifyType? = byValue[value]
        fun requireByValue(value: Int): SystemNotifyType =
            byValue[value] ?: throw IllegalArgumentException("Unknown SystemNotifyType value: $value")
    }
}

object SystemNotifyTypeSerializer : KSerializer<SystemNotifyType> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("org.imtp.protocol.enums.SystemNotifyType", PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: SystemNotifyType) {
        encoder.encodeInt(value.value)
    }

    override fun deserialize(decoder: Decoder): SystemNotifyType {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonPrimitive) {
                element.intOrNull?.let { return SystemNotifyType.requireByValue(it) }
                val content = element.content
                return SystemNotifyType.entries.firstOrNull { it.name.equals(content, ignoreCase = true) }
                    ?: content.toIntOrNull()?.let { SystemNotifyType.requireByValue(it) }
                    ?: throw IllegalArgumentException("Unknown SystemNotifyType: $content")
            }
        }
        return SystemNotifyType.requireByValue(decoder.decodeInt())
    }
}

@Serializable
enum class CallStatus {
    COMPLETED,
    REFUSED,
    CANCELLED,
    INTERRUPTED,
}

enum class CodecType(val code: Byte) {
    BINARY(0),
    JSON(1),
    PROTOBUF(2),
    ;

    companion object {
        fun find(code: Int): CodecType = entries.firstOrNull { it.code.toInt() == code } ?: BINARY
    }
}

enum class ProtocolVersion(val ver: Byte) {
    VER1(0x01),
    ;

    companion object {
        fun find(ver: Byte): ProtocolVersion? = entries.firstOrNull { it.ver == ver }
    }
}

@Serializable
enum class ClientType {
    PC,
    APP,
    WEB,
}

@Serializable
enum class Gender {
    MALE,
    FEMALE,
}
