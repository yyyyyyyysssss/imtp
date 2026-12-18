package org.imtp.protocol.dto

import kotlinx.serialization.Serializable
import org.imtp.protocol.enums.CallStatus
import org.imtp.protocol.enums.ClientType
import org.imtp.protocol.enums.Command
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.Gender
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.enums.SignalingType

@Serializable
data class MessageMetadata(
    val width: Double? = null,
    val height: Double? = null,
    val mediaType: String? = null,
    val previewUrl: String? = null,
    val duration: Long? = null,
    val durationDesc: String? = null,
    val size: Long? = null,
    val sizeDesc: String? = null,
    val name: String? = null,
    val thumbnailUrl: String? = null,
    val callStatus: CallStatus? = null,
    val quoteMessage: MessageQuote? = null,
)

@Serializable
data class MessageQuote(
    val id: Long? = null,
    val seq: Long? = null,
    val type: MessageType? = null,
    val name: String? = null,
    val content: String? = null,
    val self: Boolean? = null,
    val contentMetadata: MessageMetadata? = null,
)

@Serializable
data class UserInfo(
    val id: Long? = null,
    val username: String? = null,
    val password: String? = null,
    val nickname: String? = null,
    val gender: String? = null,
    val avatar: String? = null,
)

@Serializable
data class TokenInfo(
    val userId: Long? = null,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val rememberMeToken: String? = null,
    val clientType: ClientType? = null,
    val expiration: Long? = null,
)

@Serializable
data class UserSessionInfo(
    val id: Long? = null,
    val userId: Long? = null,
    val name: String? = null,
    val receiverUserId: Long? = null,
    val conversationId: String? = null,
    val maxSeq: Long? = null,
    val readSeq: Long? = null,
    val avatar: String? = null,
    val lastMsgType: MessageType? = null,
    val deliveryMethod: DeliveryMethod? = null,
    val lastMsgContent: String? = null,
    val lastMsgTime: Long? = null,
    val lastSendMsgUserId: Long? = null,
    val lastUserAvatar: String? = null,
    val lastUserName: String? = null,
    val lastMessageMetadata: MessageMetadata? = null,
    val unreadMessageCount: Int? = null,
)

@Serializable
data class MessageInfo(
    val id: Long? = null,
    val clientMsgId: Long? = null,
    val senderUserId: Long? = null,
    val receiverUserId: Long? = null,
    val conversationId: String? = null,
    val seq: Long? = null,
    val type: Int? = null,
    val content: String? = null,
    val contentMetadata: MessageMetadata? = null,
    val sendTime: Long? = null,
    val deliveryMethod: DeliveryMethod? = null,
    val name: String? = null,
    val avatar: String? = null,
)

@Serializable
data class BatchSyncRequest(
    val items: List<Item> = emptyList(),
) {
    @Serializable
    data class Item(
        val sessionId: Long? = null,
        val conversationId: String? = null,
        val afterSeq: Long? = null,
        val limit: Int? = null,
    )
}

@Serializable
data class BatchSyncResponse(
    val results: Map<String, ConversationSyncResult> = emptyMap(),
) {
    @Serializable
    data class ConversationSyncResult(
        val messages: List<MessageInfo> = emptyList(),
        val hasMore: Boolean = false,
        val maxSeq: Long? = null,
    )
}

@Serializable
data class MessageAroundResponse(
    val messages: List<MessageInfo> = emptyList(),
    val hasOlder: Boolean = false,
    val hasNewer: Boolean = false,
    val targetExists: Boolean = false,
    val targetSeq: Long? = null,
)

@Serializable
data class SessionReadInfo(
    val sessionId: Long? = null,
    val conversationId: String? = null,
    val readSeq: Long? = null,
)

@Serializable
data class SessionDeleteInfo(
    val sessionId: Long? = null,
    val conversationId: String? = null,
    val deletedBoundarySeq: Long? = null,
)

@Serializable
data class UserFriendInfo(
    val id: Long? = null,
    val account: String? = null,
    val nickname: String? = null,
    val note: String? = null,
    val notePinyin: String? = null,
    val tagline: String? = null,
    val gender: Gender? = null,
    val avatar: String? = null,
    val region: String? = null,
)

@Serializable
data class GroupUserInfo(
    val id: Long? = null,
    val groupId: Long? = null,
    val nickname: String? = null,
    val note: String? = null,
    val avatar: String? = null,
)

@Serializable
data class UserGroupInfo(
    val id: Long? = null,
    val groupName: String? = null,
    val note: String? = null,
    val avatar: String? = null,
    val groupUserInfos: List<GroupUserInfo> = emptyList(),
)

@Serializable
data class WebSocketMessage(
    val cmd: Command? = null,
    val ackId: Long? = null,
    val msgType: MessageType? = null,
    val signalType: SignalingType? = null,
    val sender: Long? = null,
    val receiver: Long? = null,
    val deliveryMethod: DeliveryMethod? = null,
    val content: String? = null,
    val contentMetadata: MessageMetadata? = null,
)

@Serializable
data class ApiResult<T>(
    val code: Int = -1,
    val data: T? = null,
    val message: String? = null,
    val requestId: String? = null,
) {
    val isSucceed: Boolean get() = code == 0
}

@Serializable
data class MessagePageDto(
    val list: List<MessageInfo> = emptyList(),
    val total: Long = 0,
    val hasNextPage: Boolean = false,
)

@Serializable
data class ServiceEndpointDto(
    val host: String,
    val port: Int,
)

@Serializable
data class FileInfoDto(
    val filename: String,
    val fileType: String,
    val totalSize: Long,
    val totalChunk: Int,
    val chunkSize: Int,
)

@Serializable
data class FileMd5CheckVo(
    val accessUrl: String? = null,
    val found: Boolean = false,
)

@Serializable
data class FileUploadChunkVo(
    val uploadId: String? = null,
    val chunkIndex: Int? = null,
    val uploadSize: Long? = null,
    val etag: String? = null,
)

@Serializable
data class FileUploadProgressVo(
    val uploadId: String? = null,
    val totalChunk: Int? = null,
    val uploadedChunkCount: Int? = null,
)
