package org.imtp.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.imtp.engine.auth.AuthSessionManager
import org.imtp.engine.call.CallStateMachine
import org.imtp.engine.connection.ConnectionManager
import org.imtp.engine.connection.DefaultEndpointProvider
import org.imtp.engine.connection.DefaultTransportFactory
import org.imtp.engine.connection.EndpointProvider
import org.imtp.engine.connection.ImtpTransportFactory
import org.imtp.engine.contacts.ContactEngine
import org.imtp.engine.http.ImtpApiClient
import org.imtp.engine.media.DiskCacheLruPruner
import org.imtp.engine.media.ImageCacheManager
import org.imtp.engine.media.ProgressiveMediaCache
import org.imtp.engine.message.MessageEngine
import org.imtp.engine.settings.SettingsEngine
import org.imtp.engine.storage.ChatRepository
import org.imtp.engine.sync.SyncEngine
import org.imtp.engine.transfer.ChunkedUploadManager
import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.packet.ChatMessagePacket
import org.imtp.protocol.packet.ImtpPacket
import org.imtp.protocol.packet.MessageStateResponse
import org.imtp.protocol.packet.SignalingPacket
import org.imtp.protocol.packet.SystemNotifyPacket
import org.imtp.protocol.util.ConversationIdUtil

/**
 * Default KMP implementation of [ImtpClient].
 * One instance per logged-in account; coordinates all domain engines over a single SQLite store.
 */
class DefaultImtpClient(
    private val config: ImtpConfig,
    private val sqlDriverFactory: SqlDriverFactory = createPlatformSqlDriverFactory(),
    private val httpClientEngineOverride: HttpClientEngine? = null,
    private val transportFactoryOverride: ImtpTransportFactory? = null,
    private val endpointProviderOverride: EndpointProvider? = null,
    private val inMemoryDb: Boolean = false,
) : ImtpClient {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val httpClient: HttpClient = createPlatformHttpClient(httpClientEngineOverride)
    private val authManager = AuthSessionManager(logger = config.logger)

    private val _currentUser = MutableStateFlow<UserInfo?>(null)
    override val currentUser: StateFlow<UserInfo?> = _currentUser.asStateFlow()

    private val _events = MutableSharedFlow<TransientEvent>(extraBufferCapacity = 128)
    override val events: SharedFlow<TransientEvent> = _events.asSharedFlow()

    private val apiClient = ImtpApiClient(
        baseUrl = config.apiBaseUrl,
        httpClient = httpClient,
        authManager = authManager,
        clientType = config.clientType,
        onAuthExpired = { reason -> _events.emit(TransientEvent.AuthExpired(reason)) },
        logger = config.logger,
    )

    private val endpointProvider: EndpointProvider = endpointProviderOverride ?: DefaultEndpointProvider(
        discoveryMode = config.discoveryMode,
        hostEndpoint = config.hostEndpoint,
        loadBalancerMode = config.loadBalancerMode,
        clusterDiscoverer = { apiClient.discoverEndpoints() },
    )

    private val transportFactory: ImtpTransportFactory = transportFactoryOverride ?: DefaultTransportFactory(
        transportMode = config.transportMode,
        useTls = config.useTls,
        wsUrl = config.wsUrl,
        httpClient = httpClient,
        logger = config.logger,
    )

    private var repository: ChatRepository = createRepository(accountId = 0L)
    private var settingsEngine: SettingsEngine = createSettingsEngine(repository, accountId = 0L)
    private var syncEngine: SyncEngine = createSyncEngine(repository)
    private var messageEngine: MessageEngine = createMessageEngine(repository, syncEngine)
    private var contactEngine: ContactEngine = ContactEngine(repository, apiClient) { authManager.accountId }
    private var imageCacheManager: ImageCacheManager = createImageCache(repository, settingsEngine)
    private var progressiveMediaCache: ProgressiveMediaCache = createProgressiveCache(repository, settingsEngine)
    private var diskCachePruner: DiskCacheLruPruner = createDiskPruner(repository, settingsEngine)
    private var uploadManager: ChunkedUploadManager = ChunkedUploadManager(repository, apiClient, logger = config.logger)
    private var callMachine: CallStateMachine = createCallMachine()

    private val connectionManager: ConnectionManager = ConnectionManager(
        scope = scope,
        config = config,
        authManager = authManager,
        endpointProvider = endpointProvider,
        transportFactory = transportFactory,
        tokenRefresher = { rt -> apiClient.refreshToken(rt) },
        onAuthenticated = { userInfo ->
            if (userInfo != null) {
                _currentUser.value = userInfo
            }
            messageEngine.onConnectionOnline()
            scope.launch {
                runCatching { syncEngine.syncSessionsAndDeltas() }
                runCatching { syncEngine.rescanRecentActiveSessions() }
            }
        },
        onPacket = { packet -> handleInboundPacket(packet) },
        onTransientEvent = { event -> _events.emit(event) },
        logger = config.logger,
    )

    override val connectionState: StateFlow<ConnectionState> = connectionManager.connectionState

    // ==================== Lifecycle ====================

    override suspend fun login(username: String, password: String): UserInfo {
        val tokenInfo = apiClient.login(username, password)
        val userId = tokenInfo.userId ?: throw IllegalStateException("Login response missing userId")
        val access = tokenInfo.accessToken ?: throw IllegalStateException("Login response missing accessToken")
        val refresh = tokenInfo.refreshToken ?: ""
        val tokens = TokenPair(accessToken = access, refreshToken = refresh, expiration = tokenInfo.expiration)
        start(userId, tokens)
        val user = runCatching { apiClient.fetchCurrentUser(userId) }.getOrNull()
            ?: UserInfo(id = userId, username = username)
        _currentUser.value = user
        return user
    }

    override suspend fun start(accountId: Long, tokens: TokenPair) {
        val needsNewRepo = authManager.accountId != accountId
        authManager.setSession(accountId, tokens)
        if (needsNewRepo) {
            rebindAccountEngines(accountId)
        }
        settingsEngine.loadFromStorage()
        repository.calibrateSessionsOnStartup()
        connectionManager.start()
    }

    override suspend fun stop() {
        connectionManager.stop()
    }

    override suspend fun logout() {
        runCatching { apiClient.logout() }
        connectionManager.stop()
        callMachine.shutdown()
        messageEngine.shutdown()
        syncEngine.shutdown()
        progressiveMediaCache.shutdown()
        imageCacheManager.clearMemoryCache()
        authManager.clear()
        _currentUser.value = null
        repository.close()
    }

    override fun reconnectNow() {
        connectionManager.reconnectNow("manual")
    }

    override fun onNetworkAvailable() {
        if (connectionManager.isOnline()) {
            scope.launch {
                runCatching { syncEngine.syncSessionsAndDeltas() }
                runCatching { syncEngine.rescanRecentActiveSessions() }
            }
        } else {
            connectionManager.onNetworkAvailable()
        }
    }

    suspend fun closeResources() {
        logout()
        httpClient.close()
        scope.cancel()
    }

    // ==================== Domain Services ====================

    override val sessions: SessionService = object : SessionService {
        override fun observeSessions(): Flow<List<SessionSnapshot>> = repository.observeSessions()
        override fun totalUnreadCount(): Flow<Int> = repository.observeTotalUnreadCount()
        override suspend fun syncSessions(): List<SessionSnapshot> = syncEngine.syncSessionsAndDeltas()
        override suspend fun createSession(receiverUserId: Long, deliveryMethod: DeliveryMethod): Long =
            apiClient.createUserSession(authManager.accountId, receiverUserId, deliveryMethod)
        override suspend fun deleteSession(sessionId: Long): Boolean {
            val session = repository.getSessionById(sessionId)
            val ok = apiClient.deleteUserSession(authManager.accountId, sessionId)
            if (ok && session != null) {
                repository.deleteSessionLocally(session.conversationId, session.maxKnownSeq)
            }
            return ok
        }
        override suspend fun markRead(conversationId: String, readSeq: Long) =
            syncEngine.markRead(conversationId, readSeq)
        override suspend fun saveDraft(sessionId: Long, draftText: String) =
            repository.saveDraft(sessionId, draftText)
        override suspend fun loadDraft(sessionId: Long): String? =
            repository.loadDraft(sessionId)
    }

    override val messages: MessageService = object : MessageService {
        override fun observeTimeline(conversationId: String, limit: Int): Flow<List<MessageSnapshot>> =
            repository.observeTimeline(conversationId, limit)

        override suspend fun loadOlder(conversationId: String, beforeSeq: Long, limit: Int): MessagePage =
            syncEngine.loadOlder(conversationId, beforeSeq, limit)

        override suspend fun loadAround(conversationId: String, targetSeq: Long, before: Int, after: Int): AroundPage =
            syncEngine.loadAround(conversationId, targetSeq, before, after)

        override suspend fun rescanRecentWindow(conversationId: String, windowSize: Int) =
            syncEngine.rescanRecentWindow(conversationId, windowSize)

        override suspend fun searchLocal(conversationId: String?, keyword: String, limit: Int): List<MessageSnapshot> =
            repository.searchMessages(conversationId, keyword, limit)

        override suspend fun sendText(
            conversationId: String,
            content: String,
            metadata: MessageMetadata?,
        ): Long {
            val target = resolveTarget(conversationId)
            return messageEngine.enqueueAndSend(
                conversationId = conversationId,
                sessionId = target.sessionId,
                receiverId = target.receiverId,
                deliveryMethod = target.deliveryMethod,
                type = MessageType.TEXT,
                content = content,
                metadata = metadata,
            )
        }

        override suspend fun sendMedia(
            conversationId: String,
            type: MessageType,
            file: FileSource,
            thumbnail: FileSource?,
            metadata: MessageMetadata?,
        ): Long {
            val target = resolveTarget(conversationId)
            val localId = messageEngine.enqueueAndSend(
                conversationId = conversationId,
                sessionId = target.sessionId,
                receiverId = target.receiverId,
                deliveryMethod = target.deliveryMethod,
                type = type,
                content = null,
                metadata = metadata,
                initialStatus = LocalMessageStatus.UPLOADING,
            )
            scope.launch {
                try {
                    val thumbUrl = thumbnail?.let { uploadManager.upload(localId, TransferRole.THUMB, it) }
                    val mainUrl = uploadManager.upload(localId, TransferRole.MAIN, file)
                    val mergedMeta = (metadata ?: MessageMetadata()).copy(
                        thumbnailUrl = thumbUrl ?: metadata?.thumbnailUrl,
                        name = metadata?.name ?: file.name,
                        size = metadata?.size ?: file.size,
                        mediaType = metadata?.mediaType ?: file.mime,
                    )
                    messageEngine.markUploadsCompleteAndSend(localId, mainUrl, mergedMeta)
                } catch (e: Throwable) {
                    repository.updateMessageStatus(localId, LocalMessageStatus.FAILED, attempt = 0)
                    _events.emit(TransientEvent.ErrorNotice("UPLOAD_FAILED", e.message ?: "Attachment upload failed"))
                }
            }
            return localId
        }

        override suspend fun sendFile(
            conversationId: String,
            file: FileSource,
            metadata: MessageMetadata?,
        ): Long = sendMedia(conversationId, MessageType.FILE, file, thumbnail = null, metadata = metadata)

        override suspend fun sendCallRecord(
            conversationId: String,
            isVideo: Boolean,
            content: String,
            metadata: MessageMetadata,
        ): Long {
            val target = resolveTarget(conversationId)
            return messageEngine.enqueueAndSend(
                conversationId = conversationId,
                sessionId = target.sessionId,
                receiverId = target.receiverId,
                deliveryMethod = target.deliveryMethod,
                type = if (isVideo) MessageType.VIDEO_CALL else MessageType.VOICE_CALL,
                content = content,
                metadata = metadata,
            )
        }

        override suspend fun resend(localId: Long) = messageEngine.resend(localId)
        override suspend fun cancel(localId: Long) = messageEngine.cancel(localId)
        override suspend fun deleteMessage(localId: Long): Boolean {
            val msg = repository.getMessageByLocalId(localId)
            val msgId = msg?.msgId
            if (msgId != null && msgId > 0L) {
                runCatching { apiClient.deleteMessage(authManager.accountId, msgId) }
            }
            repository.deleteMessageLocally(localId)
            return true
        }
    }

    override val contacts: ContactService
        get() = contactEngine

    override val media: MediaCacheService = object : MediaCacheService {
        override suspend fun resolveImage(url: String, bucket: ImageBucket): ResolvedImage =
            imageCacheManager.resolveImage(url, bucket).also {
                scope.launch { runCatching { diskCachePruner.pruneIfNeeded() } }
            }

        override suspend fun openProgressiveMedia(url: String): ProgressiveMediaHandle =
            progressiveMediaCache.open(url)

        override suspend fun getCachedFile(url: String): String? =
            imageCacheManager.getCachedFile(url) ?: progressiveMediaCache.getCachedFile(url)

        override suspend fun calculateDiskCacheBytes(): Long = diskCachePruner.calculateDiskCacheBytes()
        override suspend fun clearDiskCache() {
            imageCacheManager.clearMemoryCache()
            diskCachePruner.clearDiskCache()
        }
        override suspend fun pruneDiskCache(): Long = diskCachePruner.pruneIfNeeded()
    }

    override val transfers: TransferService = object : TransferService {
        override fun observeTransfer(taskId: String): Flow<TransferSnapshot?> = uploadManager.observeTransfer(taskId)
        override suspend fun pauseUpload(taskId: String) = uploadManager.pauseUpload(taskId)
        override suspend fun resumeUpload(taskId: String) = uploadManager.resumeUpload(taskId)
    }

    override val call: CallService
        get() = callMachine

    override val settings: SettingsService
        get() = settingsEngine

    // ==================== Internal Wiring ====================

    private suspend fun handleInboundPacket(packet: ImtpPacket) {
        when (packet) {
            is ChatMessagePacket -> syncEngine.onRealtimeChatPacket(packet)
            is MessageStateResponse -> messageEngine.onMessageStateResponse(packet)
            is SignalingPacket -> callMachine.onIncomingSignaling(packet)
            is SystemNotifyPacket -> syncEngine.onSystemNotifyPacket(packet)
            else -> Unit
        }
    }

    private suspend fun rebindAccountEngines(accountId: Long) {
        callMachine.shutdown()
        messageEngine.shutdown()
        syncEngine.shutdown()
        progressiveMediaCache.shutdown()
        repository.close()

        repository = createRepository(accountId)
        settingsEngine = createSettingsEngine(repository, accountId)
        syncEngine = createSyncEngine(repository)
        messageEngine = createMessageEngine(repository, syncEngine)
        contactEngine = ContactEngine(repository, apiClient) { authManager.accountId }
        imageCacheManager = createImageCache(repository, settingsEngine)
        progressiveMediaCache = createProgressiveCache(repository, settingsEngine)
        diskCachePruner = createDiskPruner(repository, settingsEngine)
        uploadManager = ChunkedUploadManager(repository, apiClient, logger = config.logger)
        callMachine = createCallMachine()
    }

    private fun createRepository(accountId: Long): ChatRepository {
        val dbPath = if (inMemoryDb || accountId == 0L) {
            ":memory:"
        } else {
            "${config.dataDir.trimEnd('/', '\\')}/u_${accountId}.db"
        }
        return ChatRepository(sqlDriverFactory, dbPath, logger = config.logger)
    }

    private fun createSettingsEngine(repo: ChatRepository, accountId: Long): SettingsEngine = SettingsEngine(
        repository = repo,
        initialSettings = ImtpSettings(
            maxCacheSizeMb = config.maxCacheSizeMb,
            dataDir = config.dataDir,
            cacheDir = config.cacheDir,
        ),
        dbFileNameProvider = { "u_${accountId}.db" },
    )

    private fun createSyncEngine(repo: ChatRepository): SyncEngine = SyncEngine(
        scope = scope,
        config = config,
        repository = repo,
        apiClient = apiClient,
        currentUserIdProvider = { authManager.accountId },
        onOutboxMergedFromHttp = { localId -> messageEngine.onMergedFromAuthoritativeSource(localId) },
        onTransientEvent = { event -> _events.emit(event) },
        logger = config.logger,
    )

    private fun createMessageEngine(repo: ChatRepository, sync: SyncEngine): MessageEngine = MessageEngine(
        scope = scope,
        config = config,
        repository = repo,
        currentUserIdProvider = { authManager.accountId },
        isOnline = { connectionManager.isOnline() },
        sendPacket = { pkt -> connectionManager.send(pkt) },
        triggerReconnect = { connectionManager.reconnectNow("outbox_send") },
        onDeliveredAck = { cid, msgId, seq, ts -> sync.onRealtimeDeliveredAck(cid, msgId, seq, ts) },
        onTransientEvent = { event -> _events.emit(event) },
        logger = config.logger,
    )

    private fun createImageCache(repo: ChatRepository, settings: SettingsEngine): ImageCacheManager = ImageCacheManager(
        cacheRootDirProvider = { settings.observeSettings().value.cacheDir },
        repository = repo,
        apiClient = apiClient,
        logger = config.logger,
    )

    private fun createProgressiveCache(repo: ChatRepository, settings: SettingsEngine): ProgressiveMediaCache =
        ProgressiveMediaCache(
            scope = scope,
            cacheRootDirProvider = { settings.observeSettings().value.cacheDir },
            repository = repo,
            apiClient = apiClient,
            logger = config.logger,
        )

    private fun createDiskPruner(repo: ChatRepository, settings: SettingsEngine): DiskCacheLruPruner =
        DiskCacheLruPruner(
            cacheRootDirProvider = { settings.observeSettings().value.cacheDir },
            maxCacheSizeMbProvider = { settings.observeSettings().value.maxCacheSizeMb },
            repository = repo,
            logger = config.logger,
        )

    private fun createCallMachine(): CallStateMachine = CallStateMachine(
        scope = scope,
        currentUserIdProvider = { authManager.accountId },
        sendSignaling = { pkt -> connectionManager.send(pkt) },
        onPersistCallRecord = { cid, isVideo, desc, meta ->
            messages.sendCallRecord(cid, isVideo, desc, meta)
        },
        ringTimeoutMs = config.callRingTimeoutMs,
        logger = config.logger,
    )

    private data class SendTarget(val sessionId: Long, val receiverId: Long, val deliveryMethod: DeliveryMethod)

    private suspend fun resolveTarget(conversationId: String): SendTarget {
        repository.getSessionByConversationId(conversationId)?.let { s ->
            return SendTarget(s.id, s.receiverUserId, s.deliveryMethod)
        }
        val selfId = authManager.accountId
        return if (ConversationIdUtil.isGroup(conversationId)) {
            val groupId = conversationId.removePrefix("G:").toLong()
            SendTarget(0L, groupId, DeliveryMethod.GROUP)
        } else {
            val parts = conversationId.removePrefix("S:").split("_")
            require(parts.size == 2) { "Invalid conversationId: $conversationId" }
            val a = parts[0].toLong()
            val b = parts[1].toLong()
            val peer = if (a == selfId) b else a
            SendTarget(0L, peer, DeliveryMethod.SINGLE)
        }
    }
}
