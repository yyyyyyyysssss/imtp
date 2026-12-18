package org.imtp.engine

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageType

/**
 * Unified cross-platform client facade.
 * One ImtpClient instance per logged-in account.
 */
interface ImtpClient {
    val connectionState: StateFlow<ConnectionState>
    val currentUser: StateFlow<UserInfo?>
    val events: SharedFlow<TransientEvent>

    // 1. Lifecycle & network hooks
    suspend fun login(username: String, password: String): UserInfo
    suspend fun start(accountId: Long, tokens: TokenPair)
    suspend fun stop()
    suspend fun logout()
    fun reconnectNow()
    fun onNetworkAvailable()

    // 2. Sessions domain
    val sessions: SessionService

    // 3. Messages domain
    val messages: MessageService

    // 4. Contacts domain
    val contacts: ContactService

    // 5. Media cache & file transfers
    val media: MediaCacheService
    val transfers: TransferService

    // 6. Call state machine & signaling coordination
    val call: CallService

    // 7. Settings & storage directory governance
    val settings: SettingsService
}

interface SessionService {
    fun observeSessions(): Flow<List<SessionSnapshot>>
    fun totalUnreadCount(): Flow<Int>
    suspend fun syncSessions(): List<SessionSnapshot>
    suspend fun createSession(receiverUserId: Long, deliveryMethod: DeliveryMethod): Long
    suspend fun deleteSession(sessionId: Long): Boolean
    suspend fun markRead(conversationId: String, readSeq: Long)
    suspend fun saveDraft(sessionId: Long, draftText: String)
    suspend fun loadDraft(sessionId: Long): String?
}

interface MessageService {
    fun observeTimeline(conversationId: String, limit: Int = 50): Flow<List<MessageSnapshot>>
    suspend fun loadOlder(conversationId: String, beforeSeq: Long, limit: Int = 30): MessagePage
    suspend fun loadAround(conversationId: String, targetSeq: Long, before: Int = 15, after: Int = 15): AroundPage
    suspend fun rescanRecentWindow(conversationId: String, windowSize: Int = 30)
    suspend fun searchLocal(conversationId: String? = null, keyword: String, limit: Int = 50): List<MessageSnapshot>
    suspend fun sendText(
        conversationId: String,
        content: String,
        metadata: MessageMetadata? = null,
    ): Long
    suspend fun sendMedia(
        conversationId: String,
        type: MessageType,
        file: FileSource,
        thumbnail: FileSource? = null,
        metadata: MessageMetadata? = null,
    ): Long
    suspend fun sendFile(
        conversationId: String,
        file: FileSource,
        metadata: MessageMetadata? = null,
    ): Long
    suspend fun sendCallRecord(
        conversationId: String,
        isVideo: Boolean,
        content: String,
        metadata: MessageMetadata,
    ): Long
    suspend fun resend(localId: Long)
    suspend fun cancel(localId: Long)
    suspend fun deleteMessage(localId: Long): Boolean
}

interface ContactService {
    fun observeFriends(): Flow<List<ContactProfile>>
    fun observeGroups(): Flow<List<GroupProfile>>
    suspend fun syncContacts()
    suspend fun searchContacts(keywordOrPinyin: String): List<ContactProfile>
}

interface MediaCacheService {
    suspend fun resolveImage(url: String, bucket: ImageBucket = ImageBucket.THUMBNAIL_320): ResolvedImage
    suspend fun openProgressiveMedia(url: String): ProgressiveMediaHandle
    suspend fun getCachedFile(url: String): String?
    suspend fun calculateDiskCacheBytes(): Long
    suspend fun clearDiskCache()
    suspend fun pruneDiskCache(): Long
}

interface TransferService {
    fun observeTransfer(taskId: String): Flow<TransferSnapshot?>
    suspend fun pauseUpload(taskId: String)
    suspend fun resumeUpload(taskId: String)
}

interface CallService {
    val callState: StateFlow<CallState>
    val signalingEvents: SharedFlow<ActiveCallSignal>

    suspend fun startOutgoing(conversationId: String, peerId: Long, isVideo: Boolean): Boolean
    suspend fun accept()
    suspend fun reject()
    suspend fun hangUp(sendClose: Boolean = true)
    suspend fun sendOffer(sdp: String)
    suspend fun sendAnswer(sdp: String)
    suspend fun sendCandidate(candidateJson: String)
}

interface SettingsService {
    fun observeSettings(): StateFlow<ImtpSettings>
    suspend fun updateSettings(transform: (ImtpSettings) -> ImtpSettings): ImtpSettings
    suspend fun migrateDataDir(newDir: String)
    suspend fun migrateCacheDir(newDir: String)
}
