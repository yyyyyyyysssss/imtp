package org.imtp.engine.jvm

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.imtp.engine.ActiveCallSignal
import org.imtp.engine.AroundPage
import org.imtp.engine.CallState
import org.imtp.engine.ConnectionState
import org.imtp.engine.ContactProfile
import org.imtp.engine.DefaultImtpClient
import org.imtp.engine.FileSource
import org.imtp.engine.GroupProfile
import org.imtp.engine.ImageBucket
import org.imtp.engine.ImtpClient
import org.imtp.engine.ImtpConfig
import org.imtp.engine.ImtpSettings
import org.imtp.engine.MessagePage
import org.imtp.engine.MessageSnapshot
import org.imtp.engine.ResolvedImage
import org.imtp.engine.SessionSnapshot
import org.imtp.engine.TokenPair
import org.imtp.engine.TransientEvent
import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageType
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.function.Consumer

fun interface Subscription : AutoCloseable {
    override fun close()
}

/**
 * Java-friendly facade over [ImtpClient] exposing CompletableFuture & cancellable Subscription.
 * Every callback is marshalled onto [mainThreadExecutor] (e.g. JavaFX Platform::runLater).
 */
class JavaImtpClient(
    private val delegate: ImtpClient,
    private val mainThreadExecutor: Executor = Executor { it.run() },
) : AutoCloseable {

    constructor(config: ImtpConfig, mainThreadExecutor: Executor = Executor { it.run() }) :
        this(DefaultImtpClient(config), mainThreadExecutor)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun login(username: String, password: String): CompletableFuture<UserInfo> =
        future { delegate.login(username, password) }

    fun start(accountId: Long, tokens: TokenPair): CompletableFuture<Void?> =
        future { delegate.start(accountId, tokens); null }

    fun stop(): CompletableFuture<Void?> = future { delegate.stop(); null }

    fun logout(): CompletableFuture<Void?> = future { delegate.logout(); null }

    fun reconnectNow() = delegate.reconnectNow()

    fun onNetworkAvailable() = delegate.onNetworkAvailable()

    fun observeConnectionState(listener: Consumer<ConnectionState>): Subscription =
        subscribe(delegate.connectionState, listener)

    fun observeCurrentUser(listener: Consumer<UserInfo?>): Subscription =
        subscribe(delegate.currentUser, listener)

    fun observeEvents(listener: Consumer<TransientEvent>): Subscription =
        subscribe(delegate.events, listener)

    fun observeSessions(listener: Consumer<List<SessionSnapshot>>): Subscription =
        subscribe(delegate.sessions.observeSessions(), listener)

    fun observeTotalUnreadCount(listener: Consumer<Int>): Subscription =
        subscribe(delegate.sessions.totalUnreadCount(), listener)

    fun observeTimeline(conversationId: String, limit: Int, listener: Consumer<List<MessageSnapshot>>): Subscription =
        subscribe(delegate.messages.observeTimeline(conversationId, limit), listener)

    fun observeFriends(listener: Consumer<List<ContactProfile>>): Subscription =
        subscribe(delegate.contacts.observeFriends(), listener)

    fun observeGroups(listener: Consumer<List<GroupProfile>>): Subscription =
        subscribe(delegate.contacts.observeGroups(), listener)

    fun observeCallState(listener: Consumer<CallState>): Subscription =
        subscribe(delegate.call.callState, listener)

    fun observeCallSignals(listener: Consumer<ActiveCallSignal>): Subscription =
        subscribe(delegate.call.signalingEvents, listener)

    fun observeSettings(listener: Consumer<ImtpSettings>): Subscription =
        subscribe(delegate.settings.observeSettings(), listener)

    fun syncSessions(): CompletableFuture<List<SessionSnapshot>> = future { delegate.sessions.syncSessions() }

    fun createSession(receiverUserId: Long, deliveryMethod: DeliveryMethod): CompletableFuture<Long> =
        future { delegate.sessions.createSession(receiverUserId, deliveryMethod) }

    fun deleteSession(sessionId: Long): CompletableFuture<Boolean> =
        future { delegate.sessions.deleteSession(sessionId) }

    fun markRead(conversationId: String, readSeq: Long): CompletableFuture<Void?> =
        future { delegate.sessions.markRead(conversationId, readSeq); null }

    fun sendText(conversationId: String, content: String, metadata: MessageMetadata? = null): CompletableFuture<Long> =
        future { delegate.messages.sendText(conversationId, content, metadata) }

    fun sendMedia(
        conversationId: String,
        type: MessageType,
        file: FileSource,
        thumbnail: FileSource? = null,
        metadata: MessageMetadata? = null,
    ): CompletableFuture<Long> =
        future { delegate.messages.sendMedia(conversationId, type, file, thumbnail, metadata) }

    fun resend(localId: Long): CompletableFuture<Void?> = future { delegate.messages.resend(localId); null }

    fun loadOlder(conversationId: String, beforeSeq: Long, limit: Int): CompletableFuture<MessagePage> =
        future { delegate.messages.loadOlder(conversationId, beforeSeq, limit) }

    fun loadAround(conversationId: String, targetSeq: Long, before: Int, after: Int): CompletableFuture<AroundPage> =
        future { delegate.messages.loadAround(conversationId, targetSeq, before, after) }

    fun rescanRecentWindow(conversationId: String, windowSize: Int = 30): CompletableFuture<Void?> =
        future { delegate.messages.rescanRecentWindow(conversationId, windowSize); null }

    fun searchLocal(conversationId: String?, keyword: String, limit: Int): CompletableFuture<List<MessageSnapshot>> =
        future { delegate.messages.searchLocal(conversationId, keyword, limit) }

    fun resolveImage(url: String, bucket: ImageBucket = ImageBucket.THUMBNAIL_320): CompletableFuture<ResolvedImage> =
        future { delegate.media.resolveImage(url, bucket) }

    override fun close() {
        scope.cancel()
    }

    private fun <T> future(block: suspend () -> T): CompletableFuture<T> {
        val cf = CompletableFuture<T>()
        scope.launch {
            try {
                val res = block()
                mainThreadExecutor.execute { cf.complete(res) }
            } catch (e: Throwable) {
                mainThreadExecutor.execute { cf.completeExceptionally(e) }
            }
        }
        return cf
    }

    private fun <T> subscribe(flow: Flow<T>, listener: Consumer<T>): Subscription {
        val job = scope.launch {
            flow.collect { value ->
                mainThreadExecutor.execute { listener.accept(value) }
            }
        }
        return Subscription { job.cancel() }
    }
}
