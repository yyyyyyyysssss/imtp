package org.imtp.protocol.util

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import org.imtp.protocol.enums.DeliveryMethod

/**
 * 逻辑会话键工具：
 * - 单聊：S:<minUid>_<maxUid>
 * - 群聊：G:<groupId>
 */
object ConversationIdUtil {
    fun single(userA: Long, userB: Long): String {
        val min = minOf(userA, userB)
        val max = maxOf(userA, userB)
        return "S:${min}_${max}"
    }

    fun group(groupId: Long): String = "G:$groupId"

    fun of(sender: Long, receiver: Long, isGroup: Boolean): String =
        if (isGroup) group(receiver) else single(sender, receiver)

    fun of(sender: Long, receiver: Long, deliveryMethod: DeliveryMethod): String =
        if (deliveryMethod == DeliveryMethod.GROUP) group(receiver) else single(sender, receiver)

    fun isGroup(conversationId: String): Boolean = conversationId.startsWith("G:")
}

@OptIn(ExperimentalSerializationApi::class)
object ProtocolJson {
    val instance: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
        isLenient = true
        coerceInputValues = true
    }
}
