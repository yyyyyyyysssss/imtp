package org.imtp.engine

import kotlinx.serialization.Serializable
import org.imtp.protocol.dto.GroupUserInfo
import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.dto.ServiceEndpointDto
import org.imtp.protocol.enums.ClientType
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.enums.SignalingType

@Serializable
data class TokenPair(
    val accessToken: String,
    val refreshToken: String,
    val expiration: Long? = null,
)

enum class TransportMode {
    TCP_ONLY,
    WS_ONLY,
    TCP_WITH_WS_FALLBACK,
}

enum class LoadBalancerMode {
    RANDOM,
    ROUND_ROBIN,
}

enum class DiscoveryMode {
    HOST,
    CLUSTER,
}

data class ImtpConfig(
    val apiBaseUrl: String,
    val discoveryMode: DiscoveryMode = DiscoveryMode.HOST,
    val hostEndpoint: ServiceEndpointDto = ServiceEndpointDto("127.0.0.1", 10001),
    val wsUrl: String? = null,
    val transportMode: TransportMode = TransportMode.TCP_ONLY,
    val loadBalancerMode: LoadBalancerMode = LoadBalancerMode.ROUND_ROBIN,
    val useTls: Boolean = false,
    val clientType: ClientType = ClientType.APP,
    val dataDir: String = "./imtp-data",
    val cacheDir: String = "./imtp-cache",
    val maxCacheSizeMb: Long = 512L,
    val heartbeatWriteIdleMs: Long = 45_000L,
    val heartbeatReadTimeoutMs: Long = 90_000L,
    val authTimeoutMs: Long = 10_000L,
    val connectTimeoutMs: Long = 10_000L,
    val ackRetryTimeoutsMs: List<Long> = listOf(4_000L, 6_000L, 8_000L),
    val readDebounceMs: Long = 300L,
    val gapSyncDebounceMs: Long = 200L,
    val syncPageSize: Int = 100,
    val maxDeltaSyncPagesBeforeCutoff: Int = 2,
    val callRingTimeoutMs: Long = 45_000L,
    val logger: ImtpLogger = NoopImtpLogger,
)

sealed interface ConnectionState {
    data object Stopped : ConnectionState
    data class Connecting(val endpoint: String, val attempt: Int) : ConnectionState
    data class Authenticating(val endpoint: String) : ConnectionState
    data class Online(val endpoint: String, val connectedAtMs: Long) : ConnectionState
    data class Backoff(val attempt: Int, val nextRetryDelayMs: Long, val reason: String) : ConnectionState
    data class LoginRequired(val reason: String) : ConnectionState
}

sealed interface TransientEvent {
    data class AuthExpired(val reason: String) : TransientEvent
    data class ErrorNotice(val code: String, val message: String) : TransientEvent
    data class SessionDeleted(val sessionId: Long, val conversationId: String) : TransientEvent
    data class ProtocolError(val reason: String, val consecutiveCount: Int) : TransientEvent
    data class Diagnostic(val event: DiagnosticEvent) : TransientEvent
}

data class DiagnosticEvent(
    val category: String,
    val name: String,
    val attributes: Map<String, String> = emptyMap(),
    val timestampMs: Long = 0L,
)

interface ImtpLogger {
    fun debug(tag: String, message: String) {}
    fun info(tag: String, message: String) {}
    fun warn(tag: String, message: String, throwable: Throwable? = null) {}
    fun error(tag: String, message: String, throwable: Throwable? = null) {}
}

object NoopImtpLogger : ImtpLogger

enum class LocalMessageStatus {
    UPLOADING,
    QUEUED,
    IN_FLIGHT,
    DELIVERED,
    READ,
    FAILED,
    CANCELLED,
}

data class SessionSnapshot(
    val id: Long,
    val userId: Long,
    val receiverUserId: Long,
    val conversationId: String,
    val deliveryMethod: DeliveryMethod,
    val name: String,
    val avatar: String?,
    val lastMsgType: MessageType?,
    val lastMsgContent: String?,
    val lastMsgUserName: String?,
    val lastMsgTime: Long,
    val unreadCount: Int,
    val syncedSeq: Long,
    val maxKnownSeq: Long,
    val readSeq: Long,
    val historyExhausted: Boolean,
    val isPinned: Boolean,
    val isMuted: Boolean,
    val deletedBoundarySeq: Long,
    val updatedAt: Long,
)

data class MessageSnapshot(
    val localId: Long,
    val msgId: Long?,
    val ackId: Long?,
    val sessionId: Long,
    val conversationId: String,
    val seq: Long,
    val senderId: Long,
    val receiverId: Long,
    val senderName: String?,
    val senderAvatar: String?,
    val isSelf: Boolean,
    val type: MessageType,
    val deliveryMethod: DeliveryMethod,
    val content: String?,
    val metadata: MessageMetadata?,
    val timestamp: Long,
    val status: LocalMessageStatus,
    val attempt: Int,
    val createdAt: Long,
)

data class MessagePage(
    val messages: List<MessageSnapshot>,
    val hasMore: Boolean,
)

data class AroundPage(
    val messages: List<MessageSnapshot>,
    val hasOlder: Boolean,
    val hasNewer: Boolean,
    val targetExists: Boolean,
    val targetSeq: Long,
)

data class ContactProfile(
    val userId: Long,
    val username: String?,
    val nickname: String?,
    val nicknamePinyin: String?,
    val remark: String?,
    val avatar: String?,
    val relationType: String,
    val initialLetter: String,
)

data class GroupProfile(
    val groupId: Long,
    val name: String,
    val note: String?,
    val avatar: String?,
    val memberCount: Int,
    val members: List<GroupUserInfo>,
)

enum class TransferRole {
    MAIN,
    THUMB,
}

enum class TransferStatus {
    PENDING,
    UPLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class TransferSnapshot(
    val taskId: String,
    val localId: Long,
    val role: TransferRole,
    val size: Long,
    val uploadedBytes: Long,
    val progress: Float,
    val status: TransferStatus,
    val remoteUrl: String?,
    val errorMessage: String? = null,
)

enum class CallPhase {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    CONNECTING,
    IN_CALL,
    ENDED,
}

data class CallState(
    val phase: CallPhase = CallPhase.IDLE,
    val conversationId: String? = null,
    val peerId: Long? = null,
    val isVideo: Boolean = false,
    val isOutgoing: Boolean = false,
    val startedAtMs: Long? = null,
    val connectedAtMs: Long? = null,
    val endReason: String? = null,
)

data class ActiveCallSignal(
    val conversationId: String,
    val peerId: Long,
    val signalingType: SignalingType,
    val content: String?,
)

@Serializable
data class ImtpSettings(
    val maxCacheSizeMb: Long = 512L,
    val soundEnabled: Boolean = true,
    val sendShortcut: String = "ENTER",
    val dataDir: String = "./imtp-data",
    val cacheDir: String = "./imtp-cache",
)

enum class ImageBucket(val maxDimensionPx: Int) {
    AVATAR_128(128),
    THUMBNAIL_320(320),
    ORIGINAL(0),
}

data class ResolvedImage(
    val cacheKey: String,
    val localPath: String,
    val mime: String?,
    val sizeBytes: Long,
    val fromMemory: Boolean,
)

interface ProgressiveMediaHandle {
    val cacheKey: String
    val remoteUrl: String
    val totalLength: Long
    val downloadedBytes: Long
    val progress: Float
    val isComplete: Boolean
    val localFilePath: String?

    suspend fun read(offset: Long, length: Int): ByteArray
    fun close()
}

interface FileSource {
    val name: String
    val mime: String
    val size: Long
    val sourceRef: String
    suspend fun readRange(offset: Long, length: Int): ByteArray
}
