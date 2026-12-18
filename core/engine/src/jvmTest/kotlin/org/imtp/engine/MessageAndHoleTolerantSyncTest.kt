package org.imtp.engine

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.imtp.engine.auth.AuthSessionManager
import org.imtp.engine.http.ImtpApiClient
import org.imtp.engine.message.MessageEngine
import org.imtp.engine.storage.ChatRepository
import org.imtp.engine.sync.SyncEngine
import org.imtp.protocol.dto.ApiResult
import org.imtp.protocol.dto.MessageInfo
import org.imtp.protocol.dto.MessagePageDto
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageState
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.enums.SystemNotifyType
import org.imtp.protocol.packet.ChatMessagePacket
import org.imtp.protocol.packet.MessageStateResponse
import org.imtp.protocol.packet.SystemNotifyPacket
import org.imtp.protocol.util.ProtocolJson
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MessageAndHoleTolerantSyncTest {

    private val json = ProtocolJson.instance

    private fun newRepo(): ChatRepository =
        ChatRepository(createPlatformSqlDriverFactory(), ":memory:")

    @Test
    fun tieredAckRetryReusesSameAckIdAndHandlesExplicitFailedAndReconnect() = runBlocking {
        val repo = newRepo()
        val cid = "S:100_200"
        val online = AtomicBoolean(true)
        val reconnectCalls = AtomicInteger(0)
        val sentPackets = CopyOnWriteArrayList<ChatMessagePacket>()

        val engine = MessageEngine(
            scope = this,
            config = ImtpConfig(
                apiBaseUrl = "http://mock",
                ackRetryTimeoutsMs = listOf(80L, 120L, 160L),
            ),
            repository = repo,
            currentUserIdProvider = { 100L },
            isOnline = { online.get() },
            sendPacket = { pkt ->
                if (pkt is ChatMessagePacket) sentPackets.add(pkt)
                true
            },
            triggerReconnect = { reconnectCalls.incrementAndGet() },
            onDeliveredAck = { _, _, _, _ -> },
        )

        // 1. Timeout across all 3 attempts -> marks FAILED and strictly reuses same ackId
        val localId = engine.enqueueAndSend(
            conversationId = cid,
            sessionId = 1L,
            receiverId = 200L,
            deliveryMethod = DeliveryMethod.SINGLE,
            type = MessageType.TEXT,
            content = "retry me",
            metadata = null,
        )
        delay(550)
        val failedMsg = repo.getMessageByLocalId(localId)
        assertNotNull(failedMsg)
        assertEquals(LocalMessageStatus.FAILED, failedMsg.status)
        assertEquals(3, sentPackets.size)
        assertEquals(1, sentPackets.map { it.ackId }.toSet().size, "All retries must strictly reuse the same ackId")
        val originalAckId = sentPackets.first().ackId

        // Manual resend reuses exact same ackId, then server ACKs DELIVERED
        engine.resend(localId)
        delay(30)
        assertEquals(4, sentPackets.size)
        assertEquals(originalAckId, sentPackets.last().ackId)
        engine.onMessageStateResponse(
            MessageStateResponse(MessageState.DELIVERED, receiver = 100L, ackId = originalAckId, msgId = 9001L, seq = 10L),
        )
        val delivered = repo.getMessageByLocalId(localId)!!
        assertEquals(LocalMessageStatus.DELIVERED, delivered.status)
        assertEquals(9001L, delivered.msgId)
        assertEquals(10L, delivered.seq)

        // Terminal DELIVERED is irreversible even if a stale FAILED arrives later
        engine.onMessageStateResponse(
            MessageStateResponse(MessageState.FAILED, receiver = 100L, ackId = originalAckId),
        )
        assertEquals(LocalMessageStatus.DELIVERED, repo.getMessageByLocalId(localId)!!.status)

        // 2. Explicit server FAILED cancels timer immediately (only 1 attempt, zero blind retry)
        sentPackets.clear()
        val rejectedId = engine.enqueueAndSend(cid, 1L, 200L, DeliveryMethod.SINGLE, MessageType.TEXT, "reject me", null)
        delay(20)
        val rejectedAckId = repo.getMessageByLocalId(rejectedId)!!.ackId!!
        engine.onMessageStateResponse(MessageStateResponse(MessageState.FAILED, receiver = 100L, ackId = rejectedAckId))
        delay(250)
        assertEquals(1, sentPackets.size)
        assertEquals(LocalMessageStatus.FAILED, repo.getMessageByLocalId(rejectedId)!!.status)

        // 3. Disconnected buffering + ordered resend immediately on reconnect
        sentPackets.clear()
        online.set(false)
        val bufferedId = engine.enqueueAndSend(cid, 1L, 200L, DeliveryMethod.SINGLE, MessageType.TEXT, "offline msg", null)
        assertEquals(1, reconnectCalls.get())
        assertEquals(0, sentPackets.size)
        assertEquals(LocalMessageStatus.IN_FLIGHT, repo.getMessageByLocalId(bufferedId)!!.status)

        online.set(true)
        engine.onConnectionOnline()
        delay(30)
        assertEquals(1, sentPackets.size)
        assertEquals("offline msg", sentPackets.first().content)

        engine.shutdown()
        repo.close()
    }

    @Test
    fun permanentSequenceHolesAreCrossedInOneStepWithoutLoopingOrUnreadInflation() = runBlocking {
        val repo = newRepo()
        val cid = "S:100_200"
        val syncCalls = AtomicInteger(0)

        // Seed session at syncedSeq = 100, readSeq = 100
        repo.upsertSession(
            SessionSnapshot(
                id = 10L,
                userId = 100L,
                receiverUserId = 200L,
                conversationId = cid,
                deliveryMethod = DeliveryMethod.SINGLE,
                name = "Bob",
                avatar = null,
                lastMsgType = MessageType.TEXT,
                lastMsgContent = "msg 100",
                lastMsgUserName = "Bob",
                lastMsgTime = 1000L,
                unreadCount = 0,
                syncedSeq = 100L,
                maxKnownSeq = 100L,
                readSeq = 100L,
                historyExhausted = false,
                isPinned = false,
                isMuted = false,
                deletedBoundarySeq = 0L,
                updatedAt = 1000L,
            ),
        )

        // Mock server: 101 is a PERMANENT HOLE (DB rollback), 102 exists; 103..499 are PERMANENT HOLES, 500 exists
        val serverMessages = listOf(
            MessageInfo(id = 1002L, senderUserId = 200L, receiverUserId = 100L, conversationId = cid, seq = 102L, type = 1, content = "msg 102", sendTime = 2000L, deliveryMethod = DeliveryMethod.SINGLE),
            MessageInfo(id = 1500L, senderUserId = 200L, receiverUserId = 100L, conversationId = cid, seq = 500L, type = 1, content = "msg 500", sendTime = 5000L, deliveryMethod = DeliveryMethod.SINGLE),
        )

        val mockEngine = MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/sync") -> {
                    syncCalls.incrementAndGet()
                    val afterSeq = req.url.parameters["afterSeq"]?.toLong() ?: 0L
                    val page = serverMessages.filter { (it.seq ?: 0L) > afterSeq }
                    val payload = json.encodeToString(
                        ApiResult.serializer(ListSerializer(MessageInfo.serializer())),
                        ApiResult(code = 0, data = page),
                    )
                    respond(payload, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                }
                path.contains("/userMessage/") -> {
                    val payload = json.encodeToString(
                        ApiResult.serializer(MessagePageDto.serializer()),
                        ApiResult(code = 0, data = MessagePageDto(list = emptyList(), total = 0, hasNextPage = false)),
                    )
                    respond(payload, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                }
                else -> respond("""{"code":0,"data":null}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            }
        }

        val authManager = AuthSessionManager().apply { setSession(100L, TokenPair("t", "r")) }
        val apiClient = ImtpApiClient("http://mock", createPlatformHttpClient(mockEngine), authManager)
        val syncEngine = SyncEngine(
            scope = this,
            config = ImtpConfig(apiBaseUrl = "http://mock", gapSyncDebounceMs = 50L, syncPageSize = 100),
            repository = repo,
            apiClient = apiClient,
            currentUserIdProvider = { 100L },
        )

        // Real-time push arrives with seq=500 (huge sparse jump from 100 -> 500 with permanent holes 101 and 103..499!)
        syncEngine.onRealtimeChatPacket(
            ChatMessagePacket(
                messageType = MessageType.TEXT,
                content = "msg 500",
                sender = 200L,
                receiver = 100L,
                ackId = 0L,
                msgId = 1500L,
                seq = 500L,
                timestamp = 5000L,
            ),
        )

        // UI renders msg 500 IMMEDIATELY without blocking on preceding holes
        val timelineBeforeSync = repo.observeTimeline(cid, 50).first()
        assertEquals(1, timelineBeforeSync.size)
        assertEquals(500L, timelineBeforeSync.first().seq)

        // Run delta sync -> ONE single /sync call fetches [102, 500] (< limit=100),
        // permanently crosses all 398 empty holes and advances syncedSeq straight to 500!
        syncEngine.syncConversationGapNow(cid)
        assertEquals(1, syncCalls.get())

        val sessionAfter = repo.getSessionByConversationId(cid)!!
        assertEquals(500L, sessionAfter.syncedSeq)
        assertEquals(500L, sessionAfter.maxKnownSeq)
        // Unread count MUST be 2 (actual messages 102 & 500), NEVER 500 - 100 = 400!
        assertEquals(2, sessionAfter.unreadCount)

        val timelineAfterSync = repo.observeTimeline(cid, 50).first()
        assertEquals(listOf(102L, 500L), timelineAfterSync.map { it.seq })

        // Calling syncConversationGapNow again is a zero-HTTP no-op (no infinite loop on holes!)
        syncEngine.syncConversationGapNow(cid)
        assertEquals(1, syncCalls.get())

        // Simulate restart with a tail hole (syncedSeq = 510 even though max local msg is 500):
        // calibrateSessionsOnStartup MUST NOT roll back syncedSeq!
        repo.updateSessionCursors(cid, syncedSeq = 510L, maxKnownSeq = 510L, readSeq = 100L)
        repo.calibrateSessionsOnStartup()
        assertEquals(510L, repo.getSessionByConversationId(cid)!!.syncedSeq)

        // Mark read up to 500 -> unread becomes 0 despite holes between 100 and 500
        syncEngine.markRead(cid, 500L)
        val afterRead = repo.getSessionByConversationId(cid)!!
        assertEquals(500L, afterRead.readSeq)
        assertEquals(0, afterRead.unreadCount)

        // History exhaustion when seq=1 itself is a hole: server returns < limit -> exhausted=true
        val older = syncEngine.loadOlder(cid, beforeSeq = 102L, limit = 20)
        assertFalse(older.hasMore)
        assertTrue(repo.getSessionByConversationId(cid)!!.historyExhausted)

        // Multi-device SESSION_DELETE notification cleans up local session & messages
        syncEngine.onSystemNotifyPacket(
            SystemNotifyPacket(
                notifyType = SystemNotifyType.SESSION_DELETE,
                content = """{"sessionId":10,"conversationId":"$cid","deletedBoundarySeq":510}""",
                sender = 0L,
                receiver = 100L,
            ),
        )
        assertNull(repo.getSessionByConversationId(cid))

        syncEngine.shutdown()
        repo.close()
    }

    @Test
    fun outOfOrderPushReconcilesContiguouslyAndLateCommitRescanDoesNotRollbackSyncedSeq() = runBlocking {
        val repo = newRepo()
        val cid = "S:100_200"
        val syncCalls = AtomicInteger(0)

        repo.upsertSession(
            SessionSnapshot(
                id = 20L, userId = 100L, receiverUserId = 200L, conversationId = cid,
                deliveryMethod = DeliveryMethod.SINGLE, name = "Bob", avatar = null,
                lastMsgType = null, lastMsgContent = null, lastMsgUserName = null,
                lastMsgTime = 0L, unreadCount = 0, syncedSeq = 100L, maxKnownSeq = 100L,
                readSeq = 100L, historyExhausted = false, isPinned = false, isMuted = false,
                deletedBoundarySeq = 0L, updatedAt = 0L,
            ),
        )

        val mockEngine = MockEngine { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/sync") -> {
                    syncCalls.incrementAndGet()
                    respond("""{"code":0,"data":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                }
                else -> {
                    // Late-committed msg 105 appears during recent-window rescan even though syncedSeq is already 106
                    val lateMsg = MessageInfo(
                        id = 2105L, senderUserId = 200L, receiverUserId = 100L, conversationId = cid,
                        seq = 105L, type = 1, content = "late commit 105", sendTime = 3000L, deliveryMethod = DeliveryMethod.SINGLE,
                    )
                    val payload = json.encodeToString(
                        ApiResult.serializer(MessagePageDto.serializer()),
                        ApiResult(code = 0, data = MessagePageDto(list = listOf(lateMsg), total = 1, hasNextPage = false)),
                    )
                    respond(payload, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                }
            }
        }

        val authManager = AuthSessionManager().apply { setSession(100L, TokenPair("t", "r")) }
        val apiClient = ImtpApiClient("http://mock", createPlatformHttpClient(mockEngine), authManager)
        val syncEngine = SyncEngine(
            scope = this,
            config = ImtpConfig(apiBaseUrl = "http://mock", gapSyncDebounceMs = 150L),
            repository = repo,
            apiClient = apiClient,
            currentUserIdProvider = { 100L },
        )

        // 102 arrives first, then 101 arrives 20ms later -> locally reconciles 100->102 with ZERO /sync calls!
        syncEngine.onRealtimeChatPacket(ChatMessagePacket(MessageType.TEXT, "102", null, 200L, 100L, 0L, false, 2102L, 102L, 1002L))
        assertEquals(100L, repo.getSessionByConversationId(cid)!!.syncedSeq)
        delay(20)
        syncEngine.onRealtimeChatPacket(ChatMessagePacket(MessageType.TEXT, "101", null, 200L, 100L, 0L, false, 2101L, 101L, 1001L))
        delay(220)
        assertEquals(102L, repo.getSessionByConversationId(cid)!!.syncedSeq)
        assertEquals(0, syncCalls.get())

        // Advance syncedSeq to 106 (simulating 105 was skipped due to late DB commit)
        repo.updateSessionCursors(cid, syncedSeq = 106L, maxKnownSeq = 106L, readSeq = 100L)
        syncEngine.rescanRecentWindow(cid)
        assertEquals(106L, repo.getSessionByConversationId(cid)!!.syncedSeq)
        assertNotNull(repo.getMessageByMsgId(2105L))

        syncEngine.shutdown()
        repo.close()
    }
}
