package org.imtp.engine

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import org.imtp.engine.jvm.JavaImtpClient
import org.imtp.engine.jvm.LocalMediaHttpBridge
import org.imtp.protocol.dto.ApiResult
import org.imtp.protocol.dto.BatchSyncResponse
import org.imtp.protocol.dto.MessageInfo
import org.imtp.protocol.dto.MessagePageDto
import org.imtp.protocol.dto.ServiceEndpointDto
import org.imtp.protocol.dto.TokenInfo
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.dto.UserSessionInfo
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageState
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.frame.ImtpFrameCodec
import org.imtp.protocol.frame.StreamDecoder
import org.imtp.protocol.packet.AuthenticationRequest
import org.imtp.protocol.packet.AuthenticationResponse
import org.imtp.protocol.packet.ChatMessagePacket
import org.imtp.protocol.packet.MessageStateResponse
import org.imtp.protocol.util.ProtocolJson
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DefaultImtpClientIntegrationTest {

    private val json = ProtocolJson.instance

    @Test
    fun endToEndFacadeOverRealLoopbackTcpAndJavaBridgeAndLocalMediaHttpBridge() = runBlocking {
        val tempRoot = Files.createTempDirectory("imtp-e2e-test").toFile()
        val serverSocket = ServerSocket(0)
        val tcpPort = serverSocket.localPort
        val receivedChatOnServer = CopyOnWriteArrayList<ChatMessagePacket>()

        // Minimal loopback IMTP binary TCP server (accepts initial connection AND reconnects)
        val serverJob = launch(Dispatchers.IO) {
            serverSocket.use { ss ->
                while (true) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    launch(Dispatchers.IO) {
                        sock.use { client ->
                            val input = client.getInputStream()
                            val output = client.getOutputStream()
                            val decoder = StreamDecoder()
                            val buf = ByteArray(4096)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                val packets = decoder.feed(buf, 0, n)
                                for (pkt in packets) {
                                    when (pkt) {
                                        is AuthenticationRequest -> {
                                            val res = AuthenticationResponse(
                                                authenticated = true,
                                                userInfo = UserInfo(id = 100L, username = "alice", nickname = "Alice"),
                                            )
                                            output.write(ImtpFrameCodec.encode(res))
                                            output.flush()
                                        }
                                        is ChatMessagePacket -> {
                                            receivedChatOnServer.add(pkt)
                                            // Reply DELIVERED ACK with seq = 205 (after a permanent hole at 204!)
                                            val ack = MessageStateResponse(
                                                state = MessageState.DELIVERED,
                                                receiver = pkt.sender,
                                                ackId = pkt.ackId,
                                                msgId = 99001L,
                                                seq = 205L,
                                            )
                                            output.write(ImtpFrameCodec.encode(ack))
                                            output.flush()
                                        }
                                        else -> Unit
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val mediaPayload = ByteArray(64 * 1024) { (it % 199).toByte() }
        val rescanFetchCalls = AtomicInteger(0)
        val exposeLateCommittedMsg = AtomicBoolean(false)
        val mockHttp = MockEngine { req ->
            val path = req.url.encodedPath
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            when {
                path == "/login" -> {
                    val body = json.encodeToString(
                        ApiResult.serializer(TokenInfo.serializer()),
                        ApiResult(code = 0, data = TokenInfo(userId = 100L, accessToken = "jwt-access", refreshToken = "jwt-refresh")),
                    )
                    respond(body, HttpStatusCode.OK, jsonHeaders)
                }
                path == "/api/social/userInfo/100" -> {
                    val body = json.encodeToString(
                        ApiResult.serializer(UserInfo.serializer()),
                        ApiResult(code = 0, data = UserInfo(id = 100L, username = "alice", nickname = "Alice")),
                    )
                    respond(body, HttpStatusCode.OK, jsonHeaders)
                }
                path == "/api/social/userSession/100" -> {
                    val body = json.encodeToString(
                        ApiResult.serializer(ListSerializer(UserSessionInfo.serializer())),
                        ApiResult(
                            code = 0,
                            data = listOf(
                                UserSessionInfo(
                                    id = 55L,
                                    userId = 100L,
                                    receiverUserId = 200L,
                                    conversationId = "S:100_200",
                                    deliveryMethod = DeliveryMethod.SINGLE,
                                    name = "Bob",
                                    maxSeq = 203L,
                                    readSeq = 200L,
                                    lastMsgType = MessageType.TEXT,
                                    lastMsgContent = "hi from bob",
                                    lastMsgTime = 5000L,
                                ),
                            ),
                        ),
                    )
                    respond(body, HttpStatusCode.OK, jsonHeaders)
                }
                path == "/api/social/userMessage/100/sync/batch" -> {
                    val body = json.encodeToString(
                        ApiResult.serializer(BatchSyncResponse.serializer()),
                        ApiResult(code = 0, data = BatchSyncResponse(emptyMap())),
                    )
                    respond(body, HttpStatusCode.OK, jsonHeaders)
                }
                path.endsWith("/sync") -> {
                    val body = json.encodeToString(
                        ApiResult.serializer(ListSerializer(MessageInfo.serializer())),
                        ApiResult(code = 0, data = emptyList()),
                    )
                    respond(body, HttpStatusCode.OK, jsonHeaders)
                }
                path == "/api/social/userMessage/100" -> {
                    rescanFetchCalls.incrementAndGet()
                    // Late-committed message at seq=204 only becomes visible AFTER initial sync (simulating DB commit lag)
                    val list = if (exposeLateCommittedMsg.get()) {
                        listOf(
                            MessageInfo(
                                id = 99000L,
                                senderUserId = 200L,
                                receiverUserId = 100L,
                                conversationId = "S:100_200",
                                seq = 204L,
                                type = 1,
                                content = "late-committed-204",
                                sendTime = 5500L,
                                deliveryMethod = DeliveryMethod.SINGLE,
                            ),
                        )
                    } else {
                        emptyList()
                    }
                    val body = json.encodeToString(
                        ApiResult.serializer(MessagePageDto.serializer()),
                        ApiResult(code = 0, data = MessagePageDto(list = list, total = list.size.toLong(), hasNextPage = false)),
                    )
                    respond(body, HttpStatusCode.OK, jsonHeaders)
                }
                path == "/media/clip.mp4" -> {
                    respond(
                        mediaPayload,
                        HttpStatusCode.OK,
                        headersOf(
                            HttpHeaders.ContentType to listOf("video/mp4"),
                            HttpHeaders.ContentLength to listOf(mediaPayload.size.toString()),
                        ),
                    )
                }
                else -> respond("""{"code":0,"data":null}""", HttpStatusCode.OK, jsonHeaders)
            }
        }

        val config = ImtpConfig(
            apiBaseUrl = "http://mock-api",
            hostEndpoint = ServiceEndpointDto("127.0.0.1", tcpPort),
            dataDir = "${tempRoot.absolutePath}/data",
            cacheDir = "${tempRoot.absolutePath}/cache",
            gapSyncDebounceMs = 50L,
        )
        val client = DefaultImtpClient(
            config = config,
            httpClientEngineOverride = mockHttp,
        )
        val javaClient = JavaImtpClient(client)
        val mediaBridge = LocalMediaHttpBridge(client.media)

        try {
            // 1. Login via JavaImtpClient CompletableFuture -> connects & authenticates over real TCP
            val user = javaClient.login("alice", "secret").get(5, TimeUnit.SECONDS)
            assertEquals(100L, user.id)
            withTimeout(5_000) { client.connectionState.first { it is ConnectionState.Online } }

            // 2. Sync sessions & send a real binary TCP chat message
            val sessions = javaClient.syncSessions().get(5, TimeUnit.SECONDS)
            assertEquals(1, sessions.size)
            assertEquals("S:100_200", sessions.first().conversationId)

            val localId = javaClient.sendText("S:100_200", "你好 KMP Core 全链路联调").get(5, TimeUnit.SECONDS)
            withTimeout(5_000) {
                while (receivedChatOnServer.isEmpty()) delay(20)
            }
            assertEquals("你好 KMP Core 全链路联调", receivedChatOnServer.first().content)

            // Wait for server DELIVERED ACK & initial gap sync to advance syncedSeq to 205
            withTimeout(5_000) {
                client.messages.observeTimeline("S:100_200", 20).first { list ->
                    list.any { it.localId == localId && it.status == LocalMessageStatus.DELIVERED && it.seq == 205L }
                }
            }
            withTimeout(5_000) {
                client.sessions.observeSessions().first { list ->
                    list.any { it.conversationId == "S:100_200" && it.syncedSeq >= 205L }
                }
            }

            // 3. Now late-committed seq=204 becomes visible on server; reconnect automatically runs
            //    recent-window rescan and recovers seq=204 without rolling back syncedSeq=205!
            exposeLateCommittedMsg.set(true)
            client.reconnectNow()
            withTimeout(5_000) {
                client.messages.observeTimeline("S:100_200", 20).first { list ->
                    list.any { it.seq == 204L && it.content == "late-committed-204" }
                }
            }
            assertTrue(rescanFetchCalls.get() >= 2)
            val afterRescanSession = client.sessions.observeSessions().first().first { it.conversationId == "S:100_200" }
            assertEquals(205L, afterRescanSession.syncedSeq)

            // 4. Local FTS5 / LIKE search finds the persisted message
            val searchHits = javaClient.searchLocal("S:100_200", "全链路联调", 10).get(5, TimeUnit.SECONDS)
            assertTrue(searchHits.any { it.localId == localId })

            // 5. LocalMediaHttpBridge serves progressive media over loopback 127.0.0.1
            val localUrl = mediaBridge.registerUrl("http://mock-api/media/clip.mp4")
            val conn = (URI.create(localUrl).toURL().openConnection() as HttpURLConnection)
            val downloaded = conn.inputStream.use { it.readBytes() }
            assertContentEquals(mediaPayload, downloaded)
        } finally {
            mediaBridge.close()
            javaClient.close()
            client.closeResources()
            serverJob.cancel()
            runCatching { serverSocket.close() }
            tempRoot.deleteRecursively()
        }
    }
}
