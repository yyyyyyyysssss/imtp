package org.imtp.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.imtp.engine.auth.AuthSessionManager
import org.imtp.engine.auth.TokenRefreshResult
import org.imtp.engine.connection.ConnectionManager
import org.imtp.engine.connection.DefaultEndpointProvider
import org.imtp.engine.connection.ImtpTransport
import org.imtp.engine.connection.ImtpTransportFactory
import org.imtp.engine.connection.TcpTransport
import org.imtp.engine.connection.TransportEvent
import org.imtp.protocol.dto.ServiceEndpointDto
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.frame.ImtpFrameCodec
import org.imtp.protocol.packet.AuthenticationRequest
import org.imtp.protocol.packet.AuthenticationResponse
import org.imtp.protocol.packet.ChatMessagePacket
import org.imtp.protocol.packet.HeartbeatPingPacket
import org.imtp.protocol.packet.HeartbeatPongPacket
import org.imtp.protocol.packet.ImtpPacket
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AuthAndConnectionTest {

    private class FakeTransport(
        override val endpointLabel: String,
        private val failConnect: Boolean = false,
        private val onSend: suspend (FakeTransport, ImtpPacket) -> Unit = { _, _ -> },
    ) : ImtpTransport {
        override val requiresProtocolAuth: Boolean = true
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
        override val events: SharedFlow<TransportEvent> = _events.asSharedFlow()
        val sentPackets = CopyOnWriteArrayList<ImtpPacket>()
        var closedCount = 0

        override suspend fun connect(connectTimeoutMs: Long) {
            if (failConnect) throw RuntimeException("connect refused")
        }

        override suspend fun send(packet: ImtpPacket) {
            sentPackets.add(packet)
            onSend(this, packet)
        }

        override suspend fun close(reason: String) {
            closedCount++
        }

        suspend fun emitIncoming(packet: ImtpPacket) {
            _events.emit(TransportEvent.PacketReceived(packet))
        }

        suspend fun emitDisconnect(reason: String = "remote closed") {
            _events.emit(TransportEvent.Disconnected(reason))
        }
    }

    @Test
    fun singleFlightTokenRefreshCoalescesConcurrentCallers() = runBlocking {
        val manager = AuthSessionManager()
        manager.setSession(1001L, TokenPair("old-access", "old-refresh"))
        val refreshCalls = AtomicInteger(0)

        val results = (1..5).map {
            async {
                manager.refreshSingleFlight("old-access") { rt ->
                    assertEquals("old-refresh", rt)
                    refreshCalls.incrementAndGet()
                    delay(80)
                    TokenRefreshResult.Refreshed(TokenPair("new-access", "new-refresh"))
                }
            }
        }.awaitAll()

        assertEquals(1, refreshCalls.get())
        results.forEach { res ->
            assertIs<TokenRefreshResult.Refreshed>(res)
            assertEquals("new-access", res.tokens.accessToken)
        }

        // Subsequent caller presenting stale token gets new token immediately without refreshing
        val second = manager.refreshSingleFlight("old-access") {
            refreshCalls.incrementAndGet()
            TokenRefreshResult.AuthInvalid("should not be called")
        }
        assertEquals(1, refreshCalls.get())
        assertIs<TokenRefreshResult.Refreshed>(second)
        assertEquals("new-access", second.tokens.accessToken)
    }

    @Test
    fun backoffLadderBoundsAndStaleConnectionIsolation() = runBlocking {
        // Verify backoff bounds: 1s, 2s, 4s, 8s, 16s, 30s with +-25% jitter
        val rng = Random(42)
        for (attempt in 1..10) {
            val d = ConnectionManager.computeBackoffDelayMs(attempt, rng)
            val expectedBase = ConnectionManager.BACKOFF_STEPS_MS[(attempt - 1).coerceAtMost(5)]
            assertTrue(d in (expectedBase * 0.75).toLong()..(expectedBase * 1.25).toLong())
            assertTrue(d >= ConnectionManager.MIN_BACKOFF_MS)
        }

        // Verify stale connection close does NOT disrupt newer active connection + PING->PONG reply
        val authManager = AuthSessionManager().apply {
            setSession(1001L, TokenPair("token-1", "refresh-1"))
        }
        val createdTransports = mutableListOf<FakeTransport>()
        val factory = object : ImtpTransportFactory {
            override fun create(endpoint: ServiceEndpointDto, preferFallbackWs: Boolean, accessToken: String?): ImtpTransport {
                val idx = createdTransports.size + 1
                val t = FakeTransport("fake://node-$idx") { self, pkt ->
                    if (pkt is AuthenticationRequest) {
                        self.emitIncoming(
                            AuthenticationResponse(
                                authenticated = true,
                                userInfo = UserInfo(id = 1001L, username = "alice"),
                            ),
                        )
                    }
                }
                createdTransports.add(t)
                return t
            }
        }

        val config = ImtpConfig(apiBaseUrl = "http://localhost:8080")
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cm = ConnectionManager(
            scope = testScope,
            config = config,
            authManager = authManager,
            endpointProvider = DefaultEndpointProvider(DiscoveryMode.HOST, ServiceEndpointDto("127.0.0.1", 10001)),
            transportFactory = factory,
            tokenRefresher = { TokenRefreshResult.AuthInvalid("unused") },
        )

        try {
            cm.start()
            withTimeout(3_000) { cm.connectionState.first { it is ConnectionState.Online } }
            val firstTransport = createdTransports[0]

            // Force reconnect -> spawns second transport
            cm.reconnectNow("test_switch")
            withTimeout(3_000) {
                cm.connectionState.first { it is ConnectionState.Online && it.endpoint == "fake://node-2" }
            }
            val secondTransport = createdTransports[1]

            // Stale disconnect from firstTransport MUST be ignored!
            firstTransport.emitDisconnect("delayed old socket close")
            delay(100)
            val currentState = cm.connectionState.value
            assertIs<ConnectionState.Online>(currentState)
            assertEquals("fake://node-2", currentState.endpoint)

            // Heartbeat PING on active transport immediately replies with PONG
            secondTransport.emitIncoming(HeartbeatPingPacket())
            delay(100)
            assertTrue(secondTransport.sentPackets.any { it is HeartbeatPongPacket })
        } finally {
            cm.stop()
            testScope.cancel()
        }
    }

    @Test
    fun tcpAuthRejectionTriggersSingleFlightRefreshThenOnline() = runBlocking {
        val authManager = AuthSessionManager().apply {
            setSession(1001L, TokenPair("expired-token", "valid-refresh"))
        }
        val refreshCount = AtomicInteger(0)
        val factory = object : ImtpTransportFactory {
            override fun create(endpoint: ServiceEndpointDto, preferFallbackWs: Boolean, accessToken: String?): ImtpTransport {
                return FakeTransport("fake://auth-test") { self, pkt ->
                    if (pkt is AuthenticationRequest) {
                        if (pkt.token == "expired-token") {
                            self.emitIncoming(AuthenticationResponse(authenticated = false))
                        } else {
                            self.emitIncoming(AuthenticationResponse(authenticated = true, userInfo = UserInfo(id = 1001L)))
                        }
                    }
                }
            }
        }

        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cm = ConnectionManager(
            scope = testScope,
            config = ImtpConfig(apiBaseUrl = "http://localhost:8080"),
            authManager = authManager,
            endpointProvider = DefaultEndpointProvider(DiscoveryMode.HOST, ServiceEndpointDto("127.0.0.1", 10001)),
            transportFactory = factory,
            tokenRefresher = {
                refreshCount.incrementAndGet()
                TokenRefreshResult.Refreshed(TokenPair("fresh-token", "fresh-refresh"))
            },
        )

        try {
            cm.start()
            withTimeout(3_000) { cm.connectionState.first { it is ConnectionState.Online } }
            assertEquals(1, refreshCount.get())
            assertEquals("fresh-token", authManager.accessToken())
        } finally {
            cm.stop()
            testScope.cancel()
        }
    }

    @Test
    fun realLoopbackTcpTransportStreamsBinaryImtpFrames() = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        val serverJob = launch(Dispatchers.IO) {
            server.use { ss ->
                val client = ss.accept()
                client.use { sock ->
                    val input = sock.getInputStream()
                    val output = sock.getOutputStream()
                    val reqBytes = ByteArray(1024)
                    val n = input.read(reqBytes)
                    val decoded = ImtpFrameCodec.decode(reqBytes.copyOf(n))
                    assertIs<AuthenticationRequest>(decoded)
                    assertEquals("live-tcp-token", decoded.token)

                    // Send fragmented response (half packet + sticky packet)
                    val authResBytes = ImtpFrameCodec.encode(
                        AuthenticationResponse(authenticated = true, userInfo = UserInfo(id = 99L, username = "tcp")),
                    )
                    val chatBytes = ImtpFrameCodec.encode(
                        ChatMessagePacket(
                            messageType = MessageType.TEXT,
                            content = "hello over raw TCP",
                            sender = 200L,
                            receiver = 99L,
                            ackId = 1L,
                            msgId = 500L,
                            seq = 1L,
                            timestamp = 123456L,
                        ),
                    )
                    val combined = authResBytes + chatBytes
                    // Drip 7 bytes at a time to test real streaming reassembly
                    var offset = 0
                    while (offset < combined.size) {
                        val end = (offset + 7).coerceAtMost(combined.size)
                        output.write(combined, offset, end - offset)
                        output.flush()
                        offset = end
                        delay(5)
                    }
                    delay(200)
                }
            }
        }

        val transport = TcpTransport("127.0.0.1", port)
        val received = CopyOnWriteArrayList<ImtpPacket>()
        val subscribed = CompletableDeferred<Unit>()
        val collectJob = launch(Dispatchers.Default) {
            transport.events
                .onSubscription { subscribed.complete(Unit) }
                .collect { ev ->
                    if (ev is TransportEvent.PacketReceived) received.add(ev.packet)
                }
        }
        subscribed.await()

        try {
            transport.connect(3_000)
            transport.send(AuthenticationRequest("live-tcp-token"))

            withTimeout(3_000) {
                while (received.size < 2) delay(20)
            }
            assertIs<AuthenticationResponse>(received[0])
            assertTrue((received[0] as AuthenticationResponse).authenticated)
            assertIs<ChatMessagePacket>(received[1])
            assertEquals("hello over raw TCP", (received[1] as ChatMessagePacket).content)
        } finally {
            collectJob.cancel()
            transport.close("done")
            serverJob.join()
        }
    }
}
