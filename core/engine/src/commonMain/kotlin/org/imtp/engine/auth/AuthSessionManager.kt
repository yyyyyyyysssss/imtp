package org.imtp.engine.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.imtp.engine.ImtpLogger
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.TokenPair
import kotlin.concurrent.Volatile

sealed interface TokenRefreshResult {
    data class Refreshed(val tokens: TokenPair) : TokenRefreshResult
    data class AuthInvalid(val reason: String) : TokenRefreshResult
    data class TransientError(val reason: String, val cause: Throwable? = null) : TokenRefreshResult
}

/**
 * Coordinates JWT tokens and guarantees Single-Flight Token Refresh across HTTP 401
 * and TCP AUTHORIZATION_RES(false), preventing concurrent refresh token rotation conflicts.
 */
class AuthSessionManager(
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    private val refreshMutex = Mutex()
    private var inflightRefresh: CompletableDeferred<TokenRefreshResult>? = null

    @Volatile
    private var currentTokens: TokenPair? = null

    @Volatile
    var accountId: Long = 0L
        private set

    fun setSession(accountId: Long, tokens: TokenPair) {
        this.accountId = accountId
        this.currentTokens = tokens
    }

    fun currentTokens(): TokenPair? = currentTokens

    fun accessToken(): String? = currentTokens?.accessToken

    fun refreshToken(): String? = currentTokens?.refreshToken

    fun clear() {
        currentTokens = null
        accountId = 0L
    }

    /**
     * Single-flight token refresh. If [failedAccessToken] no longer matches the active token
     * (meaning another caller already refreshed it), returns the updated token immediately.
     */
    suspend fun refreshSingleFlight(
        failedAccessToken: String?,
        refresher: suspend (refreshToken: String) -> TokenRefreshResult,
    ): TokenRefreshResult {
        var isOwner = false
        val deferred: CompletableDeferred<TokenRefreshResult> = refreshMutex.withLock {
            val latest = currentTokens
            if (latest == null) {
                return TokenRefreshResult.AuthInvalid("No active session tokens")
            }
            if (failedAccessToken != null && latest.accessToken != failedAccessToken) {
                return TokenRefreshResult.Refreshed(latest)
            }
            val existing = inflightRefresh
            if (existing != null && existing.isActive) {
                existing
            } else {
                isOwner = true
                CompletableDeferred<TokenRefreshResult>().also { inflightRefresh = it }
            }
        }

        if (!isOwner) {
            return deferred.await()
        }

        val tokenToUse = currentTokens?.refreshToken
        val result = if (tokenToUse.isNullOrBlank()) {
            TokenRefreshResult.AuthInvalid("Refresh token is missing")
        } else {
            try {
                logger.info("Auth", "Executing single-flight token refresh")
                refresher(tokenToUse)
            } catch (e: Throwable) {
                logger.warn("Auth", "Token refresh failed due to transient error", e)
                TokenRefreshResult.TransientError(e.message ?: "Refresh error", e)
            }
        }

        refreshMutex.withLock {
            if (result is TokenRefreshResult.Refreshed) {
                currentTokens = result.tokens
            } else if (result is TokenRefreshResult.AuthInvalid) {
                currentTokens = null
            }
            inflightRefresh = null
        }
        deferred.complete(result)
        return result
    }
}
