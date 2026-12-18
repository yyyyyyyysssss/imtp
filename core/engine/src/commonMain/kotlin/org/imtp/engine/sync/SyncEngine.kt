package org.imtp.engine.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.imtp.engine.AroundPage
import org.imtp.engine.DiagnosticEvent
import org.imtp.engine.ImtpConfig
import org.imtp.engine.ImtpLogger
import org.imtp.engine.LocalMessageStatus
import org.imtp.engine.MessagePage
import org.imtp.engine.MessageSnapshot
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.SessionSnapshot
import org.imtp.engine.TransientEvent
import org.imtp.engine.http.ImtpApiClient
import org.imtp.engine.platformCurrentTimeMillis
import org.imtp.engine.storage.ChatRepository
import org.imtp.engine.util.IdGenerator
import org.imtp.protocol.dto.BatchSyncRequest
import org.imtp.protocol.dto.MessageInfo
import org.imtp.protocol.dto.SessionDeleteInfo
import org.imtp.protocol.dto.SessionReadInfo
import org.imtp.protocol.dto.UserSessionInfo
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.enums.SystemNotifyType
import org.imtp.protocol.packet.ChatMessagePacket
import org.imtp.protocol.packet.SystemNotifyPacket
import org.imtp.protocol.util.ConversationIdUtil
import org.imtp.protocol.util.ProtocolJson

/**
 * Hole-Tolerant Three-Cursor Sync Engine (syncedSeq / maxKnownSeq / readSeq):
 *
 * Core Invariants:
 * 1. Conversation `seq` is strictly monotonically increasing and unique, NOT required to be contiguous
 *    (permanent holes from DB rollback, deletion, recall, or distributed allocation are normal).
 * 2. Real-time path NEVER blocks UI on holes and NEVER drops messages with `seq <= syncedSeq`
 *    (deduplicates strictly by msgId, (conversationId, seq), and (senderId, ackId)).
 * 3. Per-conversation single-flight serialized delta puller (`syncingDelta` + `gapSyncPending`):
 *    - Full page (size >= limit): advances `syncedSeq` ONLY to `pageMaxSeq`.
 *    - Tail / empty page (size < limit): confirms missing numbers up to pre-request `targetSeqSnapshot`
 *      are permanent holes and advances `syncedSeq` to `max(pageMaxSeq, targetSeqSnapshot)` in ONE step.
 * 4. Large-gap cutoff triggers on new device (`syncedSeq == 0`) or after > N full pages of *actual*
 *    missing messages (NOT raw `maxKnownSeq - syncedSeq` subtraction).
 * 5. `unreadCount` is strictly counted from actual visible local non-self messages (`seq > readSeq`),
 *    and `history_exhausted` is set strictly when server `/messages` returns `< limit` rows.
 * 6. Lightweight recent-window rescan handles rare concurrent late DB commits without rolling back `syncedSeq`.
 */
class SyncEngine(
    private val scope: CoroutineScope,
    private val config: ImtpConfig,
    private val repository: ChatRepository,
    private val apiClient: ImtpApiClient,
    private val currentUserIdProvider: () -> Long,
    private val onOutboxMergedFromHttp: suspend (localId: Long) -> Unit = {},
    private val onTransientEvent: suspend (TransientEvent) -> Unit = {},
    private val clockMs: () -> Long = { platformCurrentTimeMillis() },
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    private val json = ProtocolJson.instance

    private val syncMutex = Mutex()
    private val syncingDelta = mutableSetOf<String>()
    private val gapSyncPending = mutableSetOf<String>()
    private val gapDebounceJobs = mutableMapOf<String, Job>()

    private val readMutex = Mutex()
    private val readDebounceJobs = mutableMapOf<String, Job>()
    private val pendingReadSeq = mutableMapOf<String, Long>()

    // ==================== Session Sync & Batch Delta Sync ====================

    suspend fun syncSessionsAndDeltas(): List<SessionSnapshot> {
        val userId = currentUserIdProvider()
        val remoteSessions = mutableListOf<UserSessionInfo>()
        var cursorTime: Long? = null
        var cursorId: Long? = null

        while (true) {
            val page = apiClient.fetchUserSessions(userId, cursorTime, cursorId, limit = 50)
            remoteSessions.addAll(page)
            if (page.size < 50) break
            val last = page.last()
            cursorTime = last.lastMsgTime
            cursorId = last.id
            if (cursorTime == null || cursorId == null) break
        }

        val batchItems = mutableListOf<BatchSyncRequest.Item>()
        val targetSnapshots = mutableMapOf<String, Long>()
        val now = clockMs()

        for (remote in remoteSessions) {
            val cid = resolveConversationId(userId, remote) ?: continue
            val existing = repository.getSessionByConversationId(cid)
            val remoteMaxSeq = remote.maxSeq ?: 0L
            val remoteReadSeq = remote.readSeq ?: 0L
            val delivery = remote.deliveryMethod ?: if (ConversationIdUtil.isGroup(cid)) DeliveryMethod.GROUP else DeliveryMethod.SINGLE

            val merged = SessionSnapshot(
                id = remote.id ?: existing?.id ?: 0L,
                userId = userId,
                receiverUserId = remote.receiverUserId ?: existing?.receiverUserId ?: 0L,
                conversationId = cid,
                deliveryMethod = delivery,
                name = remote.name ?: existing?.name ?: "",
                avatar = remote.avatar ?: existing?.avatar,
                lastMsgType = remote.lastMsgType ?: existing?.lastMsgType,
                lastMsgContent = remote.lastMsgContent ?: existing?.lastMsgContent,
                lastMsgUserName = remote.lastUserName ?: existing?.lastMsgUserName,
                lastMsgTime = maxOf(remote.lastMsgTime ?: 0L, existing?.lastMsgTime ?: 0L),
                unreadCount = existing?.unreadCount ?: 0,
                syncedSeq = existing?.syncedSeq ?: 0L,
                maxKnownSeq = maxOf(existing?.maxKnownSeq ?: 0L, remoteMaxSeq),
                readSeq = maxOf(existing?.readSeq ?: 0L, remoteReadSeq),
                historyExhausted = existing?.historyExhausted ?: false,
                isPinned = existing?.isPinned ?: false,
                isMuted = existing?.isMuted ?: false,
                deletedBoundarySeq = existing?.deletedBoundarySeq ?: 0L,
                updatedAt = now,
            )
            repository.upsertSession(merged)

            // Only batch-sync conversations that already have syncedSeq > 0 and a gap;
            // brand-new devices (syncedSeq == 0) fast-open latest screen on demand or via delta puller.
            if (merged.maxKnownSeq > merged.syncedSeq && merged.syncedSeq > 0L) {
                batchItems.add(
                    BatchSyncRequest.Item(
                        sessionId = merged.id,
                        conversationId = cid,
                        afterSeq = merged.syncedSeq,
                        limit = config.syncPageSize,
                    ),
                )
                targetSnapshots[cid] = merged.maxKnownSeq
            }
        }

        if (batchItems.isNotEmpty()) {
            runCatching {
                val batchResp = apiClient.batchSyncMessages(userId, BatchSyncRequest(batchItems))
                for ((cid, convResult) in batchResp.results) {
                    val session = repository.getSessionByConversationId(cid) ?: continue
                    val targetSnapshot = maxOf(targetSnapshots[cid] ?: 0L, convResult.maxSeq ?: 0L)
                    val mapped = convResult.messages.map { it.toSnapshot(userId, session.id, session.deliveryMethod) }
                    val pageMaxSeq = mapped.maxOfOrNull { it.seq } ?: 0L

                    val nextSyncedSeq = if (convResult.hasMore) {
                        maxOf(session.syncedSeq, pageMaxSeq)
                    } else {
                        // Tail reached: cross any permanent holes up to targetSnapshot in one step
                        maxOf(session.syncedSeq, pageMaxSeq, targetSnapshot)
                    }

                    val mergedLocalIds = repository.upsertAuthoritativeMessagesAndAdvance(
                        conversationId = cid,
                        messages = mapped,
                        newSyncedSeq = nextSyncedSeq,
                        newMaxKnownSeq = maxOf(targetSnapshot, pageMaxSeq),
                    )
                    notifyMergedOutbox(mapped, mergedLocalIds)

                    if (convResult.hasMore) {
                        requestGapSync(cid, immediate = true)
                    }
                }
            }.onFailure { e ->
                logger.warn("Sync", "Batch sync failed; individual delta syncs will recover", e)
            }
        }

        return repository.getAllSessions()
    }

    // ==================== Real-Time Path (Zero HTTP Blocking) ====================

    suspend fun onRealtimeChatPacket(packet: ChatMessagePacket) {
        val selfId = currentUserIdProvider()
        val cid = packet.conversationId()
        val delivery = if (packet.isGroup) DeliveryMethod.GROUP else DeliveryMethod.SINGLE
        val session = ensureSessionExists(cid, packet.sender, packet.receiver, delivery)
        val seq = packet.seq
        val isSelf = packet.sender == selfId

        // Respect session deleted boundary
        if (session.deletedBoundarySeq > 0L && seq > 0L && seq <= session.deletedBoundarySeq) {
            return
        }

        val snapshot = MessageSnapshot(
            localId = IdGenerator.nextId(),
            msgId = packet.msgId.takeIf { it > 0L },
            ackId = packet.ackId.takeIf { it > 0L && isSelf },
            sessionId = session.id,
            conversationId = cid,
            seq = seq,
            senderId = packet.sender,
            receiverId = packet.receiver,
            senderName = null,
            senderAvatar = null,
            isSelf = isSelf,
            type = packet.messageType,
            deliveryMethod = delivery,
            content = packet.content,
            metadata = packet.contentMetadata,
            timestamp = if (packet.timestamp > 0L) packet.timestamp else clockMs(),
            status = LocalMessageStatus.DELIVERED,
            attempt = 0,
            createdAt = clockMs(),
        )

        // Exact deduplication + immediate persist so UI renders instantly even if preceding holes exist
        val mergedIds = repository.upsertAuthoritativeMessagesAndAdvance(
            conversationId = cid,
            messages = listOf(snapshot),
            newMaxKnownSeq = seq,
        )
        if (isSelf && mergedIds.isNotEmpty()) {
            onOutboxMergedFromHttp(mergedIds.first())
        }

        handleRealtimeSeqCursor(cid, seq)
    }

    suspend fun onRealtimeDeliveredAck(conversationId: String, msgId: Long, seq: Long, timestamp: Long) {
        if (seq <= 0L) return
        val session = repository.getSessionByConversationId(conversationId) ?: return
        repository.updateSessionCursors(
            conversationId = conversationId,
            syncedSeq = session.syncedSeq,
            maxKnownSeq = maxOf(session.maxKnownSeq, seq),
            readSeq = session.readSeq,
        )
        handleRealtimeSeqCursor(conversationId, seq)
    }

    private suspend fun handleRealtimeSeqCursor(conversationId: String, incomingSeq: Long) {
        if (incomingSeq <= 0L) return
        val session = repository.getSessionByConversationId(conversationId) ?: return

        when {
            // Strictly contiguous (including new conversation first message: 0 + 1 == 1)
            incomingSeq == session.syncedSeq + 1L -> {
                val reconciled = computeContiguousSyncedSeq(conversationId, incomingSeq)
                val nextMax = maxOf(session.maxKnownSeq, reconciled)
                repository.updateSessionCursors(
                    conversationId = conversationId,
                    syncedSeq = reconciled,
                    maxKnownSeq = nextMax,
                    readSeq = session.readSeq,
                )
                if (reconciled >= nextMax) {
                    cancelGapDebounce(conversationId)
                }
            }
            // Jump detected (e.g., 100 -> 102 or 0 -> 501): could be transient out-of-order OR permanent hole.
            // Keep syncedSeq unchanged and schedule a short-debounced single-flight verification sync.
            incomingSeq > session.syncedSeq + 1L -> {
                requestGapSync(conversationId, immediate = false)
            }
            // incomingSeq <= session.syncedSeq: late arrival / rescan merge; already deduplicated & persisted above
            else -> Unit
        }
    }

    /**
     * Walks already-persisted local seqs starting from [startSyncedSeq] to advance contiguously
     * (e.g., 102 arrived first, then 101 arrives 5ms later -> advances straight to 102).
     */
    private suspend fun computeContiguousSyncedSeq(conversationId: String, startSyncedSeq: Long): Long {
        var cursor = startSyncedSeq
        val higherSeqs = repository.getSeqsAbove(conversationId, startSyncedSeq)
        for (s in higherSeqs) {
            if (s == cursor + 1L) {
                cursor = s
            } else if (s > cursor + 1L) {
                break
            }
        }
        return cursor
    }

    // ==================== Serialized Per-Conversation Delta Puller (Hole-Tolerant) ====================

    fun requestGapSync(conversationId: String, immediate: Boolean = false) {
        scope.launch {
            if (immediate) {
                cancelGapDebounce(conversationId)
                launchSerializedDeltaSync(conversationId)
            } else {
                syncMutex.withLock {
                    if (conversationId in syncingDelta) {
                        gapSyncPending.add(conversationId)
                        return@withLock
                    }
                    if (gapDebounceJobs[conversationId]?.isActive == true) {
                        return@withLock
                    }
                    gapDebounceJobs[conversationId] = scope.launch {
                        delay(config.gapSyncDebounceMs)
                        launchSerializedDeltaSync(conversationId)
                    }
                }
            }
        }
    }

    /**
     * Public suspending entry point (also handy for deterministic tests).
     */
    suspend fun syncConversationGapNow(conversationId: String) {
        cancelGapDebounce(conversationId)
        val shouldRun = syncMutex.withLock {
            if (conversationId in syncingDelta) {
                gapSyncPending.add(conversationId)
                false
            } else {
                syncingDelta.add(conversationId)
                true
            }
        }
        if (!shouldRun) return
        try {
            runDeltaSyncLoop(conversationId)
        } finally {
            val rerun = syncMutex.withLock {
                syncingDelta.remove(conversationId)
                gapSyncPending.remove(conversationId)
            }
            if (rerun) {
                syncConversationGapNow(conversationId)
            }
        }
    }

    private suspend fun launchSerializedDeltaSync(conversationId: String) {
        val shouldStart = syncMutex.withLock {
            if (conversationId in syncingDelta) {
                gapSyncPending.add(conversationId)
                false
            } else {
                syncingDelta.add(conversationId)
                true
            }
        }
        if (!shouldStart) return

        scope.launch {
            try {
                runDeltaSyncLoop(conversationId)
            } finally {
                val rerun = syncMutex.withLock {
                    syncingDelta.remove(conversationId)
                    gapSyncPending.remove(conversationId)
                }
                if (rerun) {
                    launchSerializedDeltaSync(conversationId)
                }
            }
        }
    }

    private suspend fun runDeltaSyncLoop(conversationId: String) {
        val userId = currentUserIdProvider()
        val pageSize = config.syncPageSize.coerceAtLeast(1)

        while (true) {
            val session = repository.getSessionByConversationId(conversationId) ?: return
            if (session.maxKnownSeq <= session.syncedSeq) return

            // Snapshot target upper watermark BEFORE calling server so concurrent newer pushes aren't swallowed
            val targetSeqSnapshot = session.maxKnownSeq

            // New device first open (syncedSeq == 0): fast-open latest screen via /messages
            if (session.syncedSeq == 0L && session.id > 0L) {
                val fastOpened = fastOpenLatestScreen(userId, session, targetSeqSnapshot)
                if (fastOpened) {
                    val refreshed = repository.getSessionByConversationId(conversationId) ?: return
                    if (refreshed.maxKnownSeq <= refreshed.syncedSeq) return
                    continue
                }
            }

            var cursor = session.syncedSeq
            var fullPagesPulled = 0
            var reachedTail = false

            while (cursor < targetSeqSnapshot) {
                val page = try {
                    apiClient.syncMessages(userId, conversationId, afterSeq = cursor, limit = pageSize)
                } catch (e: Throwable) {
                    logger.warn("Sync", "Delta sync failed for $conversationId at afterSeq=$cursor", e)
                    return
                }

                val mapped = page
                    .filter { (it.seq ?: 0L) > session.deletedBoundarySeq }
                    .map { it.toSnapshot(userId, session.id, session.deliveryMethod) }
                val pageMaxSeq = mapped.maxOfOrNull { it.seq } ?: 0L

                if (page.size < pageSize) {
                    // Tail (or empty page): authoritatively confirms missing seqs in (cursor, targetSeqSnapshot]
                    // are permanent holes -> advance syncedSeq straight across all holes in one step!
                    val advancedSyncedSeq = maxOf(cursor, pageMaxSeq, targetSeqSnapshot)
                    val crossedHoles = advancedSyncedSeq > cursor && mapped.size.toLong() < (advancedSyncedSeq - cursor)

                    val mergedIds = repository.upsertAuthoritativeMessagesAndAdvance(
                        conversationId = conversationId,
                        messages = mapped,
                        newSyncedSeq = advancedSyncedSeq,
                        newMaxKnownSeq = advancedSyncedSeq,
                    )
                    notifyMergedOutbox(mapped, mergedIds)

                    if (crossedHoles) {
                        emitDiagnostic(
                            "holes_crossed",
                            mapOf(
                                "cid" to conversationId,
                                "fromSeq" to cursor.toString(),
                                "toSeq" to advancedSyncedSeq.toString(),
                                "actualCount" to mapped.size.toString(),
                            ),
                        )
                    }
                    reachedTail = true
                    break
                } else {
                    // Full page: strictly advance ONLY to this page's authoritative maxSeq (never skip middle pages!)
                    if (pageMaxSeq <= cursor) {
                        logger.warn("Sync", "No-progress page detected for $conversationId at cursor=$cursor; aborting loop")
                        emitDiagnostic("no_progress_page", mapOf("cid" to conversationId, "cursor" to cursor.toString()))
                        return
                    }
                    val mergedIds = repository.upsertAuthoritativeMessagesAndAdvance(
                        conversationId = conversationId,
                        messages = mapped,
                        newSyncedSeq = pageMaxSeq,
                        newMaxKnownSeq = maxOf(targetSeqSnapshot, pageMaxSeq),
                    )
                    notifyMergedOutbox(mapped, mergedIds)
                    cursor = pageMaxSeq
                    fullPagesPulled++

                    // Large-gap cutoff based on *actual* message pages, NOT sparse seq difference
                    if (fullPagesPulled > config.maxDeltaSyncPagesBeforeCutoff && session.id > 0L) {
                        val latestSession = repository.getSessionByConversationId(conversationId) ?: return
                        fastOpenLatestScreen(userId, latestSession, maxOf(targetSeqSnapshot, latestSession.maxKnownSeq))
                        reachedTail = true
                        break
                    }
                }
            }

            if (!reachedTail) return
            // Check if newer pushes arrived while syncing
            val after = repository.getSessionByConversationId(conversationId) ?: return
            if (after.maxKnownSeq <= after.syncedSeq) return
        }
    }

    private suspend fun fastOpenLatestScreen(
        userId: Long,
        session: SessionSnapshot,
        targetSeqSnapshot: Long,
    ): Boolean {
        val page = try {
            apiClient.fetchMessages(userId, session.id, beforeSeq = null, prevMsgId = null, pageSize = 30)
        } catch (e: Throwable) {
            logger.warn("Sync", "Fast-open latest screen failed for ${session.conversationId}", e)
            return false
        }
        val mapped = page.list
            .filter { (it.seq ?: 0L) > session.deletedBoundarySeq }
            .map { it.toSnapshot(userId, session.id, session.deliveryMethod) }
        val pageMaxSeq = mapped.maxOfOrNull { it.seq } ?: 0L
        val nextSynced = maxOf(session.syncedSeq, pageMaxSeq, targetSeqSnapshot)
        val mergedIds = repository.upsertAuthoritativeMessagesAndAdvance(
            conversationId = session.conversationId,
            messages = mapped,
            newSyncedSeq = nextSynced,
            newMaxKnownSeq = nextSynced,
        )
        notifyMergedOutbox(mapped, mergedIds)
        if (!page.hasNextPage && page.list.size < 30) {
            repository.updateSessionHistoryExhausted(session.conversationId, true)
        }
        return true
    }

    // ==================== Late-Commit Concurrency Rescan ====================

    /**
     * Lightweight rescan of the most recent fixed window (e.g. on session open / reconnect / foreground)
     * to absorb rare messages whose DB transaction committed a few milliseconds after a higher seq.
     * Monotonically preserves syncedSeq (NEVER rolls back!).
     */
    suspend fun rescanRecentWindow(conversationId: String, windowSize: Int = 30) {
        val userId = currentUserIdProvider()
        val session = repository.getSessionByConversationId(conversationId) ?: return
        if (session.id <= 0L) return

        val page = runCatching {
            apiClient.fetchMessages(userId, session.id, beforeSeq = null, prevMsgId = null, pageSize = windowSize)
        }.getOrNull() ?: return

        val mapped = page.list
            .filter { (it.seq ?: 0L) > session.deletedBoundarySeq }
            .map { it.toSnapshot(userId, session.id, session.deliveryMethod) }
        if (mapped.isEmpty()) return

        val pageMaxSeq = mapped.maxOfOrNull { it.seq } ?: 0L
        val mergedIds = repository.upsertAuthoritativeMessagesAndAdvance(
            conversationId = conversationId,
            messages = mapped,
            newSyncedSeq = session.syncedSeq, // strictly non-decreasing
            newMaxKnownSeq = maxOf(session.maxKnownSeq, pageMaxSeq),
        )
        notifyMergedOutbox(mapped, mergedIds)
    }

    /**
     * Triggers lightweight recent-window rescan across the most recently active synced sessions
     * (called after reconnect / authentication and foreground network recovery).
     */
    suspend fun rescanRecentActiveSessions(maxSessions: Int = 10, windowSize: Int = 30) {
        val candidates = repository.getAllSessions()
            .filter { it.id > 0L && it.syncedSeq > 0L }
            .take(maxSessions.coerceAtLeast(1))
        for (session in candidates) {
            runCatching {
                rescanRecentWindow(session.conversationId, windowSize)
            }.onFailure { e ->
                logger.warn("Sync", "Recent-window rescan failed for ${session.conversationId}", e)
            }
        }
    }

    // ==================== Cold/Hot History Pagination & /around ====================

    suspend fun loadOlder(conversationId: String, beforeSeq: Long, limit: Int): MessagePage {
        val local = repository.getOlderMessages(conversationId, beforeSeq, limit)
        if (local.size >= limit) {
            return MessagePage(messages = local, hasMore = true)
        }

        val session = repository.getSessionByConversationId(conversationId)
            ?: return MessagePage(messages = local, hasMore = false)

        if (session.historyExhausted || session.id <= 0L) {
            return MessagePage(messages = local, hasMore = false)
        }

        val userId = currentUserIdProvider()
        val serverBeforeSeq = local.firstOrNull()?.seq ?: beforeSeq
        val remotePage = apiClient.fetchMessages(
            userId = userId,
            sessionId = session.id,
            beforeSeq = serverBeforeSeq,
            prevMsgId = null,
            pageSize = limit,
        )
        val mapped = remotePage.list
            .filter { (it.seq ?: 0L) > session.deletedBoundarySeq }
            .map { it.toSnapshot(userId, session.id, session.deliveryMethod) }

        if (mapped.isNotEmpty()) {
            val mergedIds = repository.upsertAuthoritativeMessagesAndAdvance(
                conversationId = conversationId,
                messages = mapped,
            )
            notifyMergedOutbox(mapped, mergedIds)
        }

        // Hole-tolerant exhaustion: strictly based on server returning fewer rows than requested limit
        val exhausted = !remotePage.hasNextPage && remotePage.list.size < limit
        if (exhausted) {
            repository.updateSessionHistoryExhausted(conversationId, true)
        }

        val combined = repository.getOlderMessages(conversationId, beforeSeq, limit)
        return MessagePage(messages = combined, hasMore = !exhausted)
    }

    suspend fun loadAround(
        conversationId: String,
        targetSeq: Long,
        before: Int = 15,
        after: Int = 15,
    ): AroundPage {
        val session = repository.getSessionByConversationId(conversationId)
            ?: return AroundPage(emptyList(), hasOlder = false, hasNewer = false, targetExists = false, targetSeq = targetSeq)
        val userId = currentUserIdProvider()
        val resp = apiClient.fetchMessagesAround(
            userId = userId,
            sessionId = session.id,
            targetSeq = targetSeq,
            before = before,
            after = after,
        )
        val mapped = resp.messages.map { it.toSnapshot(userId, session.id, session.deliveryMethod) }
        if (mapped.isNotEmpty()) {
            val mergedIds = repository.upsertAuthoritativeMessagesAndAdvance(
                conversationId = conversationId,
                messages = mapped,
                newMaxKnownSeq = mapped.maxOfOrNull { it.seq },
            )
            notifyMergedOutbox(mapped, mergedIds)
        }
        return AroundPage(
            messages = mapped,
            hasOlder = resp.hasOlder,
            hasNewer = resp.hasNewer,
            targetExists = resp.targetExists,
            targetSeq = resp.targetSeq ?: targetSeq,
        )
    }

    // ==================== Read Receipt Debouncing & System Notify ====================

    suspend fun markRead(conversationId: String, requestedReadSeq: Long) {
        val session = repository.getSessionByConversationId(conversationId) ?: return
        // Bound readSeq by syncedSeq so unverified gaps are never marked read prematurely;
        // permanent holes within (0, syncedSeq] are allowed and skipped naturally.
        val effectiveReadSeq = minOf(requestedReadSeq, session.syncedSeq)
        if (effectiveReadSeq <= session.readSeq) return

        repository.updateSessionCursors(
            conversationId = conversationId,
            syncedSeq = session.syncedSeq,
            maxKnownSeq = session.maxKnownSeq,
            readSeq = effectiveReadSeq,
        )
        repository.markMessagesReadUpTo(conversationId, effectiveReadSeq)

        readMutex.withLock {
            pendingReadSeq[conversationId] = maxOf(pendingReadSeq[conversationId] ?: 0L, effectiveReadSeq)
            readDebounceJobs[conversationId]?.cancel()
            readDebounceJobs[conversationId] = scope.launch {
                delay(config.readDebounceMs)
                flushReadReport(conversationId)
            }
        }
    }

    private suspend fun flushReadReport(conversationId: String) {
        val seqToReport = readMutex.withLock { pendingReadSeq.remove(conversationId) } ?: return
        val session = repository.getSessionByConversationId(conversationId) ?: return
        runCatching {
            apiClient.markSessionRead(
                userId = currentUserIdProvider(),
                sessionId = session.id.takeIf { it > 0L },
                conversationId = conversationId,
                readSeq = seqToReport,
            )
        }.onFailure { e ->
            logger.warn("Sync", "Failed to report readSeq=$seqToReport for $conversationId", e)
        }
    }

    suspend fun onSystemNotifyPacket(packet: SystemNotifyPacket) {
        val content = packet.content ?: return
        when (packet.notifyType) {
            SystemNotifyType.SESSION_READ -> {
                val info = runCatching { json.decodeFromString(SessionReadInfo.serializer(), content) }.getOrNull()
                    ?: return
                val cid = info.conversationId
                    ?: info.sessionId?.let { repository.getSessionById(it)?.conversationId }
                    ?: return
                val remoteReadSeq = info.readSeq ?: return
                val session = repository.getSessionByConversationId(cid) ?: return
                val mergedRead = maxOf(session.readSeq, remoteReadSeq)
                if (mergedRead > session.readSeq) {
                    repository.updateSessionCursors(
                        conversationId = cid,
                        syncedSeq = session.syncedSeq,
                        maxKnownSeq = session.maxKnownSeq,
                        readSeq = mergedRead,
                    )
                    repository.markMessagesReadUpTo(cid, mergedRead)
                }
            }
            SystemNotifyType.SESSION_DELETE -> {
                val info = runCatching { json.decodeFromString(SessionDeleteInfo.serializer(), content) }.getOrNull()
                    ?: return
                val session = info.conversationId?.let { repository.getSessionByConversationId(it) }
                    ?: info.sessionId?.let { repository.getSessionById(it) }
                val cid = info.conversationId ?: session?.conversationId ?: return
                val sid = info.sessionId ?: session?.id ?: 0L
                val boundary = info.deletedBoundarySeq ?: session?.maxKnownSeq ?: 0L
                cancelGapDebounce(cid)
                repository.deleteSessionLocally(cid, boundary)
                onTransientEvent(TransientEvent.SessionDeleted(sid, cid))
            }
        }
    }

    suspend fun shutdown() {
        syncMutex.withLock {
            gapDebounceJobs.values.forEach { it.cancel() }
            gapDebounceJobs.clear()
            gapSyncPending.clear()
            syncingDelta.clear()
        }
        readMutex.withLock {
            readDebounceJobs.values.forEach { it.cancel() }
            readDebounceJobs.clear()
            pendingReadSeq.clear()
        }
    }

    // ==================== Internal Helpers ====================

    private suspend fun ensureSessionExists(
        conversationId: String,
        senderId: Long,
        receiverId: Long,
        deliveryMethod: DeliveryMethod,
    ): SessionSnapshot {
        repository.getSessionByConversationId(conversationId)?.let { return it }
        val selfId = currentUserIdProvider()
        val peerId = if (deliveryMethod == DeliveryMethod.GROUP) {
            receiverId
        } else {
            if (senderId == selfId) receiverId else senderId
        }
        val placeholder = SessionSnapshot(
            id = 0L,
            userId = selfId,
            receiverUserId = peerId,
            conversationId = conversationId,
            deliveryMethod = deliveryMethod,
            name = "",
            avatar = null,
            lastMsgType = null,
            lastMsgContent = null,
            lastMsgUserName = null,
            lastMsgTime = clockMs(),
            unreadCount = 0,
            syncedSeq = 0L,
            maxKnownSeq = 0L,
            readSeq = 0L,
            historyExhausted = false,
            isPinned = false,
            isMuted = false,
            deletedBoundarySeq = 0L,
            updatedAt = clockMs(),
        )
        repository.upsertSession(placeholder)
        return placeholder
    }

    private fun resolveConversationId(userId: Long, remote: UserSessionInfo): String? {
        if (!remote.conversationId.isNullOrBlank()) return remote.conversationId
        val peer = remote.receiverUserId ?: return null
        val dm = remote.deliveryMethod ?: DeliveryMethod.SINGLE
        return ConversationIdUtil.of(userId, peer, dm)
    }

    private fun MessageInfo.toSnapshot(
        selfId: Long,
        sessionId: Long,
        defaultDelivery: DeliveryMethod,
    ): MessageSnapshot {
        val sender = senderUserId ?: 0L
        val receiver = receiverUserId ?: 0L
        val dm = deliveryMethod ?: defaultDelivery
        val cid = conversationId ?: ConversationIdUtil.of(sender, receiver, dm)
        val isSelf = sender == selfId
        val ts = sendTime ?: clockMs()
        return MessageSnapshot(
            localId = IdGenerator.nextId(),
            msgId = id,
            ackId = if (isSelf) clientMsgId else null,
            sessionId = sessionId,
            conversationId = cid,
            seq = seq ?: 0L,
            senderId = sender,
            receiverId = receiver,
            senderName = name,
            senderAvatar = avatar,
            isSelf = isSelf,
            type = type?.let { MessageType.findByValue(it) } ?: MessageType.TEXT,
            deliveryMethod = dm,
            content = content,
            metadata = contentMetadata,
            timestamp = ts,
            status = LocalMessageStatus.DELIVERED,
            attempt = 0,
            createdAt = ts,
        )
    }

    private suspend fun notifyMergedOutbox(messages: List<MessageSnapshot>, mergedLocalIds: List<Long>) {
        for (i in messages.indices) {
            if (messages[i].isSelf && i < mergedLocalIds.size) {
                onOutboxMergedFromHttp(mergedLocalIds[i])
            }
        }
    }

    private suspend fun cancelGapDebounce(conversationId: String) {
        syncMutex.withLock {
            gapDebounceJobs.remove(conversationId)?.cancel()
        }
    }

    private suspend fun emitDiagnostic(name: String, attrs: Map<String, String>) {
        onTransientEvent(
            TransientEvent.Diagnostic(
                DiagnosticEvent(category = "sync", name = name, attributes = attrs, timestampMs = clockMs()),
            ),
        )
    }
}
