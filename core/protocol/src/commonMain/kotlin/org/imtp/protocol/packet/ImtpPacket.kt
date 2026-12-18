package org.imtp.protocol.packet

import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.enums.Command
import org.imtp.protocol.enums.MessageState
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.enums.SignalingType
import org.imtp.protocol.enums.SystemNotifyType
import org.imtp.protocol.frame.ByteReader
import org.imtp.protocol.frame.ByteWriter
import org.imtp.protocol.frame.CorruptedFrameException
import org.imtp.protocol.frame.ImtpHeader
import org.imtp.protocol.util.ConversationIdUtil
import org.imtp.protocol.util.ProtocolJson

/**
 * Strongly-typed sealed hierarchy covering all 8 IMTP protocol commands.
 */
sealed interface ImtpPacket {
    val header: ImtpHeader
    val verify: Short

    val sender: Long get() = header.sender
    val receiver: Long get() = header.receiver
    val command: Command get() = header.cmd
    val isGroup: Boolean get() = header.groupFlag

    fun encodeBody(writer: ByteWriter)
}

data class AuthenticationRequest(
    val token: String,
    override val header: ImtpHeader = ImtpHeader(
        sender = 0L,
        receiver = 0L,
        cmd = Command.AUTHORIZATION_REQ,
    ),
    override val verify: Short = 0,
) : ImtpPacket {
    init {
        require(token.isNotEmpty()) { "token must not be empty" }
    }

    override fun encodeBody(writer: ByteWriter) {
        writer.writeBytes(token.encodeToByteArray())
    }

    companion object {
        fun decode(reader: ByteReader, header: ImtpHeader, verify: Short = 0): AuthenticationRequest {
            val token = reader.readUtf8(reader.remaining)
            if (token.isEmpty()) {
                throw CorruptedFrameException("AuthenticationRequest token is empty")
            }
            return AuthenticationRequest(token = token, header = header, verify = verify)
        }
    }
}

data class AuthenticationResponse(
    val authenticated: Boolean,
    val userInfo: UserInfo? = null,
    override val header: ImtpHeader = ImtpHeader(
        sender = 0L,
        receiver = 0L,
        cmd = Command.AUTHORIZATION_RES,
    ),
    override val verify: Short = 0,
) : ImtpPacket {
    override fun encodeBody(writer: ByteWriter) {
        if (userInfo != null) {
            val json = ProtocolJson.instance.encodeToString(UserInfo.serializer(), userInfo)
            writer.writeBytes(json.encodeToByteArray())
        }
        writer.writeByte(if (authenticated) 1 else 0)
    }

    companion object {
        private const val TAIL_LENGTH = 1

        fun decode(reader: ByteReader, header: ImtpHeader, verify: Short = 0): AuthenticationResponse {
            if (reader.remaining < TAIL_LENGTH) {
                throw CorruptedFrameException("AuthenticationResponse body too short: ${reader.remaining}")
            }
            val textLen = reader.remaining - TAIL_LENGTH
            val userInfo = if (textLen > 0) {
                val json = reader.readUtf8(textLen)
                try {
                    ProtocolJson.instance.decodeFromString(UserInfo.serializer(), json)
                } catch (e: Exception) {
                    throw CorruptedFrameException("Invalid UserInfo JSON in AuthenticationResponse", e)
                }
            } else {
                null
            }
            val authenticated = reader.readByte().toInt() == 1
            return AuthenticationResponse(
                authenticated = authenticated,
                userInfo = userInfo,
                header = header,
                verify = verify,
            )
        }
    }
}

data class ChatMessagePacket(
    val messageType: MessageType,
    val ackId: Long = 0L,
    val msgId: Long = 0L,
    val seq: Long = 0L,
    val timestamp: Long = 0L,
    val contentMetadata: MessageMetadata? = null,
    val content: String? = null,
    override val header: ImtpHeader,
    override val verify: Short = 0,
) : ImtpPacket {

    constructor(
        messageType: MessageType,
        content: String?,
        contentMetadata: MessageMetadata? = null,
        sender: Long,
        receiver: Long,
        ackId: Long,
        groupFlag: Boolean = false,
        msgId: Long = 0L,
        seq: Long = 0L,
        timestamp: Long = 0L,
    ) : this(
        messageType = messageType,
        ackId = ackId,
        msgId = msgId,
        seq = seq,
        timestamp = timestamp,
        contentMetadata = contentMetadata,
        content = content,
        header = ImtpHeader(
            sender = sender,
            receiver = receiver,
            cmd = Command.CHAT_MESSAGE,
            groupFlag = groupFlag,
        ),
    )

    init {
        if (content != null) {
            val byteSize = content.encodeToByteArray().size
            require(byteSize <= MAX_CONTENT_BYTES) {
                "Message content exceeds max length limit: $MAX_CONTENT_BYTES (actual=$byteSize)"
            }
        }
    }

    fun conversationId(): String = ConversationIdUtil.of(sender, receiver, isGroup)

    override fun encodeBody(writer: ByteWriter) {
        writer.writeByte(messageType.byteValue)
        writer.writeLong(ackId)
        writer.writeLong(msgId)
        writer.writeLong(seq)
        writer.writeLong(timestamp)

        if (contentMetadata == null) {
            writer.writeInt(0)
        } else {
            val metaBytes = ProtocolJson.instance
                .encodeToString(MessageMetadata.serializer(), contentMetadata)
                .encodeToByteArray()
            writer.writeInt(metaBytes.size)
            writer.writeBytes(metaBytes)
        }

        if (content.isNullOrEmpty()) {
            writer.writeInt(0)
        } else {
            val contentBytes = content.encodeToByteArray()
            writer.writeInt(contentBytes.size)
            writer.writeBytes(contentBytes)
        }
    }

    companion object {
        const val MAX_CONTENT_BYTES: Int = 64 * 1024
        private const val MIN_BODY_LENGTH: Int = 1 + 8 + 8 + 8 + 8 + 4 + 4

        fun decode(reader: ByteReader, header: ImtpHeader, verify: Short = 0): ChatMessagePacket {
            if (reader.remaining < MIN_BODY_LENGTH) {
                throw CorruptedFrameException("ChatMessagePacket body too short: ${reader.remaining}")
            }
            val typeCode = reader.readByte().toInt()
            val messageType = MessageType.findByValue(typeCode)
                ?: throw CorruptedFrameException("Unknown MessageType code: $typeCode")
            val ackId = reader.readLong()
            val msgId = reader.readLong()
            val seq = reader.readLong()
            val timestamp = reader.readLong()

            val metaLen = reader.readInt()
            if (metaLen < 0 || metaLen > reader.remaining) {
                throw CorruptedFrameException("Invalid metadata length: $metaLen")
            }
            val metadata = if (metaLen > 0) {
                val metaJson = reader.readUtf8(metaLen)
                try {
                    ProtocolJson.instance.decodeFromString(MessageMetadata.serializer(), metaJson)
                } catch (e: Exception) {
                    throw CorruptedFrameException("Invalid MessageMetadata JSON", e)
                }
            } else {
                null
            }

            if (reader.remaining < 4) {
                throw CorruptedFrameException("Missing content length field")
            }
            val contentLen = reader.readInt()
            if (contentLen < 0 || contentLen > reader.remaining) {
                throw CorruptedFrameException("Invalid content length: $contentLen")
            }
            val content = if (contentLen > 0) reader.readUtf8(contentLen) else null

            return ChatMessagePacket(
                messageType = messageType,
                ackId = ackId,
                msgId = msgId,
                seq = seq,
                timestamp = timestamp,
                contentMetadata = metadata,
                content = content,
                header = header,
                verify = verify,
            )
        }
    }
}

data class MessageStateResponse(
    val state: MessageState,
    val ackId: Long,
    val msgId: Long = 0L,
    val seq: Long = 0L,
    val text: String? = null,
    override val header: ImtpHeader,
    override val verify: Short = 0,
) : ImtpPacket {

    constructor(
        state: MessageState,
        receiver: Long,
        ackId: Long,
        msgId: Long = 0L,
        seq: Long = 0L,
        text: String? = null,
    ) : this(
        state = state,
        ackId = ackId,
        msgId = msgId,
        seq = seq,
        text = text,
        header = ImtpHeader(
            sender = 0L,
            receiver = receiver,
            cmd = Command.MSG_RES,
        ),
    )

    override fun encodeBody(writer: ByteWriter) {
        if (!text.isNullOrEmpty()) {
            writer.writeBytes(text.encodeToByteArray())
        }
        writer.writeByte(state.code)
        writer.writeLong(ackId)
        writer.writeLong(msgId)
        writer.writeLong(seq)
    }

    companion object {
        private const val TAIL_LENGTH = 25

        fun decode(reader: ByteReader, header: ImtpHeader, verify: Short = 0): MessageStateResponse {
            if (reader.remaining < TAIL_LENGTH) {
                throw CorruptedFrameException("MessageStateResponse body too short: ${reader.remaining}")
            }
            val textLen = reader.remaining - TAIL_LENGTH
            val text = if (textLen > 0) reader.readUtf8(textLen) else null
            val stateCode = reader.readByte()
            val state = MessageState.find(stateCode)
                ?: throw CorruptedFrameException("Unknown MessageState code: $stateCode")
            val ackId = reader.readLong()
            val msgId = reader.readLong()
            val seq = reader.readLong()
            return MessageStateResponse(
                state = state,
                ackId = ackId,
                msgId = msgId,
                seq = seq,
                text = text,
                header = header,
                verify = verify,
            )
        }
    }
}

data class SignalingPacket(
    val signalingType: SignalingType,
    val content: String? = null,
    override val header: ImtpHeader,
    override val verify: Short = 0,
) : ImtpPacket {

    constructor(
        signalingType: SignalingType,
        content: String?,
        sender: Long,
        receiver: Long,
        groupFlag: Boolean = false,
    ) : this(
        signalingType = signalingType,
        content = content,
        header = ImtpHeader(
            sender = sender,
            receiver = receiver,
            cmd = Command.SIGNALING,
            groupFlag = groupFlag,
        ),
    )

    override fun encodeBody(writer: ByteWriter) {
        writer.writeByte(signalingType.byteValue)
        if (content.isNullOrEmpty()) {
            writer.writeInt(0)
            return
        }
        val bytes = content.encodeToByteArray()
        writer.writeInt(bytes.size)
        writer.writeBytes(bytes)
    }

    companion object {
        fun decode(reader: ByteReader, header: ImtpHeader, verify: Short = 0): SignalingPacket {
            if (reader.remaining < 5) {
                throw CorruptedFrameException("SignalingPacket body too short: ${reader.remaining}")
            }
            val typeCode = reader.readByte().toInt()
            val signalingType = SignalingType.findByValue(typeCode)
                ?: throw CorruptedFrameException("Unknown SignalingType code: $typeCode")
            val contentLen = reader.readInt()
            if (contentLen < 0 || contentLen > reader.remaining) {
                throw CorruptedFrameException("Invalid signaling content length: $contentLen")
            }
            val content = if (contentLen > 0) reader.readUtf8(contentLen) else null
            return SignalingPacket(
                signalingType = signalingType,
                content = content,
                header = header,
                verify = verify,
            )
        }
    }
}

data class SystemNotifyPacket(
    val notifyType: SystemNotifyType,
    val content: String? = null,
    override val header: ImtpHeader,
    override val verify: Short = 0,
) : ImtpPacket {

    constructor(
        notifyType: SystemNotifyType,
        content: String?,
        sender: Long,
        receiver: Long,
    ) : this(
        notifyType = notifyType,
        content = content,
        header = ImtpHeader(
            sender = sender,
            receiver = receiver,
            cmd = Command.SYSTEM_NOTIFY,
            groupFlag = false,
        ),
    )

    override fun encodeBody(writer: ByteWriter) {
        writer.writeByte(notifyType.byteValue)
        if (content.isNullOrEmpty()) {
            writer.writeInt(0)
            return
        }
        val bytes = content.encodeToByteArray()
        writer.writeInt(bytes.size)
        writer.writeBytes(bytes)
    }

    companion object {
        fun decode(reader: ByteReader, header: ImtpHeader, verify: Short = 0): SystemNotifyPacket {
            if (reader.remaining < 5) {
                throw CorruptedFrameException("SystemNotifyPacket body too short: ${reader.remaining}")
            }
            val typeCode = reader.readByte().toInt()
            val notifyType = SystemNotifyType.findByValue(typeCode)
                ?: throw CorruptedFrameException("Unknown SystemNotifyType code: $typeCode")
            val contentLen = reader.readInt()
            if (contentLen < 0 || contentLen > reader.remaining) {
                throw CorruptedFrameException("Invalid system notify content length: $contentLen")
            }
            val content = if (contentLen > 0) reader.readUtf8(contentLen) else null
            return SystemNotifyPacket(
                notifyType = notifyType,
                content = content,
                header = header,
                verify = verify,
            )
        }
    }
}

data class HeartbeatPingPacket(
    val text: String? = null,
    override val header: ImtpHeader = ImtpHeader(
        sender = 0L,
        receiver = 0L,
        cmd = Command.HEARTBEAT_PING,
    ),
    override val verify: Short = 0,
) : ImtpPacket {
    override fun encodeBody(writer: ByteWriter) {
        if (!text.isNullOrEmpty()) {
            writer.writeBytes(text.encodeToByteArray())
        }
    }

    companion object {
        fun decode(reader: ByteReader, header: ImtpHeader, verify: Short = 0): HeartbeatPingPacket {
            val text = if (reader.remaining > 0) reader.readUtf8(reader.remaining) else null
            return HeartbeatPingPacket(text = text, header = header, verify = verify)
        }
    }
}

data class HeartbeatPongPacket(
    val text: String? = null,
    override val header: ImtpHeader = ImtpHeader(
        sender = 0L,
        receiver = 0L,
        cmd = Command.HEARTBEAT_PONG,
    ),
    override val verify: Short = 0,
) : ImtpPacket {
    override fun encodeBody(writer: ByteWriter) {
        if (!text.isNullOrEmpty()) {
            writer.writeBytes(text.encodeToByteArray())
        }
    }

    companion object {
        fun decode(reader: ByteReader, header: ImtpHeader, verify: Short = 0): HeartbeatPongPacket {
            val text = if (reader.remaining > 0) reader.readUtf8(reader.remaining) else null
            return HeartbeatPongPacket(text = text, header = header, verify = verify)
        }
    }
}
