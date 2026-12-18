package org.imtp.engine

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.imtp.engine.auth.AuthSessionManager
import org.imtp.engine.call.CallStateMachine
import org.imtp.engine.contacts.ContactEngine
import org.imtp.engine.http.ImtpApiClient
import org.imtp.engine.media.DiskCacheLruPruner
import org.imtp.engine.media.ImageCacheManager
import org.imtp.engine.media.ProgressiveMediaCache
import org.imtp.engine.settings.SettingsEngine
import org.imtp.engine.storage.ChatRepository
import org.imtp.engine.storage.MediaCacheRecord
import org.imtp.engine.transfer.ChunkedUploadManager
import org.imtp.engine.util.PinyinIndex
import org.imtp.protocol.dto.ApiResult
import org.imtp.protocol.dto.FileMd5CheckVo
import org.imtp.protocol.dto.FileUploadChunkVo
import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.dto.UserFriendInfo
import org.imtp.protocol.dto.UserGroupInfo
import org.imtp.protocol.enums.CallStatus
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.enums.SignalingType
import org.imtp.protocol.packet.SignalingPacket
import org.imtp.protocol.util.ProtocolJson
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MediaTransferContactsCallTest {

    private val json = ProtocolJson.instance

    @Test
    fun imageCacheMagicDetectionNegativeCacheAndDiskReuse(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("imtp-img-test").toFile()
        val repo = ChatRepository(createPlatformSqlDriverFactory(), ":memory:")
        val downloads = AtomicInteger(0)
        // Valid PNG magic header
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)

        val mockEngine = MockEngine { req ->
            downloads.incrementAndGet()
            when {
                req.url.encodedPath.contains("good") ->
                    respond(pngBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                else ->
                    respond("not found", HttpStatusCode.NotFound)
            }
        }
        val auth = AuthSessionManager().apply { setSession(1L, TokenPair("t", "r")) }
        val api = ImtpApiClient("http://mock", createPlatformHttpClient(mockEngine), auth)
        val cache = ImageCacheManager({ tempDir.absolutePath }, repo, api)

        val r1 = cache.resolveImage("http://mock/good.img", ImageBucket.THUMBNAIL_320)
        assertTrue(r1.localPath.endsWith(".png"))
        assertEquals("image/png", r1.mime)
        assertEquals(1, downloads.get())

        // Original preview reuses same disk file -> ZERO duplicate downloads!
        val r2 = cache.resolveImage("http://mock/good.img", ImageBucket.ORIGINAL)
        assertEquals(r1.localPath, r2.localPath)
        assertEquals(1, downloads.get())

        // 404 enters negative cache -> second attempt throws without hitting network
        assertFailsWith<IllegalStateException> { cache.resolveImage("http://mock/missing.img") }
        assertEquals(2, downloads.get())
        assertFailsWith<IllegalStateException> { cache.resolveImage("http://mock/missing.img") }
        assertEquals(2, downloads.get())

        repo.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun progressiveMediaCacheSingleStreamSeekPassthroughAndLockFreeCommit(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("imtp-video-test").toFile()
        val repo = ChatRepository(createPlatformSqlDriverFactory(), ":memory:")
        val fullGetCount = AtomicInteger(0)
        val rangeGetCount = AtomicInteger(0)

        // 200 KiB deterministic video payload
        val payload = ByteArray(200 * 1024) { idx -> (idx % 251).toByte() }
        val mockEngine = MockEngine { req ->
            val range = req.headers[HttpHeaders.Range]
            if (range != null && range.startsWith("bytes=")) {
                rangeGetCount.incrementAndGet()
                val parts = range.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                val slice = payload.copyOfRange(start, end + 1)
                respond(
                    slice,
                    HttpStatusCode.PartialContent,
                    headersOf(
                        HttpHeaders.ContentType to listOf("video/mp4"),
                        HttpHeaders.ContentLength to listOf(slice.size.toString()),
                    ),
                )
            } else {
                fullGetCount.incrementAndGet()
                respond(
                    payload,
                    HttpStatusCode.OK,
                    headersOf(
                        HttpHeaders.ContentType to listOf("video/mp4"),
                        HttpHeaders.ContentLength to listOf(payload.size.toString()),
                    ),
                )
            }
        }

        val auth = AuthSessionManager().apply { setSession(1L, TokenPair("t", "r")) }
        val api = ImtpApiClient("http://mock", createPlatformHttpClient(mockEngine), auth)
        val cache = ProgressiveMediaCache(this, { tempDir.absolutePath }, repo, api)

        // Two concurrent readers share ONE single upstream GET
        val h1 = cache.open("http://mock/video.mp4")
        val h2 = cache.open("http://mock/video.mp4")

        val head1 = h1.read(0, 1024)
        assertContentEquals(payload.copyOfRange(0, 1024), head1)
        val head2 = h2.read(0, 1024)
        assertContentEquals(payload.copyOfRange(0, 1024), head2)

        // Wait for download to finish & commit EVEN WHILE h1 and h2 remain open (Windows lock-free commit!)
        var waited = 0
        while (!h1.isComplete && waited < 3_000) {
            delay(20)
            waited += 20
        }
        assertTrue(h1.isComplete)
        assertNotNull(h1.localFilePath)
        assertEquals(1, fullGetCount.get())

        val tail = h1.read(payload.size.toLong() - 512L, 512)
        assertContentEquals(payload.copyOfRange(payload.size - 512, payload.size), tail)

        h1.close()
        h2.close()
        delay(50)

        // Next open hits committed local disk directly -> still only 1 upstream GET total!
        val h3 = cache.open("http://mock/video.mp4")
        assertTrue(h3.isComplete)
        assertContentEquals(payload.copyOfRange(4096, 5120), h3.read(4096, 1024))
        assertEquals(1, fullGetCount.get())
        h3.close()

        // Test LRU Pruner
        val pruner = DiskCacheLruPruner({ tempDir.absolutePath }, { 1L }, repo)
        assertTrue(pruner.calculateDiskCacheBytes() >= payload.size.toLong())
        // Add artificial older 2 MiB entry so total exceeds 1 MiB limit and triggers prune to <= 85%
        repo.upsertMediaCache(
            MediaCacheRecord("old-key", "http://mock/old", "IMAGE", "images/old.bin", 2L * 1024L * 1024L, "image/png", 10L, 10L),
        )
        val reclaimed = pruner.pruneIfNeeded()
        assertTrue(reclaimed >= 2L * 1024L * 1024L)

        cache.shutdown()
        repo.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun chunkedUploadHandlesMd5InstantSimpleAndMultiChunk(): Unit = runBlocking {
        val repo = ChatRepository(createPlatformSqlDriverFactory(), ":memory:")
        val uploadedChunkIndices = CopyOnWriteArrayList<Int>()
        val tempFile = Files.createTempFile("imtp-chunk-test", ".bin").toFile()
        val largeBytes = ByteArray(2500) { (it % 127).toByte() }
        tempFile.writeBytes(largeBytes)

        val mockEngine = MockEngine { req ->
            val path = req.url.encodedPath
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            when {
                path.startsWith("/api/file/check/") -> {
                    val body = json.encodeToString(
                        ApiResult.serializer(FileMd5CheckVo.serializer()),
                        ApiResult(code = 0, data = FileMd5CheckVo(found = false)),
                    )
                    respond(body, HttpStatusCode.OK, jsonHeaders)
                }
                path == "/api/file/uploadId" -> {
                    respond("""{"code":0,"data":"upload-xyz-123"}""", HttpStatusCode.OK, jsonHeaders)
                }
                path == "/api/file/upload/chunk" -> {
                    val idx = uploadedChunkIndices.size
                    uploadedChunkIndices.add(idx)
                    val body = json.encodeToString(
                        ApiResult.serializer(FileUploadChunkVo.serializer()),
                        ApiResult(code = 0, data = FileUploadChunkVo("upload-xyz-123", idx, 1000L, "etag-$idx")),
                    )
                    respond(body, HttpStatusCode.OK, jsonHeaders)
                }
                path == "/api/file/accessUrl" -> {
                    respond("""{"code":0,"data":"https://cdn.imtp.local/files/upload-xyz-123.bin"}""", HttpStatusCode.OK, jsonHeaders)
                }
                else -> respond("""{"code":0,"data":"https://cdn.imtp.local/simple.bin"}""", HttpStatusCode.OK, jsonHeaders)
            }
        }

        val auth = AuthSessionManager().apply { setSession(1L, TokenPair("t", "r")) }
        val api = ImtpApiClient("http://mock", createPlatformHttpClient(mockEngine), auth)
        // Use 1000-byte chunk size & 500-byte simple threshold so 2500B file splits into 3 chunks
        val uploader = ChunkedUploadManager(repo, api, chunkSizeBytes = 1000, simpleUploadThresholdBytes = 500)

        val url = uploader.upload(localId = 888L, role = TransferRole.MAIN, source = JvmFileSource(tempFile, "application/octet-stream"))
        assertEquals("https://cdn.imtp.local/files/upload-xyz-123.bin", url)
        assertEquals(3, uploadedChunkIndices.size)

        // Second upload for same (localId, role) returns cached completed URL immediately
        val cachedUrl = uploader.upload(localId = 888L, role = TransferRole.MAIN, source = JvmFileSource(tempFile))
        assertEquals(url, cachedUrl)
        assertEquals(3, uploadedChunkIndices.size)

        tempFile.delete()
        repo.close()
    }

    @Test
    fun contactsPinyinSearchCallStateMachineIsolationAndSettingsMigration(): Unit = runBlocking {
        // 1. Pinyin & Contacts
        assertEquals("Z", PinyinIndex.initialLetter("张三"))
        assertEquals("A", PinyinIndex.initialLetter("alice"))
        assertEquals("#", PinyinIndex.initialLetter("12345"))
        assertTrue(PinyinIndex.matches("张三", "zs"))

        val tempDir1 = Files.createTempDirectory("imtp-data-dir1").toFile()
        val tempDir2 = Files.createTempDirectory("imtp-data-dir2").toFile()
        val dbFile1 = File(tempDir1, "u_100.db")
        val repo = ChatRepository(createPlatformSqlDriverFactory(), dbFile1.absolutePath)

        val mockEngine = MockEngine { req ->
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            if (req.url.encodedPath.contains("userFriend")) {
                val payload = json.encodeToString(
                    ApiResult.serializer(ListSerializer(UserFriendInfo.serializer())),
                    ApiResult(
                        code = 0,
                        data = listOf(
                            UserFriendInfo(id = 201L, account = "zs", nickname = "张三"),
                            UserFriendInfo(id = 202L, account = "bob", nickname = "Bob"),
                        ),
                    ),
                )
                respond(payload, HttpStatusCode.OK, jsonHeaders)
            } else {
                val payload = json.encodeToString(
                    ApiResult.serializer(ListSerializer(UserGroupInfo.serializer())),
                    ApiResult(code = 0, data = emptyList()),
                )
                respond(payload, HttpStatusCode.OK, jsonHeaders)
            }
        }
        val auth = AuthSessionManager().apply { setSession(100L, TokenPair("t", "r")) }
        val api = ImtpApiClient("http://mock", createPlatformHttpClient(mockEngine), auth)
        val contacts = ContactEngine(repo, api) { 100L }
        contacts.syncContacts()
        val found = contacts.searchContacts("zs")
        assertEquals(1, found.size)
        assertEquals("张三", found.first().nickname)

        // 2. CallStateMachine: active lock + auto BUSY + cross-conversation isolation + call record
        val sentSignals = CopyOnWriteArrayList<SignalingPacket>()
        val callRecords = CopyOnWriteArrayList<Pair<String, MessageMetadata>>()
        val callMachine = CallStateMachine(
            scope = this,
            currentUserIdProvider = { 100L },
            sendSignaling = { pkt -> sentSignals.add(pkt); true },
            onPersistCallRecord = { cid, _, _, meta -> callRecords.add(cid to meta) },
        )

        assertTrue(callMachine.startOutgoing("S:100_200", 200L, isVideo = true))
        assertEquals(CallPhase.OUTGOING_RINGING, callMachine.callState.value.phase)
        assertEquals(SignalingType.PRE_OFFER, sentSignals.last().signalingType)

        // Third-party PRE_OFFER while busy -> auto-replies BUSY without altering active call
        callMachine.onIncomingSignaling(SignalingPacket(SignalingType.PRE_OFFER, "VOICE", sender = 300L, receiver = 100L))
        assertEquals(SignalingType.BUSY, sentSignals.last().signalingType)
        assertEquals(300L, sentSignals.last().receiver)
        assertEquals("S:100_200", callMachine.callState.value.conversationId)

        // Non-active conversation CLOSE MUST be ignored (no cross-session hangup!)
        callMachine.onIncomingSignaling(SignalingPacket(SignalingType.CLOSE, null, sender = 300L, receiver = 100L))
        assertEquals(CallPhase.OUTGOING_RINGING, callMachine.callState.value.phase)

        // Active peer ANSWER -> IN_CALL -> hangUp emits COMPLETED call record
        callMachine.onIncomingSignaling(SignalingPacket(SignalingType.ANSWER, "sdp-answer", sender = 200L, receiver = 100L))
        assertEquals(CallPhase.IN_CALL, callMachine.callState.value.phase)
        callMachine.hangUp(sendClose = true)
        assertEquals(CallPhase.IDLE, callMachine.callState.value.phase)
        assertEquals(1, callRecords.size)
        assertEquals(CallStatus.COMPLETED, callRecords.first().second.callStatus)

        // 3. Settings & Safe Directory Migration (WAL checkpoint -> close -> move -> reopen -> data intact)
        val settings = SettingsEngine(repo, ImtpSettings(dataDir = tempDir1.absolutePath)) { "u_100.db" }
        settings.updateSettings { it.copy(maxCacheSizeMb = 1024L) }
        settings.migrateDataDir(tempDir2.absolutePath)
        assertTrue(File(tempDir2, "u_100.db").exists())
        // Contacts persisted before migration are still readable after migration!
        assertEquals(1, contacts.searchContacts("zs").size)
        assertEquals(1024L, settings.observeSettings().value.maxCacheSizeMb)

        repo.close()
        // Re-open the migrated existing SQLite database file to verify zero "table already exists" crash!
        val reopenedRepo = ChatRepository(createPlatformSqlDriverFactory(), File(tempDir2, "u_100.db").absolutePath)
        assertEquals(2, reopenedRepo.getAllContacts().size)
        assertTrue(reopenedRepo.getAllContacts().any { it.nickname == "张三" })
        reopenedRepo.close()

        tempDir1.deleteRecursively()
        tempDir2.deleteRecursively()
    }
}
