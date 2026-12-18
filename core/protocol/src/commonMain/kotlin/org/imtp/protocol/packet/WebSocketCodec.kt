package org.imtp.protocol.packet

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.dto.WebSocketMessage
import org.imtp.protocol.enums.Command
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageState
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.enums.SignalingType
import org.imtp.protocol.enums.SystemNotifyType
import org.imtp.protocol.frame.CorruptedFrameException
import org.imtp.protocol.frame.ImtpHeader
import org.imtp.protocol.util.ProtocolJson

/**
 * WebSocket JSON mapping:
 * - Uplink: ImtpPacket -> WebSocketMessage JSON (matching server WebSocketAdapterHandler)
 * - Downlink: server Packet JSON -> ImtpPacket (handles asymmetric header-nested server JSON)
 */
object WebSocketCodec {
    private val json = ProtocolJson.instance

    fun encodeUplink(packet: ImtpPacket): String {
        val wsMessage = when (packet) {
            is ChatMessagePacket -> WebSocketMessage(
                cmd = Command.CHAT_MESSAGE,
                ackId = packet.ackId,
                msgType = packet.messageType,
                sender = packet.sender,
                receiver = packet.receiver,
                deliveryMethod = if (packet.isGroup) DeliveryMethod.GROUP else DeliveryMethod.SINGLE,
                content = packet.content,
                contentMetadata = packet.contentMetadata,
            )
            is SignalingPacket -> WebSocketMessage(
                cmd = Command.SIGNALING,
                signalType = packet.signalingType,
                sender = packet.sender,
                receiver = packet.receiver,
                deliveryMethod = if (packet.isGroup) DeliveryMethod.GROUP else DeliveryMethod.SINGLE,
                content = packet.content,
            )
            is HeartbeatPingPacket -> WebSocketMessage(cmd = Command.HEARTBEAT_PING)
            is HeartbeatPongPacket -> WebSocketMessage(cmd = Command.HEARTBEAT_PONG)
            else -> throw UnsupportedOperationException("Packet ${packet.command} is not supported on WebSocket uplink")
        }
        return json.encodeToString(WebSocketMessage.serializer(), wsMessage)
    }

    fun decodeDownlink(text: String): ImtpPacket {
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            throw CorruptedFrameException("Invalid WebSocket JSON frame", e)
        }
        val headerObj = root["header"]?.jsonObject
        val cmdElement = headerObj?.get("cmd") ?: root["cmd"]
            ?: throw CorruptedFrameException("Missing cmd in WebSocket frame")
        val cmd = parseCommand(cmdElement)
        val sender = headerObj?.get("sender")?.jsonPrimitive?.longOrNull
            ?: root["sender"]?.jsonPrimitive?.longOrNull ?: 0L
        val receiver = headerObj?.get("receiver")?.jsonPrimitive?.longOrNull
            ?: root["receiver"]?.jsonPrimitive?.longOrNull ?: 0L
        val reserved = headerObj?.get("reserved")?.jsonPrimitive?.intOrNull ?: 0
        val groupFlag = (reserved and 0x01) == 1 ||
            root["deliveryMethod"]?.jsonPrimitive?.contentOrNull.equals("GROUP", ignoreCase = true)

        val header = ImtpHeader(
            sender = sender,
            receiver = receiver,
            cmd = cmd,
            groupFlag = groupFlag,
        )

        return when (cmd) {
            Command.CHAT_MESSAGE -> {
                val typeEl = root["messageType"] ?: root["msgType"]
                    ?: throw CorruptedFrameException("Missing messageType in WS CHAT_MESSAGE")
                val msgType = parseMessageType(typeEl)
                val metadata = root["contentMetadata"]?.let {
                    if (it is JsonObject) json.decodeFromJsonElement(MessageMetadata.serializer(), it) else null
                }
                ChatMessagePacket(
                    messageType = msgType,
                    ackId = root["ackId"]?.jsonPrimitive?.longOrNull ?: 0L,
                    msgId = root["msgId"]?.jsonPrimitive?.longOrNull ?: 0L,
                    seq = root["seq"]?.jsonPrimitive?.longOrNull ?: 0L,
                    timestamp = root["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L,
                    contentMetadata = metadata,
                    content = root["content"]?.jsonPrimitive?.contentOrNull,
                    header = header,
                )
            }
            Command.MSG_RES -> {
                val stateStr = root["state"]?.jsonPrimitive?.contentOrNull
                val state = stateStr?.let { s ->
                    MessageState.entries.firstOrNull { it.name.equals(s, ignoreCase = true) }
                        ?: s.toIntOrNull()?.let { MessageState.find(it.toByte()) }
                } ?: throw CorruptedFrameException("Missing or invalid state in WS MSG_RES")
                MessageStateResponse(
                    state = state,
                    ackId = root["ackId"]?.jsonPrimitive?.longOrNull ?: 0L,
                    msgId = root["msgId"]?.jsonPrimitive?.longOrNull ?: 0L,
                    seq = root["seq"]?.jsonPrimitive?.longOrNull ?: 0L,
                    text = root["text"]?.jsonPrimitive?.contentOrNull,
                    header = header,
                )
            }
            Command.SIGNALING -> {
                val typeEl = root["signalingType"] ?: root["signalType"]
                    ?: throw CorruptedFrameException("Missing signalingType in WS SIGNALING")
                val sigType = parseSignalingType(typeEl)
                SignalingPacket(
                    signalingType = sigType,
                    content = root["content"]?.jsonPrimitive?.contentOrNull,
                    header = header,
                )
            }
            Command.SYSTEM_NOTIFY -> {
                val typeEl = root["notifyType"]
                    ?: throw CorruptedFrameException("Missing notifyType in WS SYSTEM_NOTIFY")
                val notifyType = parseSystemNotifyType(typeEl)
                SystemNotifyPacket(
                    notifyType = notifyType,
                    content = root["content"]?.jsonPrimitive?.contentOrNull,
                    header = header,
                )
            }
            Command.AUTHORIZATION_RES -> {
                val authenticated = root["authenticated"]?.jsonPrimitive?.booleanOrNull ?: false
                val userInfo = root["userInfo"]?.let {
                    if (it is JsonObject) json.decodeFromJsonElement(UserInfo.serializer(), it) else null
                }
                AuthenticationResponse(
                    authenticated = authenticated,
                    userInfo = userInfo,
                    header = header,
                )
            }
            Command.HEARTBEAT_PING -> HeartbeatPingPacket(header = header)
            Command.HEARTBEAT_PONG -> HeartbeatPongPacket(header = header)
            Command.AUTHORIZATION_REQ -> {
                val token = root["token"]?.jsonPrimitive?.contentOrNull
                    ?: throw CorruptedFrameException("Missing token in WS AUTHORIZATION_REQ")
                AuthenticationRequest(token = token, header = header)
            }
        }
    }

    private fun parseCommand(el: JsonElement): Command {
        val prim = el.jsonPrimitive
        prim.intOrNull?.let { code ->
            return Command.find(code) ?: throw CorruptedFrameException("Unknown WS cmd code: $code")
        }
        val str = prim.content
        return Command.entries.firstOrNull { it.name.equals(str, ignoreCase = true) }
            ?: str.toIntOrNull()?.let { Command.find(it) }
            ?: throw CorruptedFrameException("Unknown WS cmd: $str")
    }

    private fun parseMessageType(el: JsonElement): MessageType {
        val prim = el.jsonPrimitive
        prim.intOrNull?.let { v ->
            return MessageType.findByValue(v) ?: throw CorruptedFrameException("Unknown MessageType: $v")
        }
        val str = prim.content
        return MessageType.entries.firstOrNull { it.name.equals(str, ignoreCase = true) }
            ?: str.toIntOrNull()?.let { MessageType.findByValue(it) }
            ?: throw CorruptedFrameException("Unknown MessageType: $str")
    }

    private fun parseSignalingType(el: JsonElement): SignalingType {
        val prim = el.jsonPrimitive
        prim.intOrNull?.let { v ->
            return SignalingType.findByValue(v) ?: throw CorruptedFrameException("Unknown SignalingType: $v")
        }
        val str = prim.content
        return SignalingType.entries.firstOrNull { it.name.equals(str, ignoreCase = true) }
            ?: str.toIntOrNull()?.let { SignalingType.findByValue(it) }
            ?: throw CorruptedFrameException("Unknown SignalingType: $str")
    }

    private fun parseSystemNotifyType(el: JsonElement): SystemNotifyType {
        val prim = el.jsonPrimitive
        prim.intOrNull?.let { v ->
            return SystemNotifyType.findByValue(v) ?: throw CorruptedFrameException("Unknown SystemNotifyType: $v")
        }
        val str = prim.content
        return SystemNotifyType.entries.firstOrNull { it.name.equals(str, ignoreCase = true) }
            ?: str.toIntOrNull()?.let { SystemNotifyType.findByValue(it) }
            ?: throw CorruptedFrameException("Unknown SystemNotifyType: $str")
    }
}
