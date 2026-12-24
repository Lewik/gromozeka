package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.service.RealtimeTranscriptionException
import java.net.URI
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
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
import kotlinx.coroutines.channels.Channel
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
internal const val SONIOX_MAX_PENDING_RESPONSES = 128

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
    private val terminalResponseReceived = AtomicBoolean(false)
    private val finished = CompletableDeferred<Unit>()
    private val reconnectNegotiated = CompletableDeferred<Unit>()
    private val failure = AtomicReference<Exception?>(null)
    private val failureDelivered = CompletableDeferred<Unit>()
    private val failurePublished = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deliveryChannel = Channel<Delivery>(SONIOX_MAX_PENDING_RESPONSES + 1)
    private val reconnectState = SonioxReconnectState(configuration.idleTimeoutMillis * 1_000_000L)
    private val pingIntervalMillis = timing.pingIntervalMillis
        ?: minOf(configuration.idleTimeoutMillis / 4L, 2_000L)
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null
    private var responseDeliveryJob: Job? = null
    private var generation = 0L
    private var connectingConnection: ConnectionState? = null
    private var activeConnection: ConnectionState? = null
    private var attemptConnection: ConnectionState? = null
    private var reconnectCheckpoint: ReconnectCheckpoint? = null
    private var inboundGeneration = 0L
    private var currentAttemptGeneration: Long? = null
    private var reconnecting = false
    private var queuedResponseCount = 0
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
            connection.abort()
            throw CancellationException("Soniox realtime session was closed during startup")
        }
        startResponseDelivery()
        try {
            sendText(connection, configuration.startRequest())
            withTimeout(timing.initialReconnectTimeoutMillis) { reconnectNegotiated.await() }
            throwDeliveredFailureIfAny()
            startPingLoop()
        } catch (error: TimeoutCancellationException) {
            val actual = failure.get() ?: RealtimeTranscriptionException(
                "Soniox did not negotiate stream reconnect",
                retryable = true,
                cause = error,
            )
            fail(actual)
            throwDeliveredFailureIfAny()
            throw actual
        } catch (error: CancellationException) {
            connection.abort()
            throw error
        } catch (error: Exception) {
            val actual = failure.get() ?: connectionFailure("Soniox realtime startup failed", error)
            fail(actual)
            throwDeliveredFailureIfAny()
            throw actual
        }
    }

    suspend fun appendAudio(audio: ByteArray) = writeMutex.withLock {
        throwDeliveredFailureIfAny()
        check(!closed.get()) { "Soniox realtime session is closed" }
        check(!finishingInput.get()) { "Soniox realtime input is already finishing" }
        require(audio.isNotEmpty() && audio.size <= SONIOX_MAX_AUDIO_FRAME_BYTES && audio.size % 2 == 0) {
            "Soniox realtime PCM chunks must contain at most $SONIOX_MAX_AUDIO_FRAME_BYTES bytes and complete samples"
        }
        val message = record(SonioxOutboundMessage.Audio(audio.copyOf()))
        sendRecordedIfConnected(message)
        throwDeliveredFailureIfAny()
        Unit
    }

    suspend fun finishInput() {
        throwDeliveredFailureIfAny()
        check(!closed.get()) { "Soniox realtime session is closed" }
        check(finishingInput.compareAndSet(false, true)) { "Soniox realtime input is already finishing" }
        writeMutex.withLock {
            val message = record(SonioxOutboundMessage.Text(""))
            sendRecordedIfConnected(message)
        }
        try {
            withTimeout(timing.finishTimeoutMillis) { finished.await() }
        } catch (error: TimeoutCancellationException) {
            val timeout = RealtimeTranscriptionException(
                "Soniox realtime finalization timed out",
                retryable = true,
                cause = error,
            )
            fail(timeout)
            throwDeliveredFailureIfAny()
            throw timeout
        }
        throwDeliveredFailureIfAny()
    }

    suspend fun close(): Unit = withContext(NonCancellable) {
        if (!closed.compareAndSet(false, true)) return@withContext
        val cancellation = CancellationException("Soniox realtime session was closed")
        val orderedFailurePending = failure.get() != null
        if (!orderedFailurePending) {
            reconnectNegotiated.cancel(cancellation)
            finished.cancel(cancellation)
            failureDelivered.cancel(cancellation)
            deliveryChannel.close(cancellation)
        }
        val checkpoint = synchronized(stateLock) {
            reconnectCheckpoint.also { reconnectCheckpoint = null }
        }
        checkpoint?.completion?.cancel(cancellation)
        pingJob?.cancelAndJoin()
        reconnectJob?.cancelAndJoin()
        if (!orderedFailurePending) {
            responseDeliveryJob?.cancel()
            scope.cancel()
        }
        val connections = synchronized(stateLock) {
            listOfNotNull(connectingConnection, activeConnection, attemptConnection)
                .distinctBy(ConnectionState::generation).also {
                    connectingConnection = null
                    activeConnection = null
                    attemptConnection = null
                    inboundGeneration = 0
                    currentAttemptGeneration = null
                }
        }
        connections.forEach { connection ->
            val socket = connection.socket
            if (socket == null) {
                connection.abort()
                return@forEach
            }
            try {
                withContext(Dispatchers.IO) {
                    socket.sendClose(WebSocket.NORMAL_CLOSURE, "stopped").get(2, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
                // Closing is best effort after the explicit Soniox drain or failure.
            } finally {
                connection.abort()
            }
        }
    }

    private suspend fun record(payload: SonioxOutboundMessage): SonioxNumberedMessage = try {
        synchronized(stateLock) { reconnectState.record(payload) }
    } catch (error: Exception) {
        fail(error)
        throwDeliveredFailureIfAny()
        throw error
    }

    private suspend fun throwDeliveredFailureIfAny() {
        val error = failure.get() ?: return
        failureDelivered.await()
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

    private fun startResponseDelivery() {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                for (delivery in deliveryChannel) {
                    when (delivery) {
                        is Delivery.Response -> try {
                            onResponse(delivery.response)
                            if (delivery.response.finished) finished.complete(Unit)
                        } finally {
                            synchronized(stateLock) {
                                queuedResponseCount -= 1
                                check(queuedResponseCount >= 0) { "Soniox response buffer accounting became negative" }
                            }
                        }
                        is Delivery.Failure -> {
                            publishFailure(delivery.error)
                            return@launch
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                publishFailure(error)
            }
        }
        synchronized(stateLock) {
            check(responseDeliveryJob == null) { "Soniox response delivery already started" }
            responseDeliveryJob = job
        }
        job.start()
    }

    private fun startPingLoop() {
        pingJob = scope.launch {
            try {
                while (isActive && !closed.get() && !terminalResponseReceived.get()) {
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
                            RealtimeTranscriptionException(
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
        connection.abort()
        if (closed.get() || terminalResponseReceived.get() || failure.get() != null) return
        var startReconnect = false
        var terminalFailure: Exception? = null
        var checkpoint: ReconnectCheckpoint? = null
        synchronized(stateLock) {
            val relevant = connection.generation == inboundGeneration ||
                connection.generation == connectingConnection?.generation ||
                connection.generation == activeConnection?.generation ||
                connection.generation == currentAttemptGeneration
            if (!relevant) return
            checkpoint = reconnectCheckpoint?.takeIf { it.generation == connection.generation }
            if (checkpoint != null) reconnectCheckpoint = null
            if (connectingConnection?.generation == connection.generation) connectingConnection = null
            if (activeConnection?.generation == connection.generation) activeConnection = null
            if (inboundGeneration == connection.generation) inboundGeneration = 0
            if (!reconnecting) {
                try {
                    reconnectState.prepareReconnect()
                    reconnecting = true
                    startReconnect = true
                } catch (error: Exception) {
                    terminalFailure = RealtimeTranscriptionException(
                        "Soniox realtime connection was interrupted before reconnect was available",
                        retryable = true,
                        cause = cause,
                    )
                }
            }
        }
        checkpoint?.completion?.completeExceptionally(cause)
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
        while (scope.isActive && !closed.get() && !terminalResponseReceived.get() && failure.get() == null) {
            val snapshot = try {
                synchronized(stateLock) {
                    if (reconnectState.reconnectAttemptSucceededWithoutResponse() >= SONIOX_MAX_SILENT_RECONNECTS) {
                        throw RealtimeTranscriptionException(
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
                fail(RealtimeTranscriptionException(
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
                if (connection.lost.get()) throw RealtimeTranscriptionException(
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
                    val checkpoint = synchronized(stateLock) {
                        check(currentAttemptGeneration == connection.generation) {
                            "Soniox reconnect attempt ownership changed"
                        }
                        check(!connection.lost.get()) {
                            "Soniox reconnect connection was lost while resending audio"
                        }
                        val ping = reconnectState.nextPing(System.nanoTime())
                        val completion = CompletableDeferred<Unit>()
                        reconnectCheckpoint = ReconnectCheckpoint(connection.generation, ping.id, completion)
                        ping to completion
                    }
                    sendText(connection, checkpoint.first.payload)
                    withTimeout(pingIntervalMillis) { checkpoint.second.await() }
                    synchronized(stateLock) {
                        check(currentAttemptGeneration == connection.generation) {
                            "Soniox reconnect attempt ownership changed"
                        }
                        check(!connection.lost.get()) {
                            "Soniox reconnect connection was lost before acknowledging resent audio"
                        }
                        check(reconnectCheckpoint == null) {
                            "Soniox reconnect checkpoint was not acknowledged"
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
                    is TimeoutCancellationException -> RealtimeTranscriptionException(
                        "Soniox realtime reconnect attempt timed out",
                        retryable = true,
                        cause = error,
                    )
                    is RealtimeTranscriptionException -> error
                    else -> transportFailure("Soniox realtime reconnect attempt failed", error)
                }
                if (!actual.retryable) {
                    fail(actual)
                    return
                }
                lastError = actual
                connection.abort()
                val checkpoint = synchronized(stateLock) {
                    val owned = reconnectCheckpoint?.takeIf { it.generation == connection.generation }
                    if (owned != null) reconnectCheckpoint = null
                    if (activeConnection?.generation == connection.generation) activeConnection = null
                    if (attemptConnection?.generation == connection.generation) attemptConnection = null
                    if (currentAttemptGeneration == connection.generation) currentAttemptGeneration = null
                    if (inboundGeneration == connection.generation) inboundGeneration = 0
                    owned
                }
                checkpoint?.completion?.completeExceptionally(actual)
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
        synchronized(stateLock) {
            check(connectingConnection == null) { "Soniox WebSocket connection attempt already exists" }
            connectingConnection = connection
        }
        try {
            val builder = httpClient.newWebSocketBuilder()
            configuration.requestHeaders().forEach { (name, value) -> builder.header(name, value) }
            val handshake = builder.buildAsync(endpoint, Listener(connection))
            connection.handshake = handshake
            val socket = runInterruptible(Dispatchers.IO) {
                handshake.get(timeoutMillis, TimeUnit.MILLISECONDS)
            }
            connection.socket = socket
            if (closed.get() || connection.lost.get()) {
                connection.abort()
                throw RealtimeTranscriptionException("Soniox realtime connection closed during startup", retryable = true)
            }
            return connection
        } catch (error: Exception) {
            connection.abort()
            throw error
        } finally {
            connection.handshake = null
            synchronized(stateLock) {
                if (connectingConnection?.generation == connection.generation) connectingConnection = null
            }
        }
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
            "pong" -> {
                val checkpoint = synchronized(stateLock) {
                    if (connection.generation != inboundGeneration) return@synchronized null
                    reconnectState.acceptPong(response.id, now)
                    reconnectCheckpoint?.takeIf {
                        it.generation == connection.generation && it.pingId == response.id
                    }?.also { reconnectCheckpoint = null }
                }
                checkpoint?.completion?.complete(Unit)
            }
            null -> handleTranscriptionResponse(connection, response, now)
            else -> throw IllegalArgumentException("Unsupported Soniox realtime event type: ${response.type}")
        }
    }

    private fun handleReconnectReply(connection: ConnectionState, response: SonioxRealtimeResponse) {
        val reply = checkNotNull(connection.reconnectReply) { "Soniox reconnect reply owner is missing" }
        response.errorType?.let { type ->
            reply.completeExceptionally(RealtimeTranscriptionException(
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
                throw RealtimeTranscriptionException(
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
            if (response.finished) terminalResponseReceived.set(true)
            if (queuedResponseCount >= SONIOX_MAX_PENDING_RESPONSES) {
                throw RealtimeTranscriptionException("Soniox realtime response buffer overflow", retryable = true)
            }
            if (!deliveryChannel.trySend(Delivery.Response(response)).isSuccess) {
                throw RealtimeTranscriptionException("Soniox realtime response delivery is closed", retryable = true)
            }
            queuedResponseCount += 1
        }
    }

    private fun fail(error: Exception) {
        if (closed.get() || !failure.compareAndSet(null, error)) return
        pingJob?.cancel()
        reconnectJob?.cancel()
        val state = synchronized(stateLock) {
            val connections = listOfNotNull(connectingConnection, activeConnection, attemptConnection)
                .distinctBy(ConnectionState::generation)
            val checkpoint = reconnectCheckpoint
            connectingConnection = null
            activeConnection = null
            attemptConnection = null
            reconnectCheckpoint = null
            inboundGeneration = 0
            currentAttemptGeneration = null
            val deliveryStarted = responseDeliveryJob != null
            if (deliveryStarted) {
                check(deliveryChannel.trySend(Delivery.Failure(error)).isSuccess) {
                    "Soniox reserved failure delivery slot is unavailable"
                }
            }
            Triple(connections, checkpoint, deliveryStarted)
        }
        state.second?.completion?.completeExceptionally(error)
        state.first.forEach(ConnectionState::abort)
        if (!state.third) publishFailure(error)
    }

    private fun publishFailure(error: Exception) {
        if (!failurePublished.compareAndSet(false, true)) return
        failure.set(error)
        try {
            onFailure(error)
        } finally {
            reconnectNegotiated.completeExceptionally(error)
            finished.completeExceptionally(error)
            deliveryChannel.close(error)
            pingJob?.cancel()
            reconnectJob?.cancel()
            val state = synchronized(stateLock) {
                val connections = listOfNotNull(connectingConnection, activeConnection, attemptConnection)
                    .distinctBy(ConnectionState::generation)
                val checkpoint = reconnectCheckpoint
                connectingConnection = null
                activeConnection = null
                attemptConnection = null
                reconnectCheckpoint = null
                inboundGeneration = 0
                currentAttemptGeneration = null
                connections to checkpoint
            }
            state.second?.completion?.completeExceptionally(error)
            state.first.forEach(ConnectionState::abort)
            failureDelivered.complete(Unit)
            scope.cancel()
        }
    }

    private fun connectionFailure(message: String, error: Exception): RealtimeTranscriptionException {
        val handshake = error.cause as? WebSocketHandshakeException ?: error as? WebSocketHandshakeException
        val status = handshake?.response?.statusCode()
        return RealtimeTranscriptionException(
            message = if (status == null) message else "$message (HTTP $status)",
            retryable = status == null || status == 408 || status == 429 || status >= 500,
            cause = error,
        )
    }

    private fun transportFailure(message: String, error: Exception): RealtimeTranscriptionException =
        (error as? RealtimeTranscriptionException) ?: RealtimeTranscriptionException(
            message,
            retryable = true,
            cause = error,
        )

    private inner class Listener(private val connection: ConnectionState) : WebSocket.Listener {
        private val messageBuffer = StringBuilder()

        override fun onOpen(webSocket: WebSocket) {
            connection.socket = webSocket
            if (closed.get() || connection.lost.get()) webSocket.abort() else webSocket.request(1)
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
            val interrupted = RealtimeTranscriptionException(
                "Soniox realtime connection was interrupted",
                retryable = true,
                cause = error,
            )
            if (!connection.accepted.get()) {
                connection.abort()
                connection.reconnectReply?.completeExceptionally(interrupted)
            } else {
                connectionLost(connection, interrupted)
            }
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            if (!closed.get() && !terminalResponseReceived.get()) {
                val interrupted = RealtimeTranscriptionException(
                    "Soniox realtime connection closed (code $statusCode)",
                    retryable = true,
                )
                if (!connection.accepted.get()) {
                    connection.abort()
                    connection.reconnectReply?.completeExceptionally(interrupted)
                } else {
                    connectionLost(connection, interrupted)
                }
            }
            return null
        }
    }

    private sealed interface Delivery {
        data class Response(val response: SonioxRealtimeResponse) : Delivery
        data class Failure(val error: Exception) : Delivery
    }

    private data class ReconnectCheckpoint(
        val generation: Long,
        val pingId: Long,
        val completion: CompletableDeferred<Unit>,
    )

    private class ConnectionState(
        val generation: Long,
        initiallyAccepted: Boolean,
        val reconnectReply: CompletableDeferred<Unit>?,
    ) {
        val accepted = AtomicBoolean(initiallyAccepted)
        val lost = AtomicBoolean(false)
        @Volatile var handshake: CompletableFuture<WebSocket>? = null
        @Volatile var socket: WebSocket? = null

        fun abort() {
            lost.set(true)
            handshake?.cancel(true)
            socket?.abort()
        }
    }
}
