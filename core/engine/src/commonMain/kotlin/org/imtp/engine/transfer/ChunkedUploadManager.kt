package org.imtp.engine.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.imtp.engine.FileSource
import org.imtp.engine.ImtpLogger
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.TransferRole
import org.imtp.engine.TransferSnapshot
import org.imtp.engine.TransferStatus
import org.imtp.engine.http.ImtpApiClient
import org.imtp.engine.platformMd5Hex
import org.imtp.engine.storage.ChatRepository
import org.imtp.protocol.dto.FileInfoDto

/**
 * Chunked & Simple File Upload Manager strictly compatible with current /api/file server endpoints:
 * - Optional MD5 instant-upload check (/api/file/check/{md5})
 * - Small files (<= 5 MiB) -> /api/file/upload/simple
 * - Larger files -> sequential 5 MiB chunks (/uploadId -> /upload/chunk -> /upload/progress -> /accessUrl)
 * - Safe recovery: checks accessUrl first, then verifies server uploadedChunkCount == local confirmed count;
 *   otherwise cleanly re-creates uploadId to avoid misinterpreting chunk counts as generic random-resume.
 * - Decoupled MAIN / THUMB roles persisted in upload_tasks.
 */
class ChunkedUploadManager(
    private val repository: ChatRepository,
    private val apiClient: ImtpApiClient,
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE,
    private val simpleUploadThresholdBytes: Long = DEFAULT_CHUNK_SIZE.toLong(),
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    private val stateMutex = Mutex()
    private val snapshots = MutableStateFlow<Map<String, TransferSnapshot>>(emptyMap())
    private val pausedTasks = mutableSetOf<String>()

    fun observeTransfer(taskId: String): Flow<TransferSnapshot?> =
        snapshots.map { it[taskId] }

    suspend fun pauseUpload(taskId: String) {
        stateMutex.withLock { pausedTasks.add(taskId) }
        updateSnapshotStatus(taskId, TransferStatus.PAUSED)
    }

    suspend fun resumeUpload(taskId: String) {
        stateMutex.withLock { pausedTasks.remove(taskId) }
    }

    suspend fun upload(
        localId: Long,
        role: TransferRole,
        source: FileSource,
    ): String {
        val taskId = "${localId}_${role.name}"
        val totalSize = source.size
        val totalChunk = if (totalSize <= 0L) 1 else ((totalSize + chunkSizeBytes - 1) / chunkSizeBytes).toInt()
        val uploadedChunks = mutableSetOf<Int>()

        // Check existing persisted task for safe recovery
        val existingTask = repository.getUploadTaskById(taskId)
        if (existingTask?.status == TransferStatus.COMPLETED.name && !existingTask.remote_url.isNullOrBlank()) {
            publishSnapshot(
                TransferSnapshot(
                    taskId = taskId,
                    localId = localId,
                    role = role,
                    size = totalSize,
                    uploadedBytes = totalSize,
                    progress = 1f,
                    status = TransferStatus.COMPLETED,
                    remoteUrl = existingTask.remote_url,
                ),
            )
            return existingTask.remote_url
        }

        // 1. Optional MD5 check for small/medium files (<= 20 MiB)
        var md5: String? = existingTask?.fingerprint
        if (md5 == null && totalSize in 1..(20L * 1024L * 1024L)) {
            val allBytes = source.readRange(0L, totalSize.toInt())
            md5 = platformMd5Hex(allBytes)
            val md5Check = runCatching { apiClient.checkFileMd5(md5) }.getOrNull()
            val instantUrl = md5Check?.accessUrl
            if (md5Check != null && md5Check.found && !instantUrl.isNullOrBlank()) {
                persistAndComplete(taskId, localId, role, source, md5, null, totalChunk, setOf(0), instantUrl)
                return instantUrl
            }

            // 2. Small file simple upload
            if (totalSize <= simpleUploadThresholdBytes) {
                persistState(taskId, localId, role, source, md5, null, totalChunk, emptySet(), TransferStatus.UPLOADING, null)
                val url = apiClient.uploadSimpleFile(source.name, source.mime, allBytes)
                persistAndComplete(taskId, localId, role, source, md5, null, 1, setOf(0), url)
                return url
            }
        }

        // 3. Large file sequential chunked upload (strictly compatible with current server)
        var uploadId: String? = existingTask?.upload_id
        if (!uploadId.isNullOrBlank()) {
            // Safe recovery step 1: check if server already finalized accessUrl
            val finalizedUrl = runCatching { apiClient.getAccessUrl(uploadId) }.getOrNull()
            if (!finalizedUrl.isNullOrBlank()) {
                persistAndComplete(taskId, localId, role, source, md5, uploadId, totalChunk, (0 until totalChunk).toSet(), finalizedUrl)
                return finalizedUrl
            }
            // Safe recovery step 2: verify server chunk count strictly equals locally confirmed contiguous count
            val progress = runCatching { apiClient.getUploadProgress(uploadId) }.getOrNull()
            val localCount = uploadedChunks.size
            if (progress == null || progress.uploadedChunkCount != localCount) {
                logger.info("Upload", "Resetting uploadId for task=$taskId due to chunk count mismatch")
                uploadId = null
                uploadedChunks.clear()
            }
        }

        if (uploadId.isNullOrBlank()) {
            uploadId = apiClient.createUploadId(
                FileInfoDto(
                    filename = source.name,
                    fileType = source.mime,
                    totalSize = totalSize,
                    totalChunk = totalChunk,
                    chunkSize = chunkSizeBytes,
                ),
            )
        }

        persistState(taskId, localId, role, source, md5, uploadId, totalChunk, uploadedChunks, TransferStatus.UPLOADING, null)

        try {
            for (chunkIndex in 0 until totalChunk) {
                if (chunkIndex in uploadedChunks) continue
                val isPaused = stateMutex.withLock { taskId in pausedTasks }
                if (isPaused) {
                    persistState(taskId, localId, role, source, md5, uploadId, totalChunk, uploadedChunks, TransferStatus.PAUSED, null)
                    throw CancellationException("Upload paused by user: $taskId")
                }

                val offset = chunkIndex.toLong() * chunkSizeBytes.toLong()
                val remaining = (totalSize - offset).coerceAtMost(chunkSizeBytes.toLong()).toInt()
                val chunkBytes = source.readRange(offset, remaining)

                apiClient.uploadChunk(
                    uploadId = uploadId,
                    totalSize = totalSize,
                    totalChunk = totalChunk,
                    chunkSize = chunkSizeBytes,
                    chunkIndex = chunkIndex,
                    chunkBytes = chunkBytes,
                )
                uploadedChunks.add(chunkIndex)
                persistState(taskId, localId, role, source, md5, uploadId, totalChunk, uploadedChunks, TransferStatus.UPLOADING, null)
            }

            val accessUrl = apiClient.getAccessUrl(uploadId)
            persistAndComplete(taskId, localId, role, source, md5, uploadId, totalChunk, uploadedChunks, accessUrl)
            return accessUrl
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            persistState(taskId, localId, role, source, md5, uploadId, totalChunk, uploadedChunks, TransferStatus.FAILED, null, e.message)
            throw e
        }
    }

    private suspend fun persistAndComplete(
        taskId: String,
        localId: Long,
        role: TransferRole,
        source: FileSource,
        fingerprint: String?,
        uploadId: String?,
        totalChunk: Int,
        uploadedChunks: Set<Int>,
        remoteUrl: String,
    ) {
        persistState(
            taskId = taskId,
            localId = localId,
            role = role,
            source = source,
            fingerprint = fingerprint,
            uploadId = uploadId,
            totalChunk = totalChunk,
            uploadedChunks = uploadedChunks,
            status = TransferStatus.COMPLETED,
            remoteUrl = remoteUrl,
        )
    }

    private suspend fun persistState(
        taskId: String,
        localId: Long,
        role: TransferRole,
        source: FileSource,
        fingerprint: String?,
        uploadId: String?,
        totalChunk: Int,
        uploadedChunks: Set<Int>,
        status: TransferStatus,
        remoteUrl: String?,
        errorMessage: String? = null,
    ) {
        repository.upsertUploadTask(
            taskId = taskId,
            localId = localId,
            role = role,
            sourceRef = source.sourceRef,
            fingerprint = fingerprint,
            size = source.size,
            mime = source.mime,
            uploadId = uploadId,
            chunkSize = chunkSizeBytes,
            totalChunk = totalChunk,
            uploadedChunks = uploadedChunks,
            status = status,
            attempt = 0,
            nextRetryAt = 0L,
            remoteUrl = remoteUrl,
        )
        val uploadedBytes = if (status == TransferStatus.COMPLETED) {
            source.size
        } else {
            (uploadedChunks.size.toLong() * chunkSizeBytes.toLong()).coerceAtMost(source.size)
        }
        val progress = if (source.size <= 0L) 1f else (uploadedBytes.toFloat() / source.size.toFloat()).coerceIn(0f, 1f)
        publishSnapshot(
            TransferSnapshot(
                taskId = taskId,
                localId = localId,
                role = role,
                size = source.size,
                uploadedBytes = uploadedBytes,
                progress = progress,
                status = status,
                remoteUrl = remoteUrl,
                errorMessage = errorMessage,
            ),
        )
    }

    private suspend fun updateSnapshotStatus(taskId: String, status: TransferStatus) {
        stateMutex.withLock {
            val current = snapshots.value[taskId] ?: return
            snapshots.value = snapshots.value + (taskId to current.copy(status = status))
        }
    }

    private suspend fun publishSnapshot(snapshot: TransferSnapshot) {
        stateMutex.withLock {
            snapshots.value = snapshots.value + (snapshot.taskId to snapshot)
        }
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE: Int = 5 * 1024 * 1024 // 5 MiB
    }
}
