package org.imtp.engine.connection

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.tls.tls
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.imtp.engine.ImtpLogger
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.TransportMode
import org.imtp.protocol.dto.ServiceEndpointDto
import org.imtp.protocol.frame.CorruptedFrameException
import org.imtp.protocol.frame.ImtpFrameCodec
import org.imtp.protocol.frame.StreamDecoder
import org.imtp.protocol.packet.ImtpPacket
import org.imtp.protocol.packet.WebSocketCodec

sealed interface TransportEvent {
    data class PacketReceived(val packet: ImtpPacket) : TransportEvent
    data class ProtocolFailure(val error: CorruptedFrameException) : TransportEvent
    data class Disconnected(val reason: String, val cause: Throwable? = null) : TransportEvent
}

interface ImtpTransport {
    val endpointLabel: String
    val requiresProtocolAuth: Boolean
    val events: SharedFlow<TransportEvent>

    suspend fun connect(connectTimeoutMs: Long)
    suspend fun send(packet: ImtpPacket)
    suspend fun close(reason: String = "closed")
}

interface ImtpTransportFactory {
    fun create(endpoint: ServiceEndpointDto, preferFallbackWs: Boolean, accessToken: String?): ImtpTransport
}

class DefaultTransportFactory(
    private val transportMode: TransportMode,
    private val useTls: Boolean,
    private val wsUrl: String?,
    private val httpClient: HttpClient,
    private val logger: ImtpLogger = NoopImtpLogger,
) : ImtpTransportFactory {
    override fun create(
        endpoint: ServiceEndpointDto,
        preferFallbackWs: Boolean,
        accessToken: String?,
    ): ImtpTransport {
        val useWs = when (transportMode) {
            TransportMode.TCP_ONLY -> false
            TransportMode.WS_ONLY -> true
            TransportMode.TCP_WITH_WS_FALLBACK -> preferFallbackWs && !wsUrl.isNullOrBlank()
        }
        return if (useWs) {
            val targetUrl = wsUrl ?: "wss://${endpoint.host}:${endpoint.port}/ws"
            WebSocketTransport(
                url = targetUrl,
                accessToken = accessToken,
                httpClient = httpClient,
                logger = logger,
            )
        } else {
            TcpTransport(
                host = endpoint.host,
                port = endpoint.port,
                useTls = useTls,
                logger = logger,
            )
        }
    }
}

/**
 * Ktor Raw TCP Transport with per-connection StreamDecoder and serialized outbound write Channel.
 */
class TcpTransport(
    private val host: String,
    private val port: Int,
    private val useTls: Boolean = false,
    private val logger: ImtpLogger = NoopImtpLogger,
) : ImtpTransport {
    override val endpointLabel: String = "${if (useTls) "tls" else "tcp"}://$host:$port"
    override val requiresProtocolAuth: Boolean = true

    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<TransportEvent> = _events.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outbound = Channel<ByteArray>(capacity = 256)
    private var selectorManager: SelectorManager? = null
    private var socket: Socket? = null
    private var readJob: Job? = null
    private var writeJob: Job? = null
    private var closed = false

    override suspend fun connect(connectTimeoutMs: Long) {
        val selector = SelectorManager(Dispatchers.Default)
        selectorManager = selector
        val rawSocket = try {
            withTimeout(connectTimeoutMs) {
                val base = aSocket(selector).tcp().connect(host, port) {
                    noDelay = true
                }
                if (useTls) {
                    base.tls(scope.coroutineContext)
                } else {
                    base
                }
            }
        } catch (e: Throwable) {
            runCatching { selector.close() }
            selectorManager = null
            throw e
        }

        socket = rawSocket
        val readChannel = rawSocket.openReadChannel()
        val writeChannel = rawSocket.openWriteChannel(autoFlush = false)

        writeJob = scope.launch { runWriteLoop(writeChannel) }
        readJob = scope.launch { runReadLoop(readChannel) }
    }

    override suspend fun send(packet: ImtpPacket) {
        val frame = ImtpFrameCodec.encode(packet)
        outbound.send(frame)
    }

    override suspend fun close(reason: String) {
        if (closed) return
        closed = true
        outbound.close()
        readJob?.cancel()
        writeJob?.cancel()
        runCatching { socket?.close() }
        runCatching { selectorManager?.close() }
        scope.cancel()
        logger.debug("TcpTransport", "Closed $endpointLabel ($reason)")
    }

    private suspend fun runWriteLoop(writeChannel: ByteWriteChannel) {
        try {
            for (frame in outbound) {
                writeChannel.writeFully(frame, 0, frame.size)
                writeChannel.flush()
            }
        } catch (_: CancellationException) {
            // Normal shutdown
        } catch (e: Throwable) {
            if (!closed) {
                _events.tryEmit(TransportEvent.Disconnected("Write error: ${e.message}", e))
                close("write error")
            }
        }
    }

    private suspend fun runReadLoop(readChannel: ByteReadChannel) {
        val decoder = StreamDecoder()
        val buf = ByteArray(8192)
        try {
            while (scope.isActive && !closed) {
                val n = readChannel.readAvailable(buf, 0, buf.size)
                if (n < 0) {
                    if (!closed) {
                        _events.tryEmit(TransportEvent.Disconnected("EOF from remote peer"))
                    }
                    break
                }
                if (n == 0) continue
                val packets = try {
                    decoder.feed(buf, 0, n)
                } catch (e: CorruptedFrameException) {
                    _events.tryEmit(TransportEvent.ProtocolFailure(e))
                    close("protocol failure")
                    return
                }
                for (pkt in packets) {
                    _events.emit(TransportEvent.PacketReceived(pkt))
                }
            }
        } catch (_: CancellationException) {
            // Normal close
        } catch (e: Throwable) {
            if (!closed) {
                _events.tryEmit(TransportEvent.Disconnected("Read error: ${e.message}", e))
            }
        } finally {
            if (!closed) {
                close("read loop ended")
            }
        }
    }
}

/**
 * Ktor WebSocket fallback transport (wss://443) for firewall/DPI traversal.
 */
class WebSocketTransport(
    private val url: String,
    private val accessToken: String?,
    private val httpClient: HttpClient,
    private val logger: ImtpLogger = NoopImtpLogger,
) : ImtpTransport {
    override val endpointLabel: String = url
    override val requiresProtocolAuth: Boolean = false // Handshake carries Bearer header

    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<TransportEvent> = _events.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outbound = Channel<String>(capacity = 256)
    private var session: DefaultWebSocketSession? = null
    private var readJob: Job? = null
    private var writeJob: Job? = null
    private var closed = false

    override suspend fun connect(connectTimeoutMs: Long) {
        val ws = withTimeout(connectTimeoutMs) {
            httpClient.webSocketSession(urlString = url) {
                if (!accessToken.isNullOrBlank()) {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                }
            }
        }
        session = ws
        writeJob = scope.launch {
            try {
                for (text in outbound) {
                    ws.send(Frame.Text(text))
                }
            } catch (_: CancellationException) {
            } catch (e: Throwable) {
                if (!closed) {
                    _events.tryEmit(TransportEvent.Disconnected("WS write error: ${e.message}", e))
                    close("ws write error")
                }
            }
        }
        readJob = scope.launch {
            try {
                for (frame in ws.incoming) {
                    if (frame is Frame.Text) {
                        val packet = try {
                            WebSocketCodec.decodeDownlink(frame.readText())
                        } catch (e: CorruptedFrameException) {
                            _events.tryEmit(TransportEvent.ProtocolFailure(e))
                            close("ws protocol failure")
                            return@launch
                        }
                        _events.emit(TransportEvent.PacketReceived(packet))
                    }
                }
                if (!closed) {
                    _events.tryEmit(TransportEvent.Disconnected("WebSocket closed by server"))
                }
            } catch (_: CancellationException) {
            } catch (e: Throwable) {
                if (!closed) {
                    _events.tryEmit(TransportEvent.Disconnected("WS read error: ${e.message}", e))
                }
            } finally {
                if (!closed) close("ws read loop ended")
            }
        }
    }

    override suspend fun send(packet: ImtpPacket) {
        val jsonText = WebSocketCodec.encodeUplink(packet)
        outbound.send(jsonText)
    }

    override suspend fun close(reason: String) {
        if (closed) return
        closed = true
        outbound.close()
        readJob?.cancel()
        writeJob?.cancel()
        runCatching { session?.close() }
        scope.cancel()
        logger.debug("WsTransport", "Closed $endpointLabel ($reason)")
    }
}
