package org.imtp.engine.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.imtp.engine.ActiveCallSignal
import org.imtp.engine.CallPhase
import org.imtp.engine.CallService
import org.imtp.engine.CallState
import org.imtp.engine.ImtpLogger
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.platformCurrentTimeMillis
import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.enums.CallStatus
import org.imtp.protocol.enums.SignalingType
import org.imtp.protocol.packet.SignalingPacket
import org.imtp.protocol.util.ConversationIdUtil

/**
 * Audio/Video Call State Machine & Signaling Coordinator:
 * - Phases: IDLE -> OUTGOING_RINGING -> INCOMING_RINGING -> CONNECTING -> IN_CALL -> ENDED
 * - Single active conversation lock: incoming PRE_OFFER from a third party while busy auto-replies BUSY
 * - Cross-conversation isolation: ignores OFFER/ANSWER/CANDIDATE/BUSY/CLOSE from non-active conversations
 * - Automatic ring timeout cancellation & call record message generation upon hangup
 */
class CallStateMachine(
    private val scope: CoroutineScope,
    private val currentUserIdProvider: () -> Long,
    private val sendSignaling: suspend (SignalingPacket) -> Boolean,
    private val onPersistCallRecord: suspend (conversationId: String, isVideo: Boolean, content: String, metadata: MessageMetadata) -> Unit,
    private val ringTimeoutMs: Long = 45_000L,
    private val clockMs: () -> Long = { platformCurrentTimeMillis() },
    private val logger: ImtpLogger = NoopImtpLogger,
) : CallService {

    private val mutex = Mutex()
    private val _callState = MutableStateFlow(CallState())
    override val callState: StateFlow<CallState> = _callState.asStateFlow()

    private val _signalingEvents = MutableSharedFlow<ActiveCallSignal>(extraBufferCapacity = 128)
    override val signalingEvents: SharedFlow<ActiveCallSignal> = _signalingEvents.asSharedFlow()

    private var ringTimeoutJob: Job? = null

    override suspend fun startOutgoing(conversationId: String, peerId: Long, isVideo: Boolean): Boolean {
        val started = mutex.withLock {
            if (_callState.value.phase != CallPhase.IDLE && _callState.value.phase != CallPhase.ENDED) {
                return false
            }
            val now = clockMs()
            _callState.value = CallState(
                phase = CallPhase.OUTGOING_RINGING,
                conversationId = conversationId,
                peerId = peerId,
                isVideo = isVideo,
                isOutgoing = true,
                startedAtMs = now,
            )
            scheduleRingTimeoutLocked(conversationId)
            true
        }
        if (!started) return false

        val packet = SignalingPacket(
            signalingType = SignalingType.PRE_OFFER,
            content = if (isVideo) "VIDEO" else "VOICE",
            sender = currentUserIdProvider(),
            receiver = peerId,
            groupFlag = ConversationIdUtil.isGroup(conversationId),
        )
        sendSignaling(packet)
        return true
    }

    override suspend fun accept() {
        mutex.withLock {
            val s = _callState.value
            if (s.phase != CallPhase.INCOMING_RINGING) return
            ringTimeoutJob?.cancel()
            ringTimeoutJob = null
            _callState.value = s.copy(phase = CallPhase.CONNECTING)
        }
    }

    override suspend fun reject() {
        val snapshot = mutex.withLock {
            val s = _callState.value
            if (s.phase != CallPhase.INCOMING_RINGING) return
            ringTimeoutJob?.cancel()
            ringTimeoutJob = null
            _callState.value = CallState(phase = CallPhase.IDLE, endReason = "rejected")
            s
        }
        sendCloseFor(snapshot)
    }

    override suspend fun hangUp(sendClose: Boolean) {
        val snapshot = mutex.withLock {
            val s = _callState.value
            if (s.phase == CallPhase.IDLE) return
            ringTimeoutJob?.cancel()
            ringTimeoutJob = null
            _callState.value = CallState(phase = CallPhase.IDLE, endReason = "hangup")
            s
        }
        if (sendClose) {
            sendCloseFor(snapshot)
        }
        if (snapshot.isOutgoing) {
            emitCallRecord(snapshot, explicitStatus = null)
        }
    }

    override suspend fun sendOffer(sdp: String) {
        sendActiveSignal(SignalingType.OFFER, sdp, transitionToConnecting = true)
    }

    override suspend fun sendAnswer(sdp: String) {
        val s = mutex.withLock {
            val cur = _callState.value
            if (cur.phase == CallPhase.IDLE) return
            _callState.value = cur.copy(
                phase = CallPhase.IN_CALL,
                connectedAtMs = cur.connectedAtMs ?: clockMs(),
            )
            cur
        }
        sendPacketFor(s, SignalingType.ANSWER, sdp)
    }

    override suspend fun sendCandidate(candidateJson: String) {
        sendActiveSignal(SignalingType.CANDIDATE, candidateJson, transitionToConnecting = false)
    }

    suspend fun onIncomingSignaling(packet: SignalingPacket) {
        val cid = ConversationIdUtil.of(packet.sender, packet.receiver, packet.isGroup)
        val type = packet.signalingType

        if (type == SignalingType.PRE_OFFER) {
            var shouldReplyBusy = false
            mutex.withLock {
                val cur = _callState.value
                if (cur.phase != CallPhase.IDLE && cur.phase != CallPhase.ENDED) {
                    if (cur.conversationId != cid) {
                        shouldReplyBusy = true
                    }
                    return@withLock
                }
                val isVideo = packet.content.equals("VIDEO", ignoreCase = true)
                _callState.value = CallState(
                    phase = CallPhase.INCOMING_RINGING,
                    conversationId = cid,
                    peerId = packet.sender,
                    isVideo = isVideo,
                    isOutgoing = false,
                    startedAtMs = clockMs(),
                )
                scheduleRingTimeoutLocked(cid)
            }
            if (shouldReplyBusy) {
                logger.info("Call", "Auto-replying BUSY to third-party PRE_OFFER from $cid")
                sendSignaling(
                    SignalingPacket(
                        signalingType = SignalingType.BUSY,
                        content = null,
                        sender = currentUserIdProvider(),
                        receiver = packet.sender,
                        groupFlag = packet.isGroup,
                    ),
                )
            } else {
                _signalingEvents.emit(ActiveCallSignal(cid, packet.sender, type, packet.content))
            }
            return
        }

        // Strict cross-conversation isolation: ignore signals from non-active conversations
        var endedSnapshot: CallState? = null
        var recordStatus: CallStatus? = null
        val accepted = mutex.withLock {
            val cur = _callState.value
            if (cur.phase == CallPhase.IDLE || cur.conversationId != cid) {
                logger.debug("Call", "Ignored $type for non-active conversation $cid")
                return@withLock false
            }
            when (type) {
                SignalingType.OFFER -> {
                    ringTimeoutJob?.cancel()
                    ringTimeoutJob = null
                    _callState.value = cur.copy(phase = CallPhase.CONNECTING)
                }
                SignalingType.ANSWER -> {
                    ringTimeoutJob?.cancel()
                    ringTimeoutJob = null
                    _callState.value = cur.copy(
                        phase = CallPhase.IN_CALL,
                        connectedAtMs = cur.connectedAtMs ?: clockMs(),
                    )
                }
                SignalingType.CANDIDATE -> Unit
                SignalingType.BUSY -> {
                    ringTimeoutJob?.cancel()
                    ringTimeoutJob = null
                    endedSnapshot = cur
                    recordStatus = CallStatus.REFUSED
                    _callState.value = CallState(phase = CallPhase.IDLE, endReason = "busy")
                }
                SignalingType.CLOSE -> {
                    ringTimeoutJob?.cancel()
                    ringTimeoutJob = null
                    endedSnapshot = cur
                    recordStatus = if (cur.connectedAtMs != null) CallStatus.COMPLETED else CallStatus.REFUSED
                    _callState.value = CallState(phase = CallPhase.IDLE, endReason = "remote_closed")
                }
                SignalingType.PRE_OFFER -> Unit
            }
            true
        }

        if (accepted) {
            _signalingEvents.emit(ActiveCallSignal(cid, packet.sender, type, packet.content))
            val ended = endedSnapshot
            if (ended != null && ended.isOutgoing) {
                emitCallRecord(ended, explicitStatus = recordStatus)
            }
        }
    }

    suspend fun shutdown() {
        hangUp(sendClose = false)
    }

    private fun scheduleRingTimeoutLocked(expectedCid: String) {
        ringTimeoutJob?.cancel()
        ringTimeoutJob = scope.launch {
            delay(ringTimeoutMs)
            val timedOut = mutex.withLock {
                val cur = _callState.value
                if (cur.conversationId == expectedCid &&
                    (cur.phase == CallPhase.OUTGOING_RINGING || cur.phase == CallPhase.INCOMING_RINGING)
                ) {
                    _callState.value = CallState(phase = CallPhase.IDLE, endReason = "timeout")
                    cur
                } else {
                    null
                }
            }
            if (timedOut != null) {
                sendCloseFor(timedOut)
                if (timedOut.isOutgoing) {
                    emitCallRecord(timedOut, explicitStatus = CallStatus.CANCELLED)
                }
            }
        }
    }

    private suspend fun sendActiveSignal(type: SignalingType, content: String?, transitionToConnecting: Boolean) {
        val s = mutex.withLock {
            val cur = _callState.value
            if (cur.phase == CallPhase.IDLE) return
            if (transitionToConnecting) {
                _callState.value = cur.copy(phase = CallPhase.CONNECTING)
            }
            cur
        }
        sendPacketFor(s, type, content)
    }

    private suspend fun sendCloseFor(state: CallState) {
        sendPacketFor(state, SignalingType.CLOSE, null)
    }

    private suspend fun sendPacketFor(state: CallState, type: SignalingType, content: String?) {
        val cid = state.conversationId ?: return
        val peer = state.peerId ?: return
        sendSignaling(
            SignalingPacket(
                signalingType = type,
                content = content,
                sender = currentUserIdProvider(),
                receiver = peer,
                groupFlag = ConversationIdUtil.isGroup(cid),
            ),
        )
    }

    private suspend fun emitCallRecord(state: CallState, explicitStatus: CallStatus?) {
        val cid = state.conversationId ?: return
        val connectedAt = state.connectedAtMs
        val durationSec = if (connectedAt != null) ((clockMs() - connectedAt) / 1000L).coerceAtLeast(1L) else 0L
        val status = explicitStatus ?: if (connectedAt != null) CallStatus.COMPLETED else CallStatus.CANCELLED
        val desc = when (status) {
            CallStatus.COMPLETED -> formatDuration(durationSec)
            CallStatus.REFUSED -> "对方已拒绝"
            CallStatus.CANCELLED -> "已取消"
            CallStatus.INTERRUPTED -> "通话中断"
        }
        val metadata = MessageMetadata(
            duration = durationSec,
            durationDesc = desc,
            callStatus = status,
        )
        runCatching {
            onPersistCallRecord(cid, state.isVideo, desc, metadata)
        }
    }

    private fun formatDuration(seconds: Long): String {
        val m = seconds / 60
        val s = seconds % 60
        val mm = if (m < 10) "0$m" else "$m"
        val ss = if (s < 10) "0$s" else "$s"
        return "$mm:$ss"
    }
}
