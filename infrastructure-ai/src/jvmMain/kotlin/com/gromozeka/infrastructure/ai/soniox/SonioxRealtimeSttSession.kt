package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.service.LiveTranscriptionException
import java.net.URI
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteBuffer
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class SonioxRealtimeTiming(
    val connectTimeoutMillis: Long = 20_000,
    val sendTimeoutMillis: Long = 10_000,
    val initialReconnectTimeoutMillis: Long = 10_000,
    val reconnectReplyTimeoutMillis: Long = 5_000,
    val finishTimeoutMillis: Long = 30_000,
    val retryDelayMillis: Long = 250,
    val pingIntervalMillis: Long? = null,
) {
    init {
        require(connectTimeoutMillis > 0 && sendTimeoutMillis > 0 && initialReconnectTimeoutMillis > 0 &&
            reconnectReplyTimeoutMillis > 0 && finishTimeoutMillis > 0 && retryDelayMillis > 0 &&
            (pingIntervalMillis == null || pingIntervalMillis > 0)) {
            "Soniox realtime timing values must be positive"
        }
    }
}

private const val SONIOX_MAX_SILENT_RECONNECTS = 5

internal class SonioxRealtimeSttSession(
    private val configuration: SonioxRealtimeSttConfiguration,
    private val onResponse: (SonioxRealtimeResponse) -> Unit,
    private val onFailure: (Exception) -> Unit = {},
    private val timing: SonioxRealtimeTiming = SonioxRealtimeTiming(),
) {
    private val log = KLoggers.logger(this)
    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient = configuration.httpClient()
    private val stateLock = Any()
    private val writeMutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val finishingInput = AtomicBoolean(false)
    private val finished = CompletableDeferred<Unit>()
    private val reconnectNegotiated = CompletableDeferred<Unit>()
    private val failure = AtomicReference<Exception?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reconnectState = SonioxReconnectState(configuration.idleTimeoutMillis * 1_000_000L)
    private val pingIntervalMillis = timing.pingIntervalMillis
        ?: minOf(configuration.idleTimeoutMillis / 4L, 2_000L)
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null
    private var generation = 0L
    private var activeConnection: ConnectionState? = null
    private var attemptConnection: ConnectionState? = null
    private var inboundGeneration = 0L
    private var currentAttemptGeneration: Long? = null
    private var reconnecting = false
    private var finalAudioMillis = 0L
    private var totalAudioMillis = 0L

    suspend fun start() {
        check(!closed.get()) { "Soniox realtime session is closed" }
        val connection = try {
            connect(
                endpoint = configuration.endpoint(),
                initiallyAccepted = true,
                reconnectReply = null,
                timeoutMillis = timing.connectTimeoutMillis,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw connectionFailure("Soniox realtime connection failed", error)
        }
        val adopted = synchronized(stateLock) {
            if (closed.get()) false else {
                activeConnection = connection
                inboundGeneration = connection.generation
                true
            }
        }
        if (!adopted) {
            connection.socket?.abort()
            throw CancellationException("Soniox realtime session was closed during startup")
        }
        try {
            sendText(connection, configuration.startRequest())
            withTimeout(timing.initialReconnectTimeoutMillis) { reconnectNegotiated.await() }
            failure.get()?.let { throw it }
            startPingLoop()
        } catch (error: TimeoutCancellationException) {
            val actual = failure.get() ?: LiveTranscriptionException(
                "Soniox did not negotiate stream reconnect",
                retryable = true,
                cause = error,
            )
            fail(actual)
            throw actual
        } catch (error: CancellationException) {
            connection.socket?.abort()
            throw error
        } catch (error: Exception) {
            val actual = failure.get() ?: connectionFailure("Soniox realtime startup failed", error)
            fail(actual)
            throw actual
        }
    }

    suspend fun appendAudio(audio: ByteArray) = writeMutex.withLock {
        failure.get()?.let { throw it }
        check(!closed.get()) { "Soniox realtime session is closed" }
        check(!finishingInput.get()) { "Soniox realtime input is already finishing" }
        require(audio.isNotEmpty() && audio.size <= SONIOX_MAX_AUDIO_FRAME_BYTES && audio.size % 2 == 0) {
            "Soniox realtime PCM chunks must contain at most $SONIOX_MAX_AUDIO_FRAME_BYTES bytes and complete samples"
        }
        val message = record(SonioxOutboundMessage.Audio(audio.copyOf()))
        sendRecordedIfConnected(message)
        failure.get()?.let { throw it }
        Unit
    }

    suspend fun finishInput() {
        failure.get()?.let { throw it }
        check(!closed.get()) { "Soniox realtime session is closed" }
        check(finishingInput.compareAndSet(false, true)) { "Soniox realtime input is already finishing" }
        writeMutex.withLock {
            val message = record(SonioxOutboundMessage.Text(""))
            sendRecordedIfConnected(message)
        }
        try {
            withTimeout(timing.finishTimeoutMillis) { finished.await() }
        } catch (error: TimeoutCancellationException) {
            val timeout = LiveTranscriptionException(
                "Soniox realtime finalization timed out",
                retryable = true,
                cause = error,
            )
            fail(timeout)
            throw timeout
        }
        failure.get()?.let { throw it }
    }

    suspend fun close(): Unit = withContext(NonCancellable) {
        if (!closed.compareAndSet(false, true)) return@withContext
        val cancellation = CancellationException("Soniox realtime session was closed")
        reconnectNegotiated.cancel(cancellation)
        finished.cancel(cancellation)
        pingJob?.cancelAndJoin()
        reconnectJob?.cancelAndJoin()
        scope.cancel()
        val connections = synchronized(stateLock) {
            listOfNotNull(activeConnection, attemptConnection).distinctBy(ConnectionState::generation).also {
                activeConnection = null
                attemptConnection = null
                inboundGeneration = 0
                currentAttemptGeneration = null
            }
        }
        connections.forEach { connection ->
            val socket = connection.socket ?: return@forEach
            try {
                withContext(Dispatchers.IO) {
                    socket.sendClose(WebSocket.NORMAL_CLOSURE, "stopped").get(2, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
                // Closing is best effort after the explicit Soniox drain or failure.
            } finally {
                socket.abort()
            }
        }
    }

    private fun record(payload: SonioxOutboundMessage): SonioxNumberedMessage = try {
        synchronized(stateLock) { reconnectState.record(payload) }
    } catch (error: Exception) {
        fail(error)
        throw error
    }

    private suspend fun sendRecordedIfConnected(message: SonioxNumberedMessage) {
        val connection = synchronized(stateLock) {
            activeConnection?.takeIf { !reconnecting && !it.lost.get() }
        } ?: return
        try {
            sendPayload(connection, message.payload)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            connectionLost(connection, transportFailure("Soniox realtime audio transport failed", error))
        }
    }

    private fun startPingLoop() {
        pingJob = scope.launch {
            try {
                while (isActive && !closed.get() && !finished.isCompleted) {
                    delay(pingIntervalMillis)
                    val overdue = synchronized(stateLock) {
                        activeConnection?.takeIf {
                            !reconnecting && reconnectState.hasOverduePing(
                                System.nanoTime(),
                                pingIntervalMillis * 1_000_000L,
                            )
                        }
                    }
                    if (overdue != null) {
                        connectionLost(
                            overdue,
                            LiveTranscriptionException(
                                "Soniox realtime connection stopped answering pings",
                                retryable = true,
                            ),
                        )
                        continue
                    }
                    writeMutex.withLock {
                        val next = synchronized(stateLock) {
                            val connection = activeConnection?.takeIf { !reconnecting && !it.lost.get() }
                                ?: return@withLock
                            connection to reconnectState.nextPing(System.nanoTime())
                        }
                        try {
                            sendText(next.first, next.second.payload)
                        } catch (error: Exception) {
                            connectionLost(
                                next.first,
                                transportFailure("Soniox realtime ping transport failed", error),
                            )
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                fail(error)
            }
        }
    }

    private fun connectionLost(connection: ConnectionState, cause: Exception) {
        connection.lost.set(true)
        connection.socket?.abort()
        if (closed.get() || finished.isCompleted || failure.get() != null) return
        var startReconnect = false
        var terminalFailure: Exception? = null
        synchronized(stateLock) {
            val relevant = connection.generation == inboundGeneration ||
                connection.generation == activeConnection?.generation ||
                connection.generation == currentAttemptGeneration
            if (!relevant) return
            if (activeConnection?.generation == connection.generation) activeConnection = null
            if (inboundGeneration == connection.generation) inboundGeneration = 0
            if (reconnecting) return
            try {
                reconnectState.prepareReconnect()
                reconnecting = true
                startReconnect = true
            } catch (error: Exception) {
                terminalFailure = LiveTranscriptionException(
                    "Soniox realtime connection was interrupted before reconnect was available",
                    retryable = true,
                    cause = cause,
                )
            }
        }
        terminalFailure?.let(::fail)
        if (!startReconnect) return
        log.warn(cause) { "Soniox realtime connection was interrupted; reconnecting the same stream" }
        val job = scope.launch(start = CoroutineStart.LAZY) { reconnectLoop(cause) }
        synchronized(stateLock) { reconnectJob = job }
        job.start()
    }

    private suspend fun reconnectLoop(initialCause: Exception) {
        var lastError: Exception = initialCause
        var retryDelayMillis = timing.retryDelayMillis
        while (scope.isActive && !closed.get() && !finished.isCompleted && failure.get() == null) {
            val snapshot = try {
                synchronized(stateLock) {
                    if (reconnectState.reconnectAttemptSucceededWithoutResponse() >= SONIOX_MAX_SILENT_RECONNECTS) {
                        throw LiveTranscriptionException(
                            "Soniox realtime stream reconnected repeatedly without receiving a response",
                            retryable = true,
                        )
                    }
                    reconnectState.prepareReconnect()
                }
            } catch (error: Exception) {
                fail(error)
                return
            }
            val now = System.nanoTime()
            val remainingMillis = (snapshot.deadlineNanos - now) / 1_000_000L
            if (remainingMillis <= 0) {
                fail(LiveTranscriptionException(
                    "Soniox realtime stream was not reconnected before its window closed",
                    retryable = true,
                    cause = lastError,
                ))
                return
            }
            val reconnectReply = CompletableDeferred<Unit>()
            val connection = try {
                connect(
                    endpoint = validateReconnectEndpoint(snapshot.url),
                    initiallyAccepted = false,
                    reconnectReply = reconnectReply,
                    timeoutMillis = minOf(timing.connectTimeoutMillis, maxOf(100L, remainingMillis / 2)),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val actual = connectionFailure("Soniox realtime reconnect attempt failed", error)
                lastError = actual
                if (!actual.retryable) {
                    fail(actual)
                    return
                }
                delayBeforeReconnectRetry(retryDelayMillis, snapshot.deadlineNanos)
                retryDelayMillis = minOf(retryDelayMillis * 2, 2_000L)
                continue
            }
            synchronized(stateLock) {
                attemptConnection = connection
                currentAttemptGeneration = connection.generation
            }
            try {
                sendText(connection, reconnectRequest(snapshot))
                val replyTimeoutMillis = minOf(
                    timing.reconnectReplyTimeoutMillis,
                    maxOf(1L, (snapshot.deadlineNanos - System.nanoTime()) / 1_000_000L),
                )
                withTimeout(replyTimeoutMillis) { reconnectReply.await() }
                if (connection.lost.get()) throw LiveTranscriptionException(
                    "Soniox realtime reconnect connection was lost",
                    retryable = true,
                )
                writeMutex.withLock {
                    val messages = synchronized(stateLock) {
                        check(currentAttemptGeneration == connection.generation) {
                            "Soniox reconnect attempt ownership changed"
                        }
                        activeConnection = connection
                        attemptConnection = null
                        reconnectState.unconfirmedMessages()
                    }
                    messages.forEach { sendPayload(connection, it.payload) }
                    synchronized(stateLock) {
                        check(currentAttemptGeneration == connection.generation) {
                            "Soniox reconnect attempt ownership changed"
                        }
                        check(!connection.lost.get()) {
                            "Soniox reconnect connection was lost while resending audio"
                        }
                        activeConnection = connection
                        attemptConnection = null
                        currentAttemptGeneration = null
                        reconnecting = false
                    }
                }
                log.info { "Soniox realtime stream reconnected" }
                return
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                val actual = when (error) {
                    is TimeoutCancellationException -> LiveTranscriptionException(
                        "Soniox realtime reconnect attempt timed out",
                        retryable = true,
                        cause = error,
                    )
                    is LiveTranscriptionException -> error
                    else -> transportFailure("Soniox realtime reconnect attempt failed", error)
                }
                if (!actual.retryable) {
                    fail(actual)
                    return
                }
                lastError = actual
                connection.lost.set(true)
                connection.socket?.abort()
                synchronized(stateLock) {
                    if (activeConnection?.generation == connection.generation) activeConnection = null
                    if (attemptConnection?.generation == connection.generation) attemptConnection = null
                    if (currentAttemptGeneration == connection.generation) currentAttemptGeneration = null
                    if (inboundGeneration == connection.generation) inboundGeneration = 0
                }
                delayBeforeReconnectRetry(retryDelayMillis, snapshot.deadlineNanos)
                retryDelayMillis = minOf(retryDelayMillis * 2, 2_000L)
            }
        }
    }

    private suspend fun delayBeforeReconnectRetry(delayMillis: Long, deadlineNanos: Long) {
        val remainingMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L
        if (remainingMillis > 0) delay(minOf(delayMillis, remainingMillis))
    }

    private fun reconnectRequest(snapshot: SonioxReconnectSnapshot): String = buildJsonObject {
        put("type", "reconnect")
        put("reconnect_token", snapshot.token)
        put("last_seq", snapshot.lastResponseSequence)
    }.toString()

    private fun validateReconnectEndpoint(value: String): URI {
        val endpoint = URI(value)
        require(endpoint.scheme?.lowercase() in setOf("ws", "wss") && !endpoint.host.isNullOrBlank() &&
            endpoint.rawUserInfo == null && endpoint.rawFragment == null) {
            "Soniox reconnect URL must be an absolute WebSocket endpoint"
        }
        return endpoint
    }

    private suspend fun connect(
        endpoint: URI,
        initiallyAccepted: Boolean,
        reconnectReply: CompletableDeferred<Unit>?,
        timeoutMillis: Long,
    ): ConnectionState {
        val connection = ConnectionState(
            generation = synchronized(stateLock) { generation += 1; generation },
            initiallyAccepted = initiallyAccepted,
            reconnectReply = reconnectReply,
        )
        val builder = httpClient.newWebSocketBuilder()
        configuration.requestHeaders().forEach { (name, value) -> builder.header(name, value) }
        val socket = runInterruptible(Dispatchers.IO) {
            builder.buildAsync(endpoint, Listener(connection)).get(timeoutMillis, TimeUnit.MILLISECONDS)
        }
        connection.socket = socket
        if (connection.lost.get()) {
            socket.abort()
            throw LiveTranscriptionException("Soniox realtime connection closed during startup", retryable = true)
        }
        return connection
    }

    private suspend fun sendPayload(connection: ConnectionState, payload: SonioxOutboundMessage) {
        check(!connection.lost.get()) { "Soniox realtime connection is not active" }
        val socket = checkNotNull(connection.socket) { "Soniox realtime connection is not open" }
        runInterruptible(Dispatchers.IO) {
            when (payload) {
                is SonioxOutboundMessage.Audio ->
                    socket.sendBinary(ByteBuffer.wrap(payload.data), true).get(timing.sendTimeoutMillis, TimeUnit.MILLISECONDS)
                is SonioxOutboundMessage.Text ->
                    socket.sendText(payload.text, true).get(timing.sendTimeoutMillis, TimeUnit.MILLISECONDS)
            }
        }
    }

    private suspend fun sendText(connection: ConnectionState, text: String) {
        check(!connection.lost.get()) { "Soniox realtime connection is not active" }
        val socket = checkNotNull(connection.socket) { "Soniox realtime connection is not open" }
        runInterruptible(Dispatchers.IO) {
            socket.sendText(text, true).get(timing.sendTimeoutMillis, TimeUnit.MILLISECONDS)
        }
    }

    private fun handle(connection: ConnectionState, message: String) {
        val response = json.decodeFromString<SonioxRealtimeResponse>(message)
        if (!connection.accepted.get()) {
            handleReconnectReply(connection, response)
            return
        }
        val now = System.nanoTime()
        when (response.type) {
            "reconnect" -> {
                val token = requireNotNull(response.reconnectToken) { "Soniox reconnect token is missing" }
                val url = requireNotNull(response.reconnectUrl) { "Soniox reconnect URL is missing" }
                validateReconnectEndpoint(url)
                synchronized(stateLock) {
                    check(connection.generation == inboundGeneration && !reconnecting) {
                        "Soniox reconnect negotiation came from a stale connection"
                    }
                    reconnectState.negotiate(token, url, now)
                }
                reconnectNegotiated.complete(Unit)
            }
            "pong" -> synchronized(stateLock) {
                if (connection.generation == inboundGeneration) reconnectState.acceptPong(response.id, now)
            }
            null -> handleTranscriptionResponse(connection, response, now)
            else -> throw IllegalArgumentException("Unsupported Soniox realtime event type: ${response.type}")
        }
    }

    private fun handleReconnectReply(connection: ConnectionState, response: SonioxRealtimeResponse) {
        val reply = checkNotNull(connection.reconnectReply) { "Soniox reconnect reply owner is missing" }
        response.errorType?.let { type ->
            reply.completeExceptionally(LiveTranscriptionException(
                message = "Soniox realtime reconnect failed: $type${response.errorMessage?.let { ": $it" }.orEmpty()}",
                retryable = type in setOf(
                    "request_timeout",
                    "rate_limit_exceeded",
                    "limit_exceeded",
                    "max_concurrent_connections_reached",
                    "internal_error",
                    "service_unavailable",
                ),
            ))
            return
        }
        require(response.type == "reconnected") { "Soniox reconnect did not return a reconnected event" }
        val token = requireNotNull(response.reconnectToken) { "Soniox refreshed reconnect token is missing" }
        val lastRequest = requireNotNull(response.lastRequest) { "Soniox reconnect request acknowledgement is missing" }
        synchronized(stateLock) {
            check(currentAttemptGeneration == connection.generation) {
                "Soniox reconnect reply came from a stale attempt"
            }
            reconnectState.acceptReconnected(lastRequest, token, System.nanoTime())
            inboundGeneration = connection.generation
            connection.accepted.set(true)
        }
        reply.complete(Unit)
    }

    private fun handleTranscriptionResponse(
        connection: ConnectionState,
        response: SonioxRealtimeResponse,
        nowNanos: Long,
    ) {
        synchronized(stateLock) {
            if (connection.generation != inboundGeneration) return
            response.errorType?.let { type ->
                reconnectState.heardFromServer(nowNanos)
                throw LiveTranscriptionException(
                    message = "Soniox realtime failed: $type${response.errorMessage?.let { ": $it" }.orEmpty()}",
                    retryable = type in setOf(
                        "request_timeout",
                        "rate_limit_exceeded",
                        "limit_exceeded",
                        "max_concurrent_connections_reached",
                        "internal_error",
                        "service_unavailable",
                        "connection_replaced",
                    ),
                )
            }
            val sequence = requireNotNull(response.seq) {
                "Soniox realtime response is missing its reconnect sequence"
            }
            if (!reconnectState.acceptResponseSequence(sequence, nowNanos)) return
            check(response.finalAudioMillis >= finalAudioMillis && response.totalAudioMillis >= totalAudioMillis &&
                response.totalAudioMillis >= response.finalAudioMillis) {
                "Soniox audio progress moved backwards"
            }
            finalAudioMillis = response.finalAudioMillis
            totalAudioMillis = response.totalAudioMillis
        }
        onResponse(response)
        if (response.finished) finished.complete(Unit)
    }

    private fun fail(error: Exception) {
        if (closed.get() || !failure.compareAndSet(null, error)) return
        try {
            onFailure(error)
        } finally {
            reconnectNegotiated.completeExceptionally(error)
            finished.completeExceptionally(error)
            pingJob?.cancel()
            reconnectJob?.cancel()
            val connections = synchronized(stateLock) {
                listOfNotNull(activeConnection, attemptConnection).distinctBy(ConnectionState::generation).also {
                    activeConnection = null
                    attemptConnection = null
                    inboundGeneration = 0
                    currentAttemptGeneration = null
                }
            }
            connections.forEach { it.socket?.abort() }
        }
    }

    private fun connectionFailure(message: String, error: Exception): LiveTranscriptionException {
        val handshake = error.cause as? WebSocketHandshakeException ?: error as? WebSocketHandshakeException
        val status = handshake?.response?.statusCode()
        return LiveTranscriptionException(
            message = if (status == null) message else "$message (HTTP $status)",
            retryable = status == null || status == 408 || status == 429 || status >= 500,
            cause = error,
        )
    }

    private fun transportFailure(message: String, error: Exception): LiveTranscriptionException =
        (error as? LiveTranscriptionException) ?: LiveTranscriptionException(
            message,
            retryable = true,
            cause = error,
        )

    private inner class Listener(private val connection: ConnectionState) : WebSocket.Listener {
        private val messageBuffer = StringBuilder()

        override fun onOpen(webSocket: WebSocket) {
            webSocket.request(1)
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            try {
                check(messageBuffer.length + data.length <= 1_048_576) { "Soniox realtime event exceeds size limit" }
                messageBuffer.append(data)
                if (last) {
                    val message = messageBuffer.toString()
                    messageBuffer.clear()
                    handle(connection, message)
                }
                webSocket.request(1)
            } catch (error: Exception) {
                if (!connection.accepted.get()) {
                    connection.reconnectReply?.completeExceptionally(error)
                } else {
                    fail(error)
                }
            }
            return null
        }

        override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
            fail(IllegalArgumentException("Soniox realtime returned an unexpected binary event"))
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            val interrupted = LiveTranscriptionException(
                "Soniox realtime connection was interrupted",
                retryable = true,
                cause = error,
            )
            if (!connection.accepted.get()) {
                connection.lost.set(true)
                connection.reconnectReply?.completeExceptionally(interrupted)
            } else {
                connectionLost(connection, interrupted)
            }
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            if (!closed.get() && !finished.isCompleted) {
                val interrupted = LiveTranscriptionException(
                    "Soniox realtime connection closed (code $statusCode)",
                    retryable = true,
                )
                if (!connection.accepted.get()) {
                    connection.lost.set(true)
                    connection.reconnectReply?.completeExceptionally(interrupted)
                } else {
                    connectionLost(connection, interrupted)
                }
            }
            return null
        }
    }

    private class ConnectionState(
        val generation: Long,
        initiallyAccepted: Boolean,
        val reconnectReply: CompletableDeferred<Unit>?,
    ) {
        val accepted = AtomicBoolean(initiallyAccepted)
        val lost = AtomicBoolean(false)
        @Volatile var socket: WebSocket? = null
    }
}
