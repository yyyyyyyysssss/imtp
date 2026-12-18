package org.imtp.engine.connection

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.imtp.engine.ConnectionState
import org.imtp.engine.DiagnosticEvent
import org.imtp.engine.ImtpConfig
import org.imtp.engine.ImtpLogger
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.TransientEvent
import org.imtp.engine.TransportMode
import org.imtp.engine.auth.AuthSessionManager
import org.imtp.engine.auth.TokenRefreshResult
import org.imtp.engine.platformCurrentTimeMillis
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.packet.AuthenticationRequest
import org.imtp.protocol.packet.AuthenticationResponse
import org.imtp.protocol.packet.HeartbeatPingPacket
import org.imtp.protocol.packet.HeartbeatPongPacket
import org.imtp.protocol.packet.ImtpPacket
import kotlin.concurrent.Volatile
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Connection state machine with:
 * - Single-flight connect / reconnect (at most 1 active connect/backoff job)
 * - connectionEpoch & accountEpoch isolation (stale channel closures never kill newer connections)
 * - Exponential backoff 1s -> 2s -> 4s -> 8s -> 16s -> 30s with +-25% jitter (min 500ms)
 * - Backoff counter reset ONLY after Online (AUTHORIZATION_RES(true))
 * - Heartbeat: 45s write-idle PING, 90s read-idle dead-link detection, instant PONG on PING
 * - Single-flight token refresh on AUTHORIZATION_RES(false)
 */
class ConnectionManager(
    private val scope: CoroutineScope,
    private val config: ImtpConfig,
    private val authManager: AuthSessionManager,
    private val endpointProvider: EndpointProvider,
    private val transportFactory: ImtpTransportFactory,
    private val tokenRefresher: suspend (refreshToken: String) -> TokenRefreshResult,
    private val onAuthenticated: suspend (UserInfo?) -> Unit = {},
    private val onPacket: suspend (ImtpPacket) -> Unit = {},
    private val onTransientEvent: suspend (TransientEvent) -> Unit = {},
    private val clockMs: () -> Long = { platformCurrentTimeMillis() },
    private val random: Random = Random.Default,
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    private val stateMutex = Mutex()
    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Stopped)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _inboundPackets = MutableSharedFlow<ImtpPacket>(extraBufferCapacity = 256)
    val inboundPackets: SharedFlow<ImtpPacket> = _inboundPackets.asSharedFlow()

    @Volatile
    private var accountEpoch: Long = 0L

    @Volatile
    private var connectionEpoch: Long = 0L

    @Volatile
    private var stopped: Boolean = true

    private var activeTransport: ImtpTransport? = null
    private var transportCollectorJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var connecting: Boolean = false
    private var backoffAttempt: Int = 0
    private var consecutiveTcpFailures: Int = 0
    private var consecutiveProtocolErrors: Int = 0

    @Volatile
    private var lastReadAtMs: Long = 0L

    @Volatile
    private var lastWriteAtMs: Long = 0L

    private var authDeferred: CompletableDeferred<AuthenticationResponse>? = null

    suspend fun start() {
        stateMutex.withLock {
            accountEpoch++
            stopped = false
            backoffAttempt = 0
            consecutiveProtocolErrors = 0
            consecutiveTcpFailures = 0
        }
        triggerConnect(resetBackoff = true, reason = "start")
    }

    suspend fun stop() {
        val transportToClose: ImtpTransport?
        stateMutex.withLock {
            stopped = true
            accountEpoch++
            connectionEpoch++
            connecting = false
            reconnectJob?.cancel()
            reconnectJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            transportCollectorJob?.cancel()
            transportCollectorJob = null
            authDeferred?.cancel()
            authDeferred = null
            transportToClose = activeTransport
            activeTransport = null
            _connectionState.value = ConnectionState.Stopped
        }
        transportToClose?.close("stop")
    }

    fun reconnectNow(reason: String = "manual") {
        scope.launch {
            if (stopped) return@launch
            triggerConnect(resetBackoff = true, reason = reason)
        }
    }

    fun onNetworkAvailable() {
        reconnectNow("network_available")
    }

    fun isOnline(): Boolean = _connectionState.value is ConnectionState.Online

    suspend fun send(packet: ImtpPacket): Boolean {
        val transport = stateMutex.withLock {
            if (_connectionState.value !is ConnectionState.Online) null else activeTransport
        } ?: return false
        return try {
            transport.send(packet)
            lastWriteAtMs = clockMs()
            true
        } catch (e: Throwable) {
            logger.warn("Conn", "Send failed, scheduling reconnect", e)
            handleConnectionLost(connectionEpoch, "send failed: ${e.message}")
            false
        }
    }

    private suspend fun triggerConnect(resetBackoff: Boolean, reason: String) {
        val myAccountEpoch: Long
        val myConnEpoch: Long
        val oldTransport: ImtpTransport?
        stateMutex.withLock {
            if (stopped) return
            if (resetBackoff) {
                backoffAttempt = 0
                consecutiveProtocolErrors = 0
                reconnectJob?.cancel()
                reconnectJob = null
            }
            if (connecting && !resetBackoff) return
            connecting = true
            myAccountEpoch = accountEpoch
            connectionEpoch++
            myConnEpoch = connectionEpoch
            oldTransport = activeTransport
            activeTransport = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            transportCollectorJob?.cancel()
            transportCollectorJob = null
            authDeferred?.cancel()
            authDeferred = null
        }
        oldTransport?.close("superseded:$reason")

        scope.launch {
            performConnectAttempt(myAccountEpoch, myConnEpoch)
        }
    }

    private suspend fun performConnectAttempt(myAccountEpoch: Long, myConnEpoch: Long) {
        if (!isCurrentEpoch(myAccountEpoch, myConnEpoch)) return

        val endpoint = endpointProvider.nextEndpoint()
        val preferWs = config.transportMode == TransportMode.TCP_WITH_WS_FALLBACK &&
            consecutiveTcpFailures >= 2 &&
            !config.wsUrl.isNullOrBlank()
        val accessToken = authManager.accessToken()
        if (accessToken.isNullOrBlank()) {
            enterLoginRequired(myAccountEpoch, myConnEpoch, "Missing access token")
            return
        }

        val attemptNum = backoffAttempt + 1
        val transport = transportFactory.create(endpoint, preferWs, accessToken)
        setStateIfCurrent(myAccountEpoch, myConnEpoch, ConnectionState.Connecting(transport.endpointLabel, attemptNum))

        // Attach event collector BEFORE connect() so no early packet (e.g., fast auth response) can ever be missed
        val pendingAuth = if (transport.requiresProtocolAuth) CompletableDeferred<AuthenticationResponse>() else null
        val collectorReady = CompletableDeferred<Unit>()
        stateMutex.withLock {
            if (!isCurrentEpochLocked(myAccountEpoch, myConnEpoch)) {
                return
            }
            activeTransport = transport
            authDeferred = pendingAuth
            lastReadAtMs = clockMs()
            lastWriteAtMs = clockMs()
            transportCollectorJob = scope.launch {
                collectTransportEvents(myAccountEpoch, myConnEpoch, transport, collectorReady)
            }
        }
        collectorReady.await()

        val connectStartMs = clockMs()
        try {
            transport.connect(config.connectTimeoutMs)
        } catch (e: Throwable) {
            stateMutex.withLock {
                if (activeTransport === transport) {
                    activeTransport = null
                    transportCollectorJob?.cancel()
                    transportCollectorJob = null
                    authDeferred = null
                }
            }
            endpointProvider.markFailed(endpoint)
            if (!preferWs) consecutiveTcpFailures++
            logger.warn("Conn", "Connect to ${transport.endpointLabel} failed: ${e.message}")
            scheduleBackoff(myAccountEpoch, myConnEpoch, "connect failed: ${e.message ?: e::class.simpleName}")
            return
        }

        if (!isCurrentEpoch(myAccountEpoch, myConnEpoch)) {
            transport.close("stale after connect")
            return
        }

        var authenticatedUser: UserInfo? = null
        if (transport.requiresProtocolAuth && pendingAuth != null) {
            setStateIfCurrent(myAccountEpoch, myConnEpoch, ConnectionState.Authenticating(transport.endpointLabel))
            try {
                transport.send(AuthenticationRequest(token = accessToken))
                lastWriteAtMs = clockMs()
            } catch (e: Throwable) {
                transport.close("auth send error")
                scheduleBackoff(myAccountEpoch, myConnEpoch, "auth send failed: ${e.message}")
                return
            }

            val authResponse = withTimeoutOrNull(config.authTimeoutMs) {
                pendingAuth.await()
            }
            if (!isCurrentEpoch(myAccountEpoch, myConnEpoch)) {
                transport.close("stale after auth")
                return
            }
            if (authResponse == null) {
                transport.close("auth timeout")
                scheduleBackoff(myAccountEpoch, myConnEpoch, "auth timeout")
                return
            }
            if (!authResponse.authenticated) {
                transport.close("auth rejected")
                when (val refresh = authManager.refreshSingleFlight(accessToken, tokenRefresher)) {
                    is TokenRefreshResult.Refreshed -> {
                        logger.info("Conn", "TCP auth rejected; token refreshed, reconnecting immediately")
                        stateMutex.withLock { connecting = false }
                        triggerConnect(resetBackoff = false, reason = "token_refreshed")
                    }
                    is TokenRefreshResult.AuthInvalid -> {
                        enterLoginRequired(myAccountEpoch, myConnEpoch, refresh.reason)
                    }
                    is TokenRefreshResult.TransientError -> {
                        scheduleBackoff(myAccountEpoch, myConnEpoch, "refresh transient error: ${refresh.reason}")
                    }
                }
                return
            }
            authenticatedUser = authResponse.userInfo
        }

        // Authentication succeeded -> Online! ONLY here do we reset backoffAttempt = 0
        val onlineAt = clockMs()
        stateMutex.withLock {
            if (!isCurrentEpochLocked(myAccountEpoch, myConnEpoch)) {
                transport.close("stale before online")
                return
            }
            connecting = false
            backoffAttempt = 0
            consecutiveTcpFailures = 0
            consecutiveProtocolErrors = 0
            _connectionState.value = ConnectionState.Online(transport.endpointLabel, onlineAt)
            heartbeatJob?.cancel()
            heartbeatJob = scope.launch { runHeartbeatLoop(myAccountEpoch, myConnEpoch, transport) }
        }
        endpointProvider.resetFailures()
        emitDiagnostic(
            category = "connection",
            name = "online",
            attributes = mapOf(
                "endpoint" to transport.endpointLabel,
                "elapsedMs" to (onlineAt - connectStartMs).toString(),
            ),
        )
        onAuthenticated(authenticatedUser)
    }

    private suspend fun collectTransportEvents(
        myAccountEpoch: Long,
        myConnEpoch: Long,
        transport: ImtpTransport,
        collectorReady: CompletableDeferred<Unit>,
    ) {
        transport.events
            .onSubscription { collectorReady.complete(Unit) }
            .collect { event ->
            if (!isCurrentEpoch(myAccountEpoch, myConnEpoch)) return@collect
            when (event) {
                is TransportEvent.PacketReceived -> {
                    lastReadAtMs = clockMs()
                    val pkt = event.packet
                    when (pkt) {
                        is AuthenticationResponse -> {
                            authDeferred?.complete(pkt)
                        }
                        is HeartbeatPingPacket -> {
                            runCatching {
                                transport.send(HeartbeatPongPacket())
                                lastWriteAtMs = clockMs()
                            }
                        }
                        is HeartbeatPongPacket -> {
                            // lastReadAtMs already updated
                        }
                        else -> {
                            // Never tear an already-decoded inbound packet mid-processing if reconnect cancels collector
                            withContext(NonCancellable) {
                                _inboundPackets.emit(pkt)
                                onPacket(pkt)
                            }
                        }
                    }
                }
                is TransportEvent.ProtocolFailure -> {
                    consecutiveProtocolErrors++
                    logger.error("Conn", "Protocol error #$consecutiveProtocolErrors: ${event.error.message}", event.error)
                    onTransientEvent(TransientEvent.ProtocolError(event.error.message ?: "Corrupted frame", consecutiveProtocolErrors))
                    authDeferred?.cancel()
                    handleConnectionLost(myConnEpoch, "protocol error: ${event.error.message}", protocolError = true)
                }
                is TransportEvent.Disconnected -> {
                    authDeferred?.cancel()
                    handleConnectionLost(myConnEpoch, event.reason)
                }
            }
        }
    }

    private suspend fun runHeartbeatLoop(
        myAccountEpoch: Long,
        myConnEpoch: Long,
        transport: ImtpTransport,
    ) {
        val checkIntervalMs = minOf(config.heartbeatWriteIdleMs, config.heartbeatReadTimeoutMs, 5_000L).coerceAtLeast(100L)
        while (scope.isActive && isCurrentEpoch(myAccountEpoch, myConnEpoch)) {
            delay(checkIntervalMs)
            if (!isCurrentEpoch(myAccountEpoch, myConnEpoch)) break
            val now = clockMs()
            if (now - lastReadAtMs >= config.heartbeatReadTimeoutMs) {
                logger.warn("Conn", "Read idle timeout (${now - lastReadAtMs}ms); closing dead connection")
                transport.close("read idle timeout")
                handleConnectionLost(myConnEpoch, "read idle timeout")
                break
            }
            if (now - lastWriteAtMs >= config.heartbeatWriteIdleMs) {
                try {
                    transport.send(HeartbeatPingPacket())
                    lastWriteAtMs = clockMs()
                } catch (e: Throwable) {
                    logger.warn("Conn", "Heartbeat PING send failed", e)
                    transport.close("ping failed")
                    handleConnectionLost(myConnEpoch, "ping failed")
                    break
                }
            }
        }
    }

    private suspend fun handleConnectionLost(
        lostConnEpoch: Long,
        reason: String,
        protocolError: Boolean = false,
    ) {
        val myAccountEpoch: Long
        val transportToClose: ImtpTransport?
        stateMutex.withLock {
            // Stale connection closure isolation!
            if (stopped || lostConnEpoch != connectionEpoch) {
                return
            }
            myAccountEpoch = accountEpoch
            transportToClose = activeTransport
            activeTransport = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            transportCollectorJob?.cancel()
            transportCollectorJob = null
            authDeferred?.cancel()
            authDeferred = null
            connecting = false
        }
        transportToClose?.close("lost:$reason")

        if (protocolError && consecutiveProtocolErrors >= 3) {
            // Circuit break fast reconnect on repeated protocol errors
            stateMutex.withLock {
                if (!stopped && myAccountEpoch == accountEpoch) {
                    backoffAttempt = BACKOFF_STEPS_MS.size
                }
            }
        }
        scheduleBackoff(myAccountEpoch, lostConnEpoch, reason)
    }

    private suspend fun scheduleBackoff(myAccountEpoch: Long, myConnEpoch: Long, reason: String) {
        val delayMs: Long
        val attemptNum: Int
        stateMutex.withLock {
            if (stopped || myAccountEpoch != accountEpoch || myConnEpoch != connectionEpoch) return
            connecting = false
            backoffAttempt++
            attemptNum = backoffAttempt
            delayMs = computeBackoffDelayMs(attemptNum, random)
            _connectionState.value = ConnectionState.Backoff(attemptNum, delayMs, reason)
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(delayMs)
                if (!stopped && myAccountEpoch == accountEpoch) {
                    triggerConnect(resetBackoff = false, reason = "backoff_expired_$attemptNum")
                }
            }
        }
        emitDiagnostic(
            category = "connection",
            name = "backoff",
            attributes = mapOf("attempt" to attemptNum.toString(), "delayMs" to delayMs.toString(), "reason" to reason),
        )
    }

    private suspend fun enterLoginRequired(myAccountEpoch: Long, myConnEpoch: Long, reason: String) {
        stateMutex.withLock {
            if (stopped || myAccountEpoch != accountEpoch || myConnEpoch != connectionEpoch) return
            connecting = false
            reconnectJob?.cancel()
            reconnectJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            _connectionState.value = ConnectionState.LoginRequired(reason)
        }
        onTransientEvent(TransientEvent.AuthExpired(reason))
    }

    private suspend fun setStateIfCurrent(myAccountEpoch: Long, myConnEpoch: Long, state: ConnectionState) {
        stateMutex.withLock {
            if (isCurrentEpochLocked(myAccountEpoch, myConnEpoch)) {
                _connectionState.value = state
            }
        }
    }

    private suspend fun isCurrentEpoch(myAccountEpoch: Long, myConnEpoch: Long): Boolean =
        stateMutex.withLock { isCurrentEpochLocked(myAccountEpoch, myConnEpoch) }

    private fun isCurrentEpochLocked(myAccountEpoch: Long, myConnEpoch: Long): Boolean =
        !stopped && myAccountEpoch == accountEpoch && myConnEpoch == connectionEpoch

    private suspend fun emitDiagnostic(category: String, name: String, attributes: Map<String, String>) {
        onTransientEvent(
            TransientEvent.Diagnostic(
                DiagnosticEvent(category = category, name = name, attributes = attributes, timestampMs = clockMs()),
            ),
        )
    }

    companion object {
        val BACKOFF_STEPS_MS: LongArray = longArrayOf(
            1_000L,
            2_000L,
            4_000L,
            8_000L,
            16_000L,
            30_000L,
        )
        const val MIN_BACKOFF_MS: Long = 500L

        fun computeBackoffDelayMs(attempt: Int, random: Random = Random.Default): Long {
            val idx = (attempt - 1).coerceIn(0, BACKOFF_STEPS_MS.lastIndex)
            val base = BACKOFF_STEPS_MS[idx]
            val factor = 0.75 + random.nextDouble() * 0.50 // [0.75, 1.25]
            return (base * factor).roundToLong().coerceAtLeast(MIN_BACKOFF_MS)
        }
    }
}
