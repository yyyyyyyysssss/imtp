package org.imtp.engine.http

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.delay
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.imtp.engine.ImtpLogger
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.TokenPair
import org.imtp.engine.auth.AuthSessionManager
import org.imtp.engine.auth.TokenRefreshResult
import org.imtp.protocol.dto.ApiResult
import org.imtp.protocol.dto.BatchSyncRequest
import org.imtp.protocol.dto.BatchSyncResponse
import org.imtp.protocol.dto.FileInfoDto
import org.imtp.protocol.dto.FileMd5CheckVo
import org.imtp.protocol.dto.FileUploadChunkVo
import org.imtp.protocol.dto.FileUploadProgressVo
import org.imtp.protocol.dto.MessageAroundResponse
import org.imtp.protocol.dto.MessageInfo
import org.imtp.protocol.dto.MessagePageDto
import org.imtp.protocol.dto.ServiceEndpointDto
import org.imtp.protocol.dto.SessionReadInfo
import org.imtp.protocol.dto.TokenInfo
import org.imtp.protocol.dto.UserFriendInfo
import org.imtp.protocol.dto.UserGroupInfo
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.dto.UserSessionInfo
import org.imtp.protocol.enums.ClientType
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.util.ProtocolJson

class ApiException(val statusCode: Int, val apiCode: Int?, message: String) : RuntimeException(message)
class AuthExpiredException(message: String) : RuntimeException(message)

@Serializable
private data class LoginRequestDto(
    val username: String,
    val credential: String,
    val clientType: String,
)

@Serializable
private data class CreateSessionRequestDto(
    val receiverUserId: Long,
    val deliveryMethod: String,
)

@Serializable
private data class IdOnlyRequestDto(
    val id: Long,
)

/**
 * Ktor-based REST API client aligned with all existing IMTP API endpoints.
 * Handles Bearer injection, single-flight 401 refresh + retry, and bounded backoff on 5xx/IO failures.
 */
class ImtpApiClient(
    private val baseUrl: String,
    private val httpClient: HttpClient,
    private val authManager: AuthSessionManager,
    private val clientType: ClientType = ClientType.APP,
    private val onAuthExpired: suspend (String) -> Unit = {},
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    private val json = ProtocolJson.instance
    private val normalizedBase = baseUrl.trimEnd('/')

    suspend fun login(username: String, password: String): TokenInfo {
        val bodyStr = json.encodeToString(
            LoginRequestDto.serializer(),
            LoginRequestDto(username = username, credential = password, clientType = clientType.name),
        )
        val resp = httpClient.post("$normalizedBase/login") {
            contentType(ContentType.Application.Json)
            setBody(bodyStr)
        }
        val result = decodeApiResult(resp, TokenInfo.serializer())
        val data = result.data
        if (!result.isSucceed || data == null) {
            throw ApiException(resp.status.value, result.code, result.message ?: "Login failed")
        }
        return data
    }

    suspend fun refreshToken(refreshToken: String): TokenRefreshResult {
        return try {
            val resp = httpClient.get("$normalizedBase/refreshToken") {
                header(HttpHeaders.Authorization, "Bearer $refreshToken")
            }
            if (resp.status == HttpStatusCode.Unauthorized || resp.status == HttpStatusCode.Forbidden) {
                return TokenRefreshResult.AuthInvalid("Refresh token rejected (${resp.status.value})")
            }
            val result = decodeApiResult(resp, TokenInfo.serializer())
            val data = result.data
            val newAccess = data?.accessToken
            if (result.isSucceed && data != null && !newAccess.isNullOrBlank()) {
                TokenRefreshResult.Refreshed(
                    TokenPair(
                        accessToken = newAccess,
                        refreshToken = data.refreshToken ?: refreshToken,
                        expiration = data.expiration,
                    ),
                )
            } else if (result.code in 4010..4039) {
                TokenRefreshResult.AuthInvalid(result.message ?: "Refresh rejected (code=${result.code})")
            } else {
                TokenRefreshResult.TransientError(result.message ?: "Refresh failed (code=${result.code})")
            }
        } catch (e: Throwable) {
            TokenRefreshResult.TransientError(e.message ?: "Network error during refresh", e)
        }
    }

    suspend fun logout() {
        runCatching {
            executeAuthorizedRaw {
                httpClient.post("$normalizedBase/logout") {
                    applyBearer()
                }
            }
        }
    }

    suspend fun discoverEndpoints(): List<ServiceEndpointDto> {
        val resp = httpClient.get("$normalizedBase/service/discovery")
        val text = resp.bodyAsText()
        return json.decodeFromString(ListSerializer(ServiceEndpointDto.serializer()), text)
    }

    suspend fun fetchCurrentUser(userId: Long): UserInfo {
        return getResult("/api/social/userInfo/$userId", UserInfo.serializer())
    }

    suspend fun fetchUserSessions(
        userId: Long,
        cursorTime: Long? = null,
        cursorId: Long? = null,
        limit: Int = 50,
    ): List<UserSessionInfo> {
        val sb = StringBuilder("/api/social/userSession/$userId?limit=${limit.coerceAtLeast(1)}")
        if (cursorTime != null && cursorId != null) {
            sb.append("&cursorTime=").append(cursorTime).append("&cursorId=").append(cursorId)
        }
        return getResult(sb.toString(), ListSerializer(UserSessionInfo.serializer()))
    }

    suspend fun createUserSession(
        userId: Long,
        receiverUserId: Long,
        deliveryMethod: DeliveryMethod,
    ): Long {
        val body = json.encodeToString(
            CreateSessionRequestDto.serializer(),
            CreateSessionRequestDto(receiverUserId, deliveryMethod.name),
        )
        return postResult("/api/social/userSession/$userId", body, Long.serializer())
    }

    suspend fun deleteUserSession(userId: Long, sessionId: Long): Boolean {
        val body = json.encodeToString(IdOnlyRequestDto.serializer(), IdOnlyRequestDto(sessionId))
        val resp = executeAuthorizedRaw {
            httpClient.delete("$normalizedBase/api/social/userSession/$userId") {
                applyBearer()
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        val result = decodeApiResult(resp, Boolean.serializer())
        return result.isSucceed
    }

    suspend fun markSessionRead(
        userId: Long,
        sessionId: Long?,
        conversationId: String,
        readSeq: Long,
    ): SessionReadInfo? {
        val body = json.encodeToString(
            SessionReadInfo.serializer(),
            SessionReadInfo(sessionId = sessionId, conversationId = conversationId, readSeq = readSeq),
        )
        val resp = executeAuthorizedRaw {
            httpClient.post("$normalizedBase/api/social/userSession/$userId/read") {
                applyBearer()
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        val result = decodeApiResult(resp, SessionReadInfo.serializer())
        return if (result.isSucceed) result.data else null
    }

    suspend fun fetchUserFriends(userId: Long): List<UserFriendInfo> {
        return getResult("/api/social/userFriend/$userId", ListSerializer(UserFriendInfo.serializer()))
    }

    suspend fun fetchUserGroups(userId: Long): List<UserGroupInfo> {
        return getResult("/api/social/userGroup/$userId", ListSerializer(UserGroupInfo.serializer()))
    }

    suspend fun fetchMessages(
        userId: Long,
        sessionId: Long,
        beforeSeq: Long? = null,
        prevMsgId: Long? = null,
        pageSize: Int = 20,
    ): MessagePageDto {
        val sb = StringBuilder("/api/social/userMessage/$userId?sessionId=$sessionId&pageNum=1&pageSize=$pageSize")
        if (beforeSeq != null && beforeSeq > 0) {
            sb.append("&beforeSeq=").append(beforeSeq)
        } else if (prevMsgId != null && prevMsgId > 0) {
            sb.append("&prevMsgId=").append(prevMsgId)
        }
        return getResult(sb.toString(), MessagePageDto.serializer())
    }

    suspend fun syncMessages(
        userId: Long,
        conversationId: String,
        afterSeq: Long,
        limit: Int = 100,
    ): List<MessageInfo> {
        val encoded = conversationId.encodeURLParameter()
        val path = "/api/social/userMessage/$userId/sync?conversationId=$encoded&afterSeq=$afterSeq&limit=$limit"
        return getResult(path, ListSerializer(MessageInfo.serializer()))
    }

    suspend fun batchSyncMessages(userId: Long, request: BatchSyncRequest): BatchSyncResponse {
        val body = json.encodeToString(BatchSyncRequest.serializer(), request)
        return postResult("/api/social/userMessage/$userId/sync/batch", body, BatchSyncResponse.serializer())
    }

    suspend fun fetchMessagesAround(
        userId: Long,
        sessionId: Long,
        targetSeq: Long? = null,
        targetMsgId: Long? = null,
        before: Int = 15,
        after: Int = 15,
    ): MessageAroundResponse {
        val sb = StringBuilder(
            "/api/social/userMessage/$userId/around?sessionId=$sessionId&before=${before.coerceAtLeast(0)}&after=${after.coerceAtLeast(0)}",
        )
        if (targetSeq != null && targetSeq > 0) sb.append("&targetSeq=").append(targetSeq)
        if (targetMsgId != null && targetMsgId > 0) sb.append("&targetMsgId=").append(targetMsgId)
        return getResult(sb.toString(), MessageAroundResponse.serializer())
    }

    suspend fun deleteMessage(userId: Long, messageId: Long): Boolean {
        val body = json.encodeToString(IdOnlyRequestDto.serializer(), IdOnlyRequestDto(messageId))
        val resp = executeAuthorizedRaw {
            httpClient.delete("$normalizedBase/api/social/userMessage/$userId") {
                applyBearer()
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        val result = decodeApiResult(resp, Boolean.serializer())
        return result.isSucceed && result.data == true
    }

    // ==================== File Upload APIs ====================

    suspend fun checkFileMd5(md5: String): FileMd5CheckVo {
        return getResult("/api/file/check/$md5", FileMd5CheckVo.serializer())
    }

    suspend fun createUploadId(info: FileInfoDto): String {
        val body = json.encodeToString(FileInfoDto.serializer(), info)
        return postResult("/api/file/uploadId", body, String.serializer())
    }

    suspend fun uploadSimpleFile(fileName: String, mime: String, bytes: ByteArray): String {
        val resp = executeAuthorizedRaw {
            httpClient.post("$normalizedBase/api/file/upload/simple") {
                applyBearer()
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append(
                                "file",
                                bytes,
                                Headers.build {
                                    append(HttpHeaders.ContentType, mime)
                                    append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"")
                                },
                            )
                        },
                    ),
                )
            }
        }
        val result = decodeApiResult(resp, String.serializer())
        val url = result.data
        if (!result.isSucceed || url == null) {
            throw ApiException(resp.status.value, result.code, result.message ?: "Simple upload failed")
        }
        return url
    }

    suspend fun uploadChunk(
        uploadId: String,
        totalSize: Long,
        totalChunk: Int,
        chunkSize: Int,
        chunkIndex: Int,
        chunkBytes: ByteArray,
    ): FileUploadChunkVo? {
        val resp = executeAuthorizedRaw {
            httpClient.post("$normalizedBase/api/file/upload/chunk") {
                applyBearer()
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append("uploadId", uploadId)
                            append("totalSize", totalSize.toString())
                            append("totalChunk", totalChunk.toString())
                            append("chunkSize", chunkSize.toString())
                            append("chunkIndex", chunkIndex.toString())
                            append(
                                "file",
                                chunkBytes,
                                Headers.build {
                                    append(HttpHeaders.ContentType, "application/octet-stream")
                                    append(HttpHeaders.ContentDisposition, "filename=\"chunk_$chunkIndex\"")
                                },
                            )
                        },
                    ),
                )
            }
        }
        val result = decodeApiResult(resp, FileUploadChunkVo.serializer())
        if (!result.isSucceed) {
            throw ApiException(resp.status.value, result.code, result.message ?: "Chunk upload failed")
        }
        return result.data
    }

    suspend fun getUploadProgress(uploadId: String): FileUploadProgressVo {
        return getResult(
            "/api/file/upload/progress?uploadId=${uploadId.encodeURLParameter()}",
            FileUploadProgressVo.serializer(),
        )
    }

    suspend fun getAccessUrl(uploadId: String): String {
        return getResult(
            "/api/file/accessUrl?uploadId=${uploadId.encodeURLParameter()}",
            String.serializer(),
        )
    }

    // ==================== Raw HTTP Helper for Media Downloads ====================

    suspend fun downloadBytes(url: String, rangeHeader: String? = null): HttpResponse {
        val fullUrl = resolveUrl(url)
        return executeAuthorizedRaw {
            httpClient.get(fullUrl) {
                applyBearer()
                if (rangeHeader != null) {
                    header(HttpHeaders.Range, rangeHeader)
                }
            }
        }
    }

    fun resolveUrl(url: String): String {
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        return if (url.startsWith("/")) "$normalizedBase$url" else "$normalizedBase/$url"
    }

    // ==================== Internal Execution with 401 Single-Flight Refresh & Backoff ====================

    private suspend fun <T> getResult(path: String, dataSerializer: KSerializer<T>): T {
        val resp = executeAuthorizedRaw {
            httpClient.get("$normalizedBase$path") {
                applyBearer()
            }
        }
        val result = decodeApiResult(resp, dataSerializer)
        val data = result.data
        if (!result.isSucceed || data == null) {
            throw ApiException(resp.status.value, result.code, result.message ?: "GET $path failed")
        }
        return data
    }

    private suspend fun <T> postResult(
        path: String,
        jsonBody: String,
        dataSerializer: KSerializer<T>,
    ): T {
        val resp = executeAuthorizedRaw {
            httpClient.post("$normalizedBase$path") {
                applyBearer()
                contentType(ContentType.Application.Json)
                setBody(jsonBody)
            }
        }
        val result = decodeApiResult(resp, dataSerializer)
        val data = result.data
        if (!result.isSucceed || data == null) {
            throw ApiException(resp.status.value, result.code, result.message ?: "POST $path failed")
        }
        return data
    }

    private suspend fun executeAuthorizedRaw(
        maxServerRetries: Int = 2,
        call: suspend () -> HttpResponse,
    ): HttpResponse {
        var refreshedOnce = false
        var attempt = 0
        while (true) {
            val tokenBefore = authManager.accessToken()
            val response = try {
                call()
            } catch (e: Throwable) {
                if (attempt < maxServerRetries) {
                    attempt++
                    delay(200L * attempt)
                    continue
                }
                throw e
            }

            if (response.status == HttpStatusCode.Unauthorized && !refreshedOnce) {
                refreshedOnce = true
                when (val refresh = authManager.refreshSingleFlight(tokenBefore) { rt -> refreshToken(rt) }) {
                    is TokenRefreshResult.Refreshed -> continue
                    is TokenRefreshResult.AuthInvalid -> {
                        onAuthExpired(refresh.reason)
                        throw AuthExpiredException(refresh.reason)
                    }
                    is TokenRefreshResult.TransientError -> {
                        throw ApiException(401, null, refresh.reason)
                    }
                }
            }

            if (response.status.value in 500..599 && attempt < maxServerRetries) {
                attempt++
                logger.warn("Http", "Server ${response.status.value}, retrying attempt=$attempt")
                delay(250L * attempt)
                continue
            }
            return response
        }
    }

    private fun HttpRequestBuilder.applyBearer() {
        authManager.accessToken()?.let { token ->
            header(HttpHeaders.Authorization, "Bearer $token")
        }
    }

    private suspend fun <T> decodeApiResult(
        resp: HttpResponse,
        dataSerializer: KSerializer<T>,
    ): ApiResult<T> {
        val text = resp.bodyAsText()
        if (text.isBlank()) {
            return ApiResult(code = if (resp.status.value in 200..299) 0 else -1, message = resp.status.description)
        }
        return json.decodeFromString(ApiResult.serializer(dataSerializer), text)
    }
}
