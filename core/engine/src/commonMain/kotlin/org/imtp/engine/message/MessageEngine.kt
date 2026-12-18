package org.imtp.engine.message

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.imtp.engine.DiagnosticEvent
import org.imtp.engine.ImtpConfig
import org.imtp.engine.ImtpLogger
import org.imtp.engine.LocalMessageStatus
import org.imtp.engine.MessageSnapshot
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.TransientEvent
import org.imtp.engine.platformCurrentTimeMillis
import org.imtp.engine.storage.ChatRepository
import org.imtp.engine.util.IdGenerator
import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageState
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.packet.ChatMessagePacket
import org.imtp.protocol.packet.ImtpPacket
import org.imtp.protocol.packet.MessageStateResponse

/**
 * Outbox & Tiered ACK Retry Engine:
 * - Stable localId, immutable ackId (client_msg_id) reused across auto-retry, reconnect resend, and manual resend
 * - Tiered timeout ladder: 4s -> 6s -> 8s (3 attempts total, 18s window) with per-entry generation guard
 * - Disconnected buffering + ordered resend immediately upon reconnect (Online)
 * - Explicit server FAILED cancels timers immediately without blind retry
 * - Late ACK & HTTP-first merge cancels timers; terminal DELIVERED/READ is irreversible
 */
class MessageEngine(
    private val scope: CoroutineScope,
    private val config: ImtpConfig,
    private val repository: ChatRepository,
    private val currentUserIdProvider: () -> Long,
    private val isOnline: () -> Boolean,
    private val sendPacket: suspend (ImtpPacket) -> Boolean,
    private val triggerReconnect: () -> Unit,
    private val onDeliveredAck: suspend (conversationId: String, msgId: Long, seq: Long, timestamp: Long) -> Unit,
    private val onTransientEvent: suspend (TransientEvent) -> Unit = {},
    private val clockMs: () -> Long = { platformCurrentTimeMillis() },
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    private data class InflightEntry(
        val localId: Long,
        val ackId: Long,
        val conversationId: String,
        val generation: Long,
        val attemptIndex: Int, // 0, 1, 2
        val firstSentAtMs: Long,
        val timerJob: Job?,
    )

    private val mutex = Mutex()
    private val inflightByLocalId = mutableMapOf<Long, InflightEntry>()
    private val localIdByAckId = mutableMapOf<Long, Long>()
    private var generationCounter = 0L

    private val retryLadderMs: List<Long>
        get() = config.ackRetryTimeoutsMs.ifEmpty { listOf(4_000L, 6_000L, 8_000L) }

    suspend fun enqueueAndSend(
        conversationId: String,
        sessionId: Long,
        receiverId: Long,
        deliveryMethod: DeliveryMethod,
        type: MessageType,
        content: String?,
        metadata: MessageMetadata?,
        initialStatus: LocalMessageStatus = LocalMessageStatus.QUEUED,
    ): Long {
        val now = clockMs()
        val localId = IdGenerator.nextId()
        val ackId = IdGenerator.nextId()
        val selfId = currentUserIdProvider()

        val snapshot = MessageSnapshot(
            localId = localId,
            msgId = null,
            ackId = ackId,
            sessionId = sessionId,
            conversationId = conversationId,
            seq = 0L,
            senderId = selfId,
            receiverId = receiverId,
            senderName = null,
            senderAvatar = null,
            isSelf = true,
            type = type,
            deliveryMethod = deliveryMethod,
            content = content,
            metadata = metadata,
            timestamp = now,
            status = initialStatus,
            attempt = 0,
            createdAt = now,
        )
        repository.insertLocalMessage(snapshot)

        if (initialStatus == LocalMessageStatus.QUEUED) {
            dispatchMessage(snapshot, attemptIndex = 0, firstSentAtMs = now)
        }
        return localId
    }

    /**
     * Called once attachments finish uploading and payload/metadata have been populated.
     */
    suspend fun markUploadsCompleteAndSend(
        localId: Long,
        content: String?,
        metadata: MessageMetadata?,
    ) {
        repository.updateMessagePayloadAndQueue(localId, content, metadata, LocalMessageStatus.QUEUED)
        val msg = repository.getMessageByLocalId(localId) ?: return
        dispatchMessage(msg, attemptIndex = 0, firstSentAtMs = clockMs())
    }

    /**
     * Manual resend for FAILED (or stalled) messages: strictly reuses original ackId!
     */
    suspend fun resend(localId: Long) {
        val msg = repository.getMessageByLocalId(localId) ?: return
        if (msg.status == LocalMessageStatus.DELIVERED || msg.status == LocalMessageStatus.READ) {
            return
        }
        cancelTimerInternal(localId)
        dispatchMessage(msg, attemptIndex = 0, firstSentAtMs = clockMs())
    }

    suspend fun cancel(localId: Long) {
        cancelTimerInternal(localId)
        repository.updateMessageStatus(localId, LocalMessageStatus.CANCELLED, attempt = 0)
    }

    /**
     * Called when connection reaches Online: resends all pending QUEUED/IN_FLIGHT messages
     * in createdAt order reusing their original ackId, refreshing timeout timers.
     */
    suspend fun onConnectionOnline() {
        val pending = repository.getPendingOutboxMessages()
        if (pending.isEmpty()) return
        logger.info("Message", "Resending ${pending.size} pending outbox message(s) after reconnect")
        for (msg in pending) {
            val currentAttempt = mutex.withLock { inflightByLocalId[msg.localId]?.attemptIndex ?: 0 }
                .coerceIn(0, retryLadderMs.lastIndex)
            dispatchMessage(msg, attemptIndex = currentAttempt, firstSentAtMs = clockMs())
        }
    }

    /**
     * Handles server MessageStateResponse (DELIVERED / READ / FAILED).
     */
    suspend fun onMessageStateResponse(response: MessageStateResponse) {
        val selfId = currentUserIdProvider()
        val ackId = response.ackId

        val localId = mutex.withLock { localIdByAckId[ackId] }
            ?: repository.getMessageBySenderAndAckId(selfId, ackId)?.localId

        when (response.state) {
            MessageState.DELIVERED -> {
                val entry = if (localId != null) cancelTimerInternal(localId) else null
                val updated = repository.markOutboxDelivered(
                    senderId = selfId,
                    ackId = ackId,
                    msgId = response.msgId,
                    seq = response.seq,
                    timestamp = clockMs(),
                )
                if (entry != null) {
                    emitDiagnostic(
                        "ack_delivered",
                        mapOf(
                            "ackId" to ackId.toString(),
                            "attempts" to (entry.attemptIndex + 1).toString(),
                            "latencyMs" to (clockMs() - entry.firstSentAtMs).toString(),
                        ),
                    )
                }
                if (updated != null && response.seq > 0L) {
                    onDeliveredAck(updated.conversationId, response.msgId, response.seq, updated.timestamp)
                }
            }
            MessageState.READ -> {
                if (localId != null) {
                    cancelTimerInternal(localId)
                    repository.updateMessageStatus(localId, LocalMessageStatus.READ, attempt = 0)
                }
            }
            MessageState.FAILED -> {
                // Explicit server rejection: cancel timer immediately, do NOT blindly retry
                if (localId != null) {
                    cancelTimerInternal(localId)
                    repository.updateMessageStatus(localId, LocalMessageStatus.FAILED, attempt = retryLadderMs.size)
                }
                emitDiagnostic("ack_failed_explicit", mapOf("ackId" to ackId.toString()))
            }
        }
    }

    /**
     * Called by SyncEngine when an HTTP sync or inbound push merges a self-sent message by clientMsgId.
     */
    suspend fun onMergedFromAuthoritativeSource(localId: Long) {
        cancelTimerInternal(localId)
    }

    suspend fun shutdown() {
        val jobs = mutex.withLock {
            val all = inflightByLocalId.values.mapNotNull { it.timerJob }
            inflightByLocalId.clear()
            localIdByAckId.clear()
            all
        }
        jobs.forEach { it.cancel() }
    }

    private suspend fun dispatchMessage(
        msg: MessageSnapshot,
        attemptIndex: Int,
        firstSentAtMs: Long,
    ) {
        val ackId = msg.ackId ?: return
        val timeoutMs = retryLadderMs[attemptIndex.coerceIn(0, retryLadderMs.lastIndex)]
        val nextRetryAt = clockMs() + timeoutMs

        val updated = repository.updateMessageStatus(
            localId = msg.localId,
            status = LocalMessageStatus.IN_FLIGHT,
            attempt = attemptIndex + 1,
            nextRetryAt = nextRetryAt,
        )
        if (!updated) return // Already DELIVERED/READ

        val currentJob = currentCoroutineContext()[Job]
        val gen = mutex.withLock {
            val oldTimer = inflightByLocalId[msg.localId]?.timerJob
            if (oldTimer != null && oldTimer !== currentJob) {
                oldTimer.cancel()
            }
            val nextGen = ++generationCounter
            localIdByAckId[ackId] = msg.localId
            nextGen
        }

        if (!isOnline()) {
            // Disconnected buffering: keep IN_FLIGHT, wake connection immediately, don't fail prematurely
            mutex.withLock {
                inflightByLocalId[msg.localId] = InflightEntry(
                    localId = msg.localId,
                    ackId = ackId,
                    conversationId = msg.conversationId,
                    generation = gen,
                    attemptIndex = attemptIndex,
                    firstSentAtMs = firstSentAtMs,
                    timerJob = null,
                )
            }
            triggerReconnect()
            return
        }

        val packet = ChatMessagePacket(
            messageType = msg.type,
            content = msg.content,
            contentMetadata = msg.metadata,
            sender = msg.senderId,
            receiver = msg.receiverId,
            ackId = ackId,
            groupFlag = msg.deliveryMethod == DeliveryMethod.GROUP,
            msgId = 0L,
            seq = 0L,
            timestamp = msg.timestamp,
        )

        val sent = sendPacket(packet)
        if (!sent) {
            mutex.withLock {
                inflightByLocalId[msg.localId] = InflightEntry(
                    localId = msg.localId,
                    ackId = ackId,
                    conversationId = msg.conversationId,
                    generation = gen,
                    attemptIndex = attemptIndex,
                    firstSentAtMs = firstSentAtMs,
                    timerJob = null,
                )
            }
            triggerReconnect()
            return
        }

        val timerJob = scope.launch {
            delay(timeoutMs)
            onRetryTimeout(msg.localId, gen, attemptIndex, firstSentAtMs)
        }
        mutex.withLock {
            // Only store timer if this generation is still current
            val existing = inflightByLocalId[msg.localId]
            if (existing == null || existing.generation <= gen) {
                inflightByLocalId[msg.localId] = InflightEntry(
                    localId = msg.localId,
                    ackId = ackId,
                    conversationId = msg.conversationId,
                    generation = gen,
                    attemptIndex = attemptIndex,
                    firstSentAtMs = firstSentAtMs,
                    timerJob = timerJob,
                )
            } else {
                timerJob.cancel()
            }
        }
    }

    private suspend fun onRetryTimeout(
        localId: Long,
        expectedGen: Long,
        attemptIndex: Int,
        firstSentAtMs: Long,
    ) {
        val isCurrent = mutex.withLock {
            val entry = inflightByLocalId[localId]
            entry != null && entry.generation == expectedGen
        }
        if (!isCurrent) return

        val latest = repository.getMessageByLocalId(localId) ?: run {
            cancelTimerInternal(localId)
            return
        }
        if (latest.status == LocalMessageStatus.DELIVERED || latest.status == LocalMessageStatus.READ) {
            cancelTimerInternal(localId)
            return
        }

        val nextAttempt = attemptIndex + 1
        if (nextAttempt < retryLadderMs.size) {
            logger.info("Message", "ACK timeout for localId=$localId (attempt=$nextAttempt), retrying with same ackId=${latest.ackId}")
            emitDiagnostic("ack_retry", mapOf("localId" to localId.toString(), "attempt" to nextAttempt.toString()))
            dispatchMessage(latest, attemptIndex = nextAttempt, firstSentAtMs = firstSentAtMs)
        } else {
            cancelTimerInternal(localId)
            repository.updateMessageStatus(localId, LocalMessageStatus.FAILED, attempt = retryLadderMs.size)
            logger.warn("Message", "Message localId=$localId timed out after ${retryLadderMs.size} attempts -> FAILED")
            emitDiagnostic("ack_timeout_failed", mapOf("localId" to localId.toString()))
        }
    }

    private suspend fun cancelTimerInternal(localId: Long): InflightEntry? {
        val currentJob = currentCoroutineContext()[Job]
        return mutex.withLock {
            val removed = inflightByLocalId.remove(localId)
            if (removed != null) {
                localIdByAckId.remove(removed.ackId)
                if (removed.timerJob !== currentJob) {
                    removed.timerJob?.cancel()
                }
            }
            removed
        }
    }

    private suspend fun emitDiagnostic(name: String, attrs: Map<String, String>) {
        onTransientEvent(
            TransientEvent.Diagnostic(
                DiagnosticEvent(category = "message", name = name, attributes = attrs, timestampMs = clockMs()),
            ),
        )
    }
}
