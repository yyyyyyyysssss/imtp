package org.imtp.engine.storage

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import okio.Path.Companion.toPath
import org.imtp.engine.ContactProfile
import org.imtp.engine.GroupProfile
import org.imtp.engine.ImtpLogger
import org.imtp.engine.LocalMessageStatus
import org.imtp.engine.MessageSnapshot
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.SessionSnapshot
import org.imtp.engine.SqlDriverFactory
import org.imtp.engine.TransferRole
import org.imtp.engine.TransferSnapshot
import org.imtp.engine.TransferStatus
import org.imtp.engine.platformCurrentTimeMillis
import org.imtp.engine.platformFileSystem
import org.imtp.engine.storage.db.ImtpDatabase
import org.imtp.engine.storage.db.Messages
import org.imtp.engine.storage.db.Sessions
import org.imtp.engine.storage.db.Upload_tasks
import org.imtp.engine.storage.db.User_profiles
import org.imtp.engine.util.PinyinIndex
import org.imtp.protocol.dto.GroupUserInfo
import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.util.ProtocolJson

data class MediaCacheRecord(
    val cacheKey: String,
    val remoteUrl: String,
    val mediaKind: String,
    val localRelPath: String,
    val sizeBytes: Long,
    val mime: String?,
    val lastAccessedAt: Long,
    val createdAt: Long,
)

/**
 * Single-writer serialized SQLDelight repository.
 * Enforces:
 * - All DB writes serialized via writeMutex (never hold network/IO inside transactions)
 * - Hole-tolerant synced_seq persistence (never clamps synced_seq downward on restart)
 * - Local unread_count derived strictly from actual visible non-self rows (seq > read_seq)
 * - Optional FTS5 full-text search with transparent LIKE fallback
 */
class ChatRepository(
    private val driverFactory: SqlDriverFactory,
    initialDbPath: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    private val writeMutex = Mutex()
    private val json = ProtocolJson.instance

    private var currentDbPath: String = initialDbPath
    private var driver: SqlDriver = openDriver(initialDbPath)
    private var db: ImtpDatabase = ImtpDatabase(driver)
    private var fts5Available: Boolean = initFts5(driver)

    val dbPath: String get() = currentDbPath

    private fun openDriver(path: String): SqlDriver {
        if (path != ":memory:") {
            val okioPath = path.toPath()
            okioPath.parent?.let { parent ->
                platformFileSystem().createDirectories(parent)
            }
        }
        val d = driverFactory.createDriver(path)
        ensureSchema(d)
        runCatching {
            d.execute(null, "PRAGMA journal_mode=WAL;", 0)
            d.execute(null, "PRAGMA synchronous=NORMAL;", 0)
            d.execute(null, "PRAGMA foreign_keys=ON;", 0)
            d.execute(null, "PRAGMA busy_timeout=5000;", 0)
        }
        return d
    }

    private fun ensureSchema(d: SqlDriver) {
        val currentVersion = queryUserVersion(d)
        val targetVersion = ImtpDatabase.Schema.version
        when {
            currentVersion == 0L -> {
                if (!tableExists(d, "sessions")) {
                    ImtpDatabase.Schema.create(d)
                }
                d.execute(null, "PRAGMA user_version = $targetVersion;", 0)
            }
            currentVersion < targetVersion -> {
                ImtpDatabase.Schema.migrate(d, currentVersion, targetVersion)
                d.execute(null, "PRAGMA user_version = $targetVersion;", 0)
            }
            else -> Unit // Existing up-to-date database: do not re-run CREATE TABLE
        }
    }

    private fun queryUserVersion(d: SqlDriver): Long {
        return d.executeQuery(
            identifier = null,
            sql = "PRAGMA user_version;",
            mapper = { cursor ->
                val v = if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L
                QueryResult.Value(v)
            },
            parameters = 0,
        ).value
    }

    private fun tableExists(d: SqlDriver, tableName: String): Boolean {
        return d.executeQuery(
            identifier = null,
            sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1;",
            mapper = { cursor ->
                QueryResult.Value(cursor.next().value)
            },
            parameters = 1,
            binders = {
                bindString(0, tableName)
            },
        ).value
    }

    private fun initFts5(d: SqlDriver): Boolean {
        return try {
            d.execute(
                null,
                "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(local_id UNINDEXED, conversation_id UNINDEXED, content);",
                0,
            )
            true
        } catch (e: Throwable) {
            logger.warn("Storage", "FTS5 unavailable on this SQLite build; falling back to LIKE search", e)
            false
        }
    }

    suspend fun <T> writeTransaction(block: () -> T): T = writeMutex.withLock {
        withContext(ioDispatcher) {
            db.transactionWithResult { block() }
        }
    }

    suspend fun <T> read(block: () -> T): T = withContext(ioDispatcher) { block() }

    // ==================== Sessions ====================

    fun observeSessions(): Flow<List<SessionSnapshot>> =
        db.imtpDatabaseQueries.selectAllSessions()
            .asFlow()
            .mapToList(ioDispatcher)
            .map { rows -> rows.map { it.toSnapshot() } }

    fun observeTotalUnreadCount(): Flow<Int> =
        db.imtpDatabaseQueries.selectTotalUnreadCount()
            .asFlow()
            .mapToOne(ioDispatcher)
            .map { it.toInt() }

    suspend fun getAllSessions(): List<SessionSnapshot> = read {
        db.imtpDatabaseQueries.selectAllSessions().executeAsList().map { it.toSnapshot() }
    }

    suspend fun getSessionByConversationId(conversationId: String): SessionSnapshot? = read {
        db.imtpDatabaseQueries.selectSessionByConversationId(conversationId).executeAsOneOrNull()?.toSnapshot()
    }

    suspend fun getSessionById(sessionId: Long): SessionSnapshot? = read {
        db.imtpDatabaseQueries.selectSessionById(sessionId).executeAsOneOrNull()?.toSnapshot()
    }

    suspend fun upsertSession(session: SessionSnapshot) = writeTransaction {
        val q = db.imtpDatabaseQueries
        q.upsertSession(
            id = session.id,
            user_id = session.userId,
            receiver_user_id = session.receiverUserId,
            conversation_id = session.conversationId,
            delivery_method = session.deliveryMethod.name,
            name = session.name,
            avatar = session.avatar,
            last_msg_type = session.lastMsgType?.value?.toLong(),
            last_msg_content = session.lastMsgContent,
            last_msg_user_name = session.lastMsgUserName,
            last_msg_time = session.lastMsgTime,
            unread_count = session.unreadCount.toLong(),
            synced_seq = session.syncedSeq,
            max_known_seq = session.maxKnownSeq,
            read_seq = session.readSeq,
            history_exhausted = if (session.historyExhausted) 1L else 0L,
            is_pinned = if (session.isPinned) 1L else 0L,
            is_muted = if (session.isMuted) 1L else 0L,
            deleted_boundary_seq = session.deletedBoundarySeq,
            updated_at = session.updatedAt,
        )
    }

    /**
     * Calibrates session cursors on startup without rolling back persisted synced_seq
     * (holes at middle or tail of a conversation are explicitly allowed).
     */
    suspend fun calibrateSessionsOnStartup() = writeTransaction {
        val q = db.imtpDatabaseQueries
        val now = platformCurrentTimeMillis()
        for (row in q.selectAllSessions().executeAsList()) {
            val msgMaxSeq = q.selectMaxMessageSeq(row.conversation_id).executeAsOne()
            val syncedSeq = row.synced_seq // trusted atomic cursor; never clamped down
            val maxKnownSeq = maxOf(row.max_known_seq, syncedSeq, msgMaxSeq)
            val unreadCount = q.countUnreadNonSelfMessages(row.conversation_id, row.read_seq).executeAsOne()
            if (maxKnownSeq != row.max_known_seq || unreadCount != row.unread_count) {
                q.updateSessionCursors(
                    synced_seq = syncedSeq,
                    max_known_seq = maxKnownSeq,
                    read_seq = row.read_seq,
                    unread_count = unreadCount,
                    updated_at = now,
                    conversation_id = row.conversation_id,
                )
            }
        }
    }

    suspend fun updateSessionCursors(
        conversationId: String,
        syncedSeq: Long,
        maxKnownSeq: Long,
        readSeq: Long,
    ): Int = writeTransaction {
        val q = db.imtpDatabaseQueries
        val unread = q.countUnreadNonSelfMessages(conversationId, readSeq).executeAsOne()
        q.updateSessionCursors(
            synced_seq = syncedSeq,
            max_known_seq = maxKnownSeq,
            read_seq = readSeq,
            unread_count = unread,
            updated_at = platformCurrentTimeMillis(),
            conversation_id = conversationId,
        )
        unread.toInt()
    }

    suspend fun updateSessionHistoryExhausted(conversationId: String, exhausted: Boolean) = writeTransaction {
        db.imtpDatabaseQueries.updateSessionHistoryExhausted(
            history_exhausted = if (exhausted) 1L else 0L,
            updated_at = platformCurrentTimeMillis(),
            conversation_id = conversationId,
        )
    }

    suspend fun deleteSessionLocally(conversationId: String, boundarySeq: Long = 0L) = writeTransaction {
        val q = db.imtpDatabaseQueries
        if (boundarySeq > 0L) {
            q.updateSessionDeletedBoundary(boundarySeq, platformCurrentTimeMillis(), conversationId)
        }
        q.selectSessionByConversationId(conversationId).executeAsOneOrNull()?.let { session ->
            q.deleteDraft(session.id)
        }
        q.deleteMessagesByConversationId(conversationId)
        deleteFtsByConversation(conversationId)
        q.deleteSessionByConversationId(conversationId)
    }

    // ==================== Messages ====================

    fun observeTimeline(conversationId: String, limit: Int): Flow<List<MessageSnapshot>> =
        db.imtpDatabaseQueries.selectTimelineMessages(conversationId, limit.toLong())
            .asFlow()
            .mapToList(ioDispatcher)
            .map { rows -> rows.map { it.toSnapshot() } }

    suspend fun getMessageByLocalId(localId: Long): MessageSnapshot? = read {
        db.imtpDatabaseQueries.selectMessageByLocalId(localId).executeAsOneOrNull()?.toSnapshot()
    }

    suspend fun getMessageBySenderAndAckId(senderId: Long, ackId: Long): MessageSnapshot? = read {
        db.imtpDatabaseQueries.selectMessageBySenderAndAckId(senderId, ackId).executeAsOneOrNull()?.toSnapshot()
    }

    suspend fun getMessageByMsgId(msgId: Long): MessageSnapshot? = read {
        db.imtpDatabaseQueries.selectMessageByMsgId(msgId).executeAsOneOrNull()?.toSnapshot()
    }

    suspend fun getOlderMessages(conversationId: String, beforeSeq: Long, limit: Int): List<MessageSnapshot> = read {
        db.imtpDatabaseQueries.selectOlderMessages(conversationId, beforeSeq, limit.toLong())
            .executeAsList()
            .map { it.toSnapshot() }
    }

    suspend fun getSeqsAbove(conversationId: String, afterSeq: Long): List<Long> = read {
        db.imtpDatabaseQueries.selectSeqsAbove(conversationId, afterSeq).executeAsList()
    }

    suspend fun getPendingOutboxMessages(): List<MessageSnapshot> = read {
        db.imtpDatabaseQueries.selectPendingOutboxMessages().executeAsList().map { it.toSnapshot() }
    }

    suspend fun insertLocalMessage(msg: MessageSnapshot) = writeTransaction {
        insertMessageInternal(msg)
    }

    /**
     * Upsert an inbound or synced authoritative message with exact deduplication:
     * 1. Match by msgId
     * 2. Match by (conversationId, seq) when seq > 0
     * 3. Match by (senderId, ackId) for self-sent messages (HTTP-first / late ACK merge!)
     * Terminal status (DELIVERED/READ) is never downgraded.
     */
    suspend fun upsertAuthoritativeMessagesAndAdvance(
        conversationId: String,
        messages: List<MessageSnapshot>,
        newSyncedSeq: Long? = null,
        newMaxKnownSeq: Long? = null,
        newReadSeq: Long? = null,
    ): List<Long> = writeTransaction {
        val q = db.imtpDatabaseQueries
        val mergedLocalIds = mutableListOf<Long>()
        var latestMsg: MessageSnapshot? = null

        for (msg in messages) {
            val existing = findExistingMessageInternal(msg)
            if (existing != null) {
                q.updateMessageDelivered(
                    msgId = msg.msgId,
                    seq = msg.seq,
                    timestamp = msg.timestamp,
                    localId = existing.local_id,
                )
                mergedLocalIds.add(existing.local_id)
            } else {
                insertMessageInternal(msg)
                mergedLocalIds.add(msg.localId)
            }
            if (latestMsg == null || msg.seq > latestMsg.seq || (msg.seq == latestMsg.seq && msg.timestamp > latestMsg.timestamp)) {
                latestMsg = msg
            }
        }

        val session = q.selectSessionByConversationId(conversationId).executeAsOneOrNull()
        if (session != null) {
            val now = platformCurrentTimeMillis()
            val msgMaxSeq = q.selectMaxMessageSeq(conversationId).executeAsOne()
            val syncedSeq = maxOf(session.synced_seq, newSyncedSeq ?: session.synced_seq)
            val maxKnownSeq = maxOf(session.max_known_seq, syncedSeq, newMaxKnownSeq ?: 0L, msgMaxSeq)
            val readSeq = maxOf(session.read_seq, newReadSeq ?: 0L)
            val unread = q.countUnreadNonSelfMessages(conversationId, readSeq).executeAsOne()

            q.updateSessionCursors(
                synced_seq = syncedSeq,
                max_known_seq = maxKnownSeq,
                read_seq = readSeq,
                unread_count = unread,
                updated_at = now,
                conversation_id = conversationId,
            )

            if (latestMsg != null) {
                q.updateSessionLastMessage(
                    lastMsgType = latestMsg.type.value.toLong(),
                    lastMsgContent = latestMsg.content,
                    lastMsgUserName = latestMsg.senderName,
                    lastMsgTime = latestMsg.timestamp,
                    updatedAt = now,
                    conversationId = conversationId,
                )
            }
        }
        mergedLocalIds
    }

    suspend fun markOutboxDelivered(
        senderId: Long,
        ackId: Long,
        msgId: Long,
        seq: Long,
        timestamp: Long,
    ): MessageSnapshot? = writeTransaction {
        val q = db.imtpDatabaseQueries
        val existing = q.selectMessageBySenderAndAckId(senderId, ackId).executeAsOneOrNull()
            ?: return@writeTransaction null
        q.updateMessageDelivered(
            msgId = if (msgId > 0L) msgId else null,
            seq = seq,
            timestamp = timestamp,
            localId = existing.local_id,
        )
        q.selectMessageByLocalId(existing.local_id).executeAsOneOrNull()?.toSnapshot()
    }

    suspend fun updateMessageStatus(
        localId: Long,
        status: LocalMessageStatus,
        attempt: Int,
        nextRetryAt: Long = 0L,
    ): Boolean = writeTransaction {
        val q = db.imtpDatabaseQueries
        val existing = q.selectMessageByLocalId(localId).executeAsOneOrNull() ?: return@writeTransaction false
        // Terminal DELIVERED/READ states are irreversible; stale failure callbacks cannot overwrite them
        if ((existing.status == LocalMessageStatus.DELIVERED.name || existing.status == LocalMessageStatus.READ.name) &&
            (status == LocalMessageStatus.FAILED || status == LocalMessageStatus.IN_FLIGHT || status == LocalMessageStatus.QUEUED)
        ) {
            return@writeTransaction false
        }
        q.updateMessageStatus(
            status = status.name,
            attempt = attempt.toLong(),
            next_retry_at = nextRetryAt,
            local_id = localId,
        )
        true
    }

    suspend fun updateMessagePayloadAndQueue(
        localId: Long,
        content: String?,
        metadata: MessageMetadata?,
        status: LocalMessageStatus = LocalMessageStatus.QUEUED,
    ) = writeTransaction {
        val metaJson = metadata?.let { json.encodeToString(MessageMetadata.serializer(), it) }
        db.imtpDatabaseQueries.updateMessageContentAndMetadata(
            content = content,
            metadata_json = metaJson,
            status = status.name,
            local_id = localId,
        )
        upsertFts(localId, db.imtpDatabaseQueries.selectMessageByLocalId(localId).executeAsOneOrNull()?.conversation_id.orEmpty(), content)
    }

    suspend fun markMessagesReadUpTo(conversationId: String, readSeq: Long) = writeTransaction {
        db.imtpDatabaseQueries.markMessagesReadUpTo(conversationId, readSeq)
    }

    suspend fun deleteMessageLocally(localId: Long) = writeTransaction {
        db.imtpDatabaseQueries.deleteMessageByLocalId(localId)
        deleteFtsByLocalId(localId)
    }

    suspend fun searchMessages(conversationId: String?, keyword: String, limit: Int): List<MessageSnapshot> = read {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return@read emptyList()
        if (fts5Available) {
            val matchedIds = queryFtsIds(conversationId, trimmed, limit)
            if (matchedIds.isNotEmpty()) {
                return@read matchedIds.mapNotNull { id ->
                    db.imtpDatabaseQueries.selectMessageByLocalId(id).executeAsOneOrNull()?.toSnapshot()
                }
            }
        }
        val rows = if (conversationId.isNullOrBlank()) {
            db.imtpDatabaseQueries.searchMessagesLikeAll(trimmed, limit.toLong()).executeAsList()
        } else {
            db.imtpDatabaseQueries.searchMessagesLikeInConv(conversationId, trimmed, limit.toLong()).executeAsList()
        }
        rows.map { it.toSnapshot() }
    }

    // ==================== Drafts ====================

    suspend fun saveDraft(sessionId: Long, draftText: String) = writeTransaction {
        if (draftText.isEmpty()) {
            db.imtpDatabaseQueries.deleteDraft(sessionId)
        } else {
            db.imtpDatabaseQueries.upsertDraft(sessionId, draftText, platformCurrentTimeMillis())
        }
    }

    suspend fun loadDraft(sessionId: Long): String? = read {
        db.imtpDatabaseQueries.selectDraft(sessionId).executeAsOneOrNull()
    }

    // ==================== Contacts & Groups ====================

    fun observeFriends(): Flow<List<ContactProfile>> =
        db.imtpDatabaseQueries.selectFriends()
            .asFlow()
            .mapToList(ioDispatcher)
            .map { rows -> rows.map { it.toContactProfile() } }

    fun observeGroups(): Flow<List<GroupProfile>> =
        db.imtpDatabaseQueries.selectAllGroups()
            .asFlow()
            .mapToList(ioDispatcher)
            .map { rows ->
                rows.map { row ->
                    val members = row.members_json?.let {
                        runCatching { json.decodeFromString(ListSerializer(GroupUserInfo.serializer()), it) }
                            .getOrDefault(emptyList())
                    }.orEmpty()
                    GroupProfile(
                        groupId = row.group_id,
                        name = row.name,
                        note = row.note,
                        avatar = row.avatar,
                        memberCount = row.member_count.toInt(),
                        members = members,
                    )
                }
            }

    suspend fun replaceFriends(friends: List<ContactProfile>) = writeTransaction {
        val q = db.imtpDatabaseQueries
        val now = platformCurrentTimeMillis()
        q.deleteProfilesByRelation("FRIEND")
        for (f in friends) {
            q.upsertUserProfile(
                user_id = f.userId,
                username = f.username,
                nickname = f.nickname,
                nickname_pinyin = f.nicknamePinyin ?: PinyinIndex.initialsKey(f.remark ?: f.nickname ?: f.username),
                remark = f.remark,
                avatar = f.avatar,
                relation_type = "FRIEND",
                updated_at = now,
            )
        }
    }

    suspend fun replaceGroups(groups: List<GroupProfile>) = writeTransaction {
        val q = db.imtpDatabaseQueries
        val now = platformCurrentTimeMillis()
        q.deleteAllGroups()
        for (g in groups) {
            val membersJson = json.encodeToString(ListSerializer(GroupUserInfo.serializer()), g.members)
            q.upsertGroup(
                group_id = g.groupId,
                name = g.name,
                note = g.note,
                avatar = g.avatar,
                member_count = g.memberCount.toLong(),
                members_json = membersJson,
                updated_at = now,
            )
        }
    }

    suspend fun getAllContacts(): List<ContactProfile> = read {
        db.imtpDatabaseQueries.selectAllProfiles().executeAsList().map { it.toContactProfile() }
    }

    // ==================== Upload Tasks ====================

    suspend fun upsertUploadTask(
        taskId: String,
        localId: Long,
        role: TransferRole,
        sourceRef: String,
        fingerprint: String?,
        size: Long,
        mime: String,
        uploadId: String?,
        chunkSize: Int,
        totalChunk: Int,
        uploadedChunks: Set<Int>,
        status: TransferStatus,
        attempt: Int,
        nextRetryAt: Long,
        remoteUrl: String?,
    ) = writeTransaction {
        val chunksJson = json.encodeToString(ListSerializer(Int.serializer()), uploadedChunks.sorted())
        db.imtpDatabaseQueries.upsertUploadTask(
            task_id = taskId,
            local_id = localId,
            role = role.name,
            source_ref = sourceRef,
            fingerprint = fingerprint,
            size = size,
            mime = mime,
            upload_id = uploadId,
            chunk_size = chunkSize.toLong(),
            total_chunk = totalChunk.toLong(),
            uploaded_chunks_json = chunksJson,
            status = status.name,
            attempt = attempt.toLong(),
            next_retry_at = nextRetryAt,
            remote_url = remoteUrl,
            updated_at = platformCurrentTimeMillis(),
        )
    }

    suspend fun getUploadTasksByLocalId(localId: Long): List<Upload_tasks> = read {
        db.imtpDatabaseQueries.selectUploadTasksByLocalId(localId).executeAsList()
    }

    suspend fun getUploadTaskById(taskId: String): Upload_tasks? = read {
        db.imtpDatabaseQueries.selectUploadTaskById(taskId).executeAsOneOrNull()
    }

    // ==================== Media Cache Index ====================

    suspend fun upsertMediaCache(record: MediaCacheRecord) = writeTransaction {
        db.imtpDatabaseQueries.upsertMediaCacheEntry(
            cache_key = record.cacheKey,
            remote_url = record.remoteUrl,
            media_kind = record.mediaKind,
            local_rel_path = record.localRelPath,
            size_bytes = record.sizeBytes,
            mime = record.mime,
            last_accessed_at = record.lastAccessedAt,
            created_at = record.createdAt,
        )
    }

    suspend fun getMediaCache(cacheKey: String): MediaCacheRecord? = read {
        db.imtpDatabaseQueries.selectMediaCacheEntry(cacheKey).executeAsOneOrNull()?.let {
            MediaCacheRecord(
                cacheKey = it.cache_key,
                remoteUrl = it.remote_url,
                mediaKind = it.media_kind,
                localRelPath = it.local_rel_path,
                sizeBytes = it.size_bytes,
                mime = it.mime,
                lastAccessedAt = it.last_accessed_at,
                createdAt = it.created_at,
            )
        }
    }

    suspend fun touchMediaCache(cacheKey: String) = writeTransaction {
        db.imtpDatabaseQueries.touchMediaCacheEntry(platformCurrentTimeMillis(), cacheKey)
    }

    suspend fun getAllMediaCacheLru(): List<MediaCacheRecord> = read {
        db.imtpDatabaseQueries.selectAllMediaCacheLru().executeAsList().map {
            MediaCacheRecord(
                cacheKey = it.cache_key,
                remoteUrl = it.remote_url,
                mediaKind = it.media_kind,
                localRelPath = it.local_rel_path,
                sizeBytes = it.size_bytes,
                mime = it.mime,
                lastAccessedAt = it.last_accessed_at,
                createdAt = it.created_at,
            )
        }
    }

    suspend fun getTotalMediaCacheBytes(): Long = read {
        db.imtpDatabaseQueries.selectTotalMediaCacheBytes().executeAsOne()
    }

    suspend fun deleteMediaCache(cacheKey: String) = writeTransaction {
        db.imtpDatabaseQueries.deleteMediaCacheEntry(cacheKey)
    }

    suspend fun clearMediaCacheIndex() = writeTransaction {
        db.imtpDatabaseQueries.clearMediaCacheIndex()
    }

    // ==================== KV Settings ====================

    suspend fun putSetting(key: String, valueJson: String) = writeTransaction {
        db.imtpDatabaseQueries.upsertSetting(key, valueJson, platformCurrentTimeMillis())
    }

    suspend fun getSetting(key: String): String? = read {
        db.imtpDatabaseQueries.selectSetting(key).executeAsOneOrNull()
    }

    // ==================== Safe Directory Migration & Close ====================

    /**
     * Safe SQLite directory migration:
     * stop writes -> PRAGMA wal_checkpoint(TRUNCATE) -> close db -> move db file -> reopen.
     */
    suspend fun migrateDatabaseFile(newDbPath: String) = writeMutex.withLock {
        withContext(ioDispatcher) {
            if (currentDbPath == ":memory:" || newDbPath == currentDbPath) return@withContext
            val fs = platformFileSystem()
            val oldPath = currentDbPath.toPath()
            val targetPath = newDbPath.toPath()
            targetPath.parent?.let { fs.createDirectories(it) }

            runCatching { driver.execute(null, "PRAGMA wal_checkpoint(TRUNCATE);", 0) }
            driver.close()

            if (fs.exists(oldPath)) {
                fs.copy(oldPath, targetPath)
                runCatching { fs.delete(oldPath) }
                runCatching { fs.delete("${currentDbPath}-wal".toPath()) }
                runCatching { fs.delete("${currentDbPath}-shm".toPath()) }
            }
            currentDbPath = newDbPath
            driver = openDriver(newDbPath)
            db = ImtpDatabase(driver)
            fts5Available = initFts5(driver)
        }
    }

    suspend fun close() = writeMutex.withLock {
        withContext(ioDispatcher) {
            runCatching { driver.execute(null, "PRAGMA wal_checkpoint(TRUNCATE);", 0) }
            driver.close()
        }
    }

    // ==================== Internal Helpers ====================

    private fun findExistingMessageInternal(msg: MessageSnapshot): Messages? {
        val q = db.imtpDatabaseQueries
        if (msg.msgId != null && msg.msgId > 0L) {
            q.selectMessageByMsgId(msg.msgId).executeAsOneOrNull()?.let { return it }
        }
        if (msg.seq > 0L) {
            q.selectMessageByConvAndSeq(msg.conversationId, msg.seq).executeAsOneOrNull()?.let { return it }
        }
        if (msg.ackId != null && msg.ackId > 0L) {
            q.selectMessageBySenderAndAckId(msg.senderId, msg.ackId).executeAsOneOrNull()?.let { return it }
        }
        return null
    }

    private fun insertMessageInternal(msg: MessageSnapshot) {
        val metaJson = msg.metadata?.let { json.encodeToString(MessageMetadata.serializer(), it) }
        db.imtpDatabaseQueries.insertMessage(
            local_id = msg.localId,
            msg_id = msg.msgId,
            ack_id = msg.ackId,
            session_id = msg.sessionId,
            conversation_id = msg.conversationId,
            seq = msg.seq,
            sender_id = msg.senderId,
            receiver_id = msg.receiverId,
            sender_name = msg.senderName,
            sender_avatar = msg.senderAvatar,
            is_self = if (msg.isSelf) 1L else 0L,
            type = msg.type.value.toLong(),
            delivery_method = msg.deliveryMethod.name,
            content = msg.content,
            metadata_json = metaJson,
            timestamp = msg.timestamp,
            status = msg.status.name,
            attempt = msg.attempt.toLong(),
            next_retry_at = 0L,
            created_at = msg.createdAt,
        )
        upsertFts(msg.localId, msg.conversationId, msg.content)
    }

    private fun upsertFts(localId: Long, conversationId: String, content: String?) {
        if (!fts5Available || content.isNullOrBlank()) return
        runCatching {
            driver.execute(null, "DELETE FROM messages_fts WHERE local_id = ?;", 1) {
                bindLong(0, localId)
            }
            driver.execute(null, "INSERT INTO messages_fts(local_id, conversation_id, content) VALUES (?, ?, ?);", 3) {
                bindLong(0, localId)
                bindString(1, conversationId)
                bindString(2, content)
            }
        }
    }

    private fun deleteFtsByLocalId(localId: Long) {
        if (!fts5Available) return
        runCatching {
            driver.execute(null, "DELETE FROM messages_fts WHERE local_id = ?;", 1) {
                bindLong(0, localId)
            }
        }
    }

    private fun deleteFtsByConversation(conversationId: String) {
        if (!fts5Available) return
        runCatching {
            driver.execute(null, "DELETE FROM messages_fts WHERE conversation_id = ?;", 1) {
                bindString(0, conversationId)
            }
        }
    }

    private fun queryFtsIds(conversationId: String?, keyword: String, limit: Int): List<Long> {
        val escaped = keyword.replace("\"", "\"\"")
        val matchExpr = "\"$escaped\""
        return runCatching {
            val sql = if (conversationId.isNullOrBlank()) {
                "SELECT local_id FROM messages_fts WHERE messages_fts MATCH ? LIMIT ?;"
            } else {
                "SELECT local_id FROM messages_fts WHERE conversation_id = ? AND messages_fts MATCH ? LIMIT ?;"
            }
            val paramCount = if (conversationId.isNullOrBlank()) 2 else 3
            driver.executeQuery(
                identifier = null,
                sql = sql,
                mapper = { cursor ->
                    val list = mutableListOf<Long>()
                    while (cursor.next().value) {
                        cursor.getLong(0)?.let { list.add(it) }
                    }
                    QueryResult.Value(list)
                },
                parameters = paramCount,
                binders = {
                    if (conversationId.isNullOrBlank()) {
                        bindString(0, matchExpr)
                        bindLong(1, limit.toLong())
                    } else {
                        bindString(0, conversationId)
                        bindString(1, matchExpr)
                        bindLong(2, limit.toLong())
                    }
                },
            ).value
        }.getOrDefault(emptyList())
    }

    private fun Sessions.toSnapshot(): SessionSnapshot = SessionSnapshot(
        id = id,
        userId = user_id,
        receiverUserId = receiver_user_id,
        conversationId = conversation_id,
        deliveryMethod = runCatching { DeliveryMethod.valueOf(delivery_method) }.getOrDefault(DeliveryMethod.SINGLE),
        name = name,
        avatar = avatar,
        lastMsgType = last_msg_type?.toInt()?.let { MessageType.findByValue(it) },
        lastMsgContent = last_msg_content,
        lastMsgUserName = last_msg_user_name,
        lastMsgTime = last_msg_time,
        unreadCount = unread_count.toInt(),
        syncedSeq = synced_seq,
        maxKnownSeq = max_known_seq,
        readSeq = read_seq,
        historyExhausted = history_exhausted != 0L,
        isPinned = is_pinned != 0L,
        isMuted = is_muted != 0L,
        deletedBoundarySeq = deleted_boundary_seq,
        updatedAt = updated_at,
    )

    private fun Messages.toSnapshot(): MessageSnapshot = MessageSnapshot(
        localId = local_id,
        msgId = msg_id,
        ackId = ack_id,
        sessionId = session_id,
        conversationId = conversation_id,
        seq = seq,
        senderId = sender_id,
        receiverId = receiver_id,
        senderName = sender_name,
        senderAvatar = sender_avatar,
        isSelf = is_self != 0L,
        type = MessageType.findByValue(type.toInt()) ?: MessageType.TEXT,
        deliveryMethod = runCatching { DeliveryMethod.valueOf(delivery_method) }.getOrDefault(DeliveryMethod.SINGLE),
        content = content,
        metadata = metadata_json?.let { runCatching { json.decodeFromString(MessageMetadata.serializer(), it) }.getOrNull() },
        timestamp = timestamp,
        status = runCatching { LocalMessageStatus.valueOf(status) }.getOrDefault(LocalMessageStatus.DELIVERED),
        attempt = attempt.toInt(),
        createdAt = created_at,
    )

    private fun User_profiles.toContactProfile(): ContactProfile {
        val display = remark?.takeIf { it.isNotBlank() } ?: nickname?.takeIf { it.isNotBlank() } ?: username
        return ContactProfile(
            userId = user_id,
            username = username,
            nickname = nickname,
            nicknamePinyin = nickname_pinyin,
            remark = remark,
            avatar = avatar,
            relationType = relation_type,
            initialLetter = PinyinIndex.initialLetter(display),
        )
    }
}

fun Upload_tasks.toTransferSnapshot(): TransferSnapshot {
    val uploadedList = runCatching {
        ProtocolJson.instance.decodeFromString(ListSerializer(Int.serializer()), uploaded_chunks_json)
    }.getOrDefault(emptyList())
    val uploadedBytes = (uploadedList.size.toLong() * chunk_size).coerceAtMost(size)
    val progress = if (size <= 0L) 1f else (uploadedBytes.toFloat() / size.toFloat()).coerceIn(0f, 1f)
    return TransferSnapshot(
        taskId = task_id,
        localId = local_id,
        role = runCatching { TransferRole.valueOf(role) }.getOrDefault(TransferRole.MAIN),
        size = size,
        uploadedBytes = uploadedBytes,
        progress = if (status == TransferStatus.COMPLETED.name) 1f else progress,
        status = runCatching { TransferStatus.valueOf(status) }.getOrDefault(TransferStatus.PENDING),
        remoteUrl = remote_url,
    )
}
