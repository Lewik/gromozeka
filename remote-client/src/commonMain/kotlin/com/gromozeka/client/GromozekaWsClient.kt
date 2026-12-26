package com.gromozeka.client

import io.ktor.client.request.header

import com.gromozeka.domain.model.SpeechAvailabilityException

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.Artifact
import com.gromozeka.domain.model.ArtifactUpload
import com.gromozeka.domain.service.ActiveGenerationSnapshot
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.remote.protocol.CancelRealtimeTranscriptionCommand
import com.gromozeka.remote.protocol.CancelThreadVoiceSessionCommand
import com.gromozeka.remote.protocol.ClientActivityKind
import com.gromozeka.remote.protocol.ClientInstanceId
import com.gromozeka.remote.protocol.ClientPayload
import com.gromozeka.remote.protocol.ClientPresentationDirective
import com.gromozeka.remote.protocol.ClientRequest
import com.gromozeka.remote.protocol.ClientSessionId
import com.gromozeka.remote.protocol.ConversationAgentResponseCompletedEvent
import com.gromozeka.remote.protocol.ConversationAgentTurnFailedEvent
import com.gromozeka.remote.protocol.ConversationCompactionWaitChangedEvent
import com.gromozeka.remote.protocol.ConversationExecutionCompletedEvent
import com.gromozeka.remote.protocol.ConversationExecutionFailedEvent
import com.gromozeka.remote.protocol.ConversationHistoryChangedEvent
import com.gromozeka.remote.protocol.ConversationReplayCompletedEvent
import com.gromozeka.remote.protocol.ConversationRuntimeStatePayload
import com.gromozeka.remote.protocol.ConversationRuntimeStateQuery
import com.gromozeka.remote.protocol.ActiveGenerationStatePayload
import com.gromozeka.remote.protocol.ActiveGenerationStateQuery
import com.gromozeka.remote.protocol.ErrorResponse
import com.gromozeka.remote.protocol.GromozekaClientEnvelope
import com.gromozeka.remote.protocol.GromozekaServerEnvelope
import com.gromozeka.remote.protocol.RealtimeTranscriptionAudioChunkCommand
import com.gromozeka.remote.protocol.RealtimeTranscriptionFailedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionStartedResponse
import com.gromozeka.remote.protocol.RealtimeTranscriptionStatusEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionStoppedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionTranscriptEvent
import com.gromozeka.remote.protocol.ThreadVoiceSegmentFinalizedEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionAudioChunkCommand
import com.gromozeka.remote.protocol.ThreadVoiceSessionEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionStartedResponse
import com.gromozeka.remote.protocol.ThreadVoiceSessionStateEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionCompletedEvent
import com.gromozeka.remote.protocol.MessageUpsertedEvent
import com.gromozeka.remote.protocol.ObserveConversationCommand
import com.gromozeka.remote.protocol.ObserveStateSyncCommand
import com.gromozeka.remote.protocol.PullStateSyncRequest
import com.gromozeka.remote.protocol.RemoteClientPlatform
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.remote.protocol.RemoteProtocolCodec
import com.gromozeka.remote.protocol.RemoteProtocolEncoding
import com.gromozeka.remote.protocol.RemoteStateSyncCursor
import com.gromozeka.remote.protocol.RemoteStateSyncPayload
import com.gromozeka.remote.protocol.RemoteStateSyncQuery
import com.gromozeka.remote.protocol.RegisterClientSessionCommand
import com.gromozeka.remote.protocol.ReportClientActivityCommand
import com.gromozeka.remote.protocol.ServerPayload
import com.gromozeka.remote.protocol.ServerResponse
import com.gromozeka.remote.protocol.SpeechSynthesisChunkEvent
import com.gromozeka.remote.protocol.SpeechSynthesisCompletedEvent
import com.gromozeka.remote.protocol.SpeechSynthesisFailedEvent
import com.gromozeka.remote.protocol.SpeechSynthesisStartedEvent
import com.gromozeka.remote.protocol.StartRealtimeTranscriptionRequest
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.StopRealtimeTranscriptionCommand
import com.gromozeka.remote.protocol.StopThreadVoiceSessionCommand
import com.gromozeka.remote.protocol.StopObserveConversationCommand
import com.gromozeka.remote.protocol.StopObserveStateSyncCommand
import com.gromozeka.remote.protocol.StateSyncInvalidatedEvent
import com.gromozeka.remote.protocol.StateSyncObservationFailedEvent
import com.gromozeka.remote.protocol.StateSyncSnapshotResponse
import com.gromozeka.remote.protocol.SynthesizeSpeechStreamCommand
import com.gromozeka.shared.uuid.uuid7
import com.gromozeka.shared.logging.GromozekaLogging
import com.gromozeka.statesync.StateSyncCursor
import com.gromozeka.statesync.StateSyncInvalidation
import com.gromozeka.statesync.StateSyncSnapshot
import com.gromozeka.statesync.observeStateSync
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.client.request.parameter
import io.ktor.client.request.setBody
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import com.gromozeka.domain.service.RealtimeTranscriptionException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class GromozekaWsClient(
    private val url: String = GromozekaRemoteDefaults.REMOTE_URL,
    encoding: RemoteProtocolEncoding = RemoteProtocolEncoding.CBOR,
    internal val httpClient: HttpClient = HttpClient {
        install(WebSockets)
    },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob()),
    private val clientInstanceId: ClientInstanceId,
    private val clientPlatform: RemoteClientPlatform,
    private val sendWebSocketFrame: suspend (DefaultClientWebSocketSession, Frame) -> Unit =
        { session, frame -> session.outgoing.send(frame) },
) {
    private val log = GromozekaLogging.logger("GromozekaWsClient")
    internal val serverHttpBaseUrl = url
        .replaceFirst("wss://", "https://")
        .replaceFirst("ws://", "http://")
        .removeSuffix("/ws")
    private val clientSessionId = ClientSessionId(uuid7())
    private val encodingState = MutableStateFlow(encoding)
    private val connectMutex = Mutex()
    private val registryMutex = Mutex()
    private val _connectionState = MutableStateFlow(RemoteConnectionState(RemoteConnectionState.Status.DISCONNECTED))
    val connectionState: StateFlow<RemoteConnectionState> = _connectionState.asStateFlow()
    private val _presentationDirectives = MutableSharedFlow<ClientPresentationDirective>(extraBufferCapacity = 16)
    val presentationDirectives: SharedFlow<ClientPresentationDirective> = _presentationDirectives.asSharedFlow()

    private var session: DefaultClientWebSocketSession? = null
    private var readerJob: Job? = null
    private var reconnectJob: Job? = null
    private var hasConnected = false
    private var closed = false
    private val pending = mutableMapOf<String, CompletableDeferred<ServerResponse>>()
    private val streams = mutableMapOf<String, Channel<ServerPayload>>()
    private val conversationSubscriptions = mutableMapOf<String, ConversationSubscription>()
    private val stateSubscriptions = mutableMapOf<String, RemoteStateSubscription>()
    private val realtimeTranscriptionSessions = mutableMapOf<String, RealtimeTranscriptionClientSession>()
    private val threadVoiceSessions = mutableMapOf<ThreadVoiceSession.Id, ThreadVoiceSessionClientRegistration>()

    fun reportActivity(kind: ClientActivityKind) {
        scope.launch {
            runCatching {
                send(ReportClientActivityCommand(kind))
            }.onFailure { error ->
                if (error !is CancellationException) {
                    log.warn(error) { "Client activity report failed: kind=$kind" }
                }
            }
        }
    }

    suspend fun request(payload: ClientRequest): ServerResponse = request(payload, null)

    private suspend fun request(payload: ClientRequest, connection: DefaultClientWebSocketSession?): ServerResponse {
        val id = uuid7()
        val deferred = CompletableDeferred<ServerResponse>()
        registryMutex.withLock {
            pending[id] = deferred
        }

        try {
            log.debug { "Request id=$id type=${payload::class.simpleName}" }
            val envelope = GromozekaClientEnvelope(id, payload)
            if (connection == null) sendEnvelope(envelope) else sendEnvelope(connection, envelope)
            return deferred.await().also { response ->
                log.debug { "Response id=$id type=${response::class.simpleName}" }
            }
        } finally {
            withContext(NonCancellable) {
                registryMutex.withLock { pending.remove(id) }
            }
        }
    }

    internal suspend fun getServerResource(path: String): String {
        val response = httpClient.get(serverResourceUrl(path))
        val body = response.bodyAsText()
        check(response.status.isSuccess()) {
            "Server request failed with HTTP ${response.status.value}: $body"
        }
        return body
    }

    internal suspend fun postServerResource(path: String, jsonBody: String? = null): String {
        val response = httpClient.post(serverResourceUrl(path)) {
            if (jsonBody != null) {
                header(io.ktor.http.HttpHeaders.ContentType, "application/json")
                setBody(jsonBody)
            }
        }
        val body = response.bodyAsText()
        check(response.status.isSuccess()) {
            "Server request failed with HTTP ${response.status.value}: $body"
        }
        return body
    }

    internal suspend fun uploadArtifact(
        conversationId: Conversation.Id,
        upload: ArtifactUpload,
    ): String {
        val response = httpClient.post(serverResourceUrl("/api/artifacts")) {
            parameter("conversation_id", conversationId.value)
            parameter("file_name", upload.fileName)
            parameter("purpose", upload.purpose.name)
            contentType(ContentType.parse(upload.mediaType))
            setBody(upload.content)
        }
        val body = response.bodyAsText()
        check(response.status.isSuccess()) {
            "Artifact upload failed with HTTP ${response.status.value}: $body"
        }
        return body
    }

    internal suspend fun getServerResourceBytes(path: String): ByteArray {
        val response = httpClient.get(serverResourceUrl(path))
        check(response.status.isSuccess()) {
            "Server request failed with HTTP ${response.status.value}: ${response.bodyAsText()}"
        }
        return response.body()
    }

    internal suspend fun deleteServerResource(path: String) {
        val response = httpClient.delete(serverResourceUrl(path))
        check(response.status.isSuccess()) {
            "Server request failed with HTTP ${response.status.value}: ${response.bodyAsText()}"
        }
    }

    private fun serverResourceUrl(path: String): String =
        "$serverHttpBaseUrl/${path.trimStart('/')}"

    fun observeConversation(
        conversationId: Conversation.Id,
        afterEventSequence: Long? = null,
    ): Flow<ConversationRuntimeEvent> = channelFlow {
        launch {
            observeConversationEvents(conversationId, afterEventSequence).collect { send(it) }
        }
        launch {
            observeState(ConversationRuntimeStateQuery(conversationId)).collect { snapshot ->
                val payload = snapshot.value as? ConversationRuntimeStatePayload
                    ?: error("Unexpected conversation runtime state payload: ${snapshot.value::class.simpleName}")
                send(
                    ConversationRuntimeEvent.SnapshotUpdated(
                        conversationId = conversationId,
                        snapshot = payload.snapshot,
                        cursorSequence = payload.snapshot.lastEventSequence,
                    )
                )
            }
        }
    }

    fun observeActiveGeneration(
        conversationId: Conversation.Id,
    ): Flow<ActiveGenerationSnapshot?> = flow {
        observeState(ActiveGenerationStateQuery(conversationId)).collect { state ->
            val payload = state.value as? ActiveGenerationStatePayload
                ?: error("Unexpected active generation state payload: ${state.value::class.simpleName}")
            emit(payload.snapshot)
        }
    }

    private fun observeConversationEvents(
        conversationId: Conversation.Id,
        afterEventSequence: Long?,
    ): Flow<ConversationRuntimeEvent> = flow {
        val subscriptionId = uuid7()
        val channel = Channel<ServerPayload>(Channel.UNLIMITED)
        val subscription = ConversationSubscription(
            subscriptionId = subscriptionId,
            conversationId = conversationId,
            afterEventSequence = afterEventSequence,
            channel = channel,
        )
        registryMutex.withLock {
            conversationSubscriptions[subscriptionId] = subscription
        }

        runCatching {
            val connection = ensureConnected()
            if (!connection.newlyConnected) {
                sendObserveConversation(connection.session, subscription)
            }
        }.onFailure { error ->
            if (error is CancellationException) {
                throw error
            }
            log.info(
                "Gromozeka WS initial conversation observation deferred until reconnect: " +
                    "conversation=${conversationId.value} error=${error.message}"
            )
            scheduleReconnect()
        }

        try {
            for (event in channel) {
                val cursorSequence = event.cursorSequenceOrNull()
                if (cursorSequence != null) {
                    val accepted = registryMutex.withLock {
                        val previousSequence = subscription.afterEventSequence ?: 0L
                        if (cursorSequence <= previousSequence && event !is ConversationReplayCompletedEvent) {
                            false
                        } else {
                            subscription.afterEventSequence = if (event is ConversationReplayCompletedEvent && event.historyReset) {
                                cursorSequence
                            } else maxOf(previousSequence, cursorSequence)
                            true
                        }
                    }
                    if (!accepted) continue
                }
                when (event) {
                    is MessageUpsertedEvent -> emit(
                        ConversationRuntimeEvent.MessageEmitted(
                            conversationId = event.conversationId,
                            taskId = event.taskId,
                            turnId = event.turnId,
                            message = event.message,
                            historyThreadId = event.historyThreadId,
                            historyPosition = event.historyPosition,
                            hasMoreContent = event.hasMoreContent,
                            cursorSequence = event.cursorSequence,
                        )
                    )
                    is ConversationExecutionCompletedEvent -> emit(
                        ConversationRuntimeEvent.ExecutionCompleted(
                            conversationId = event.conversationId,
                            shouldNotifyUser = event.shouldNotifyUser,
                            cursorSequence = event.cursorSequence,
                        )
                    )
                    is ConversationCompactionWaitChangedEvent -> emit(ConversationRuntimeEvent.CompactionWaitChanged(
                        event.conversationId, event.taskId, event.waiting,
                    ))
                    is ConversationHistoryChangedEvent -> emit(
                        ConversationRuntimeEvent.HistoryChanged(
                            conversationId = event.conversationId,
                            taskId = event.taskId,
                            kind = event.kind,
                            cursorSequence = event.cursorSequence,
                        )
                    )
                    is ConversationReplayCompletedEvent -> emit(
                        ConversationRuntimeEvent.ReplayCompleted(
                            historyReset = event.historyReset,
                            conversationId = event.conversationId,
                            cursorSequence = event.cursorSequence,
                        )
                    )
                    is ConversationAgentResponseCompletedEvent -> emit(ConversationRuntimeEvent.AgentResponseCompleted(
                        event.conversationId, event.turnId, event.taskId, event.cursorSequence,
                    ))
                    is ConversationAgentTurnFailedEvent -> emit(ConversationRuntimeEvent.AgentTurnFailed(
                        event.conversationId, event.turnId, event.taskId, event.reason, event.cursorSequence,
                    ))
                    is ConversationExecutionFailedEvent -> emit(
                        ConversationRuntimeEvent.ExecutionFailed(
                            conversationId = event.conversationId,
                            message = event.message,
                            failureType = event.type,
                            cursorSequence = event.cursorSequence,
                        )
                    )
                    else -> Unit
                }
            }
        } finally {
            registryMutex.withLock {
                conversationSubscriptions.remove(subscriptionId)
            }
            runCatching { sendIfConnected(StopObserveConversationCommand(subscriptionId)) }
            channel.close()
        }
    }

    private fun ServerPayload.cursorSequenceOrNull(): Long? =
        when (this) {
            is MessageUpsertedEvent -> cursorSequence
            is ConversationHistoryChangedEvent -> cursorSequence
            is ConversationExecutionCompletedEvent -> cursorSequence
            is ConversationAgentResponseCompletedEvent -> cursorSequence
            is ConversationAgentTurnFailedEvent -> cursorSequence
            is ConversationExecutionFailedEvent -> cursorSequence
            else -> null
        }

    internal fun observeState(
        query: RemoteStateSyncQuery,
    ): Flow<StateSyncSnapshot<RemoteStateSyncQuery, RemoteStateSyncPayload>> = flow {
        val subscriptionId = uuid7()
        val channel = Channel<ServerPayload>(Channel.CONFLATED)
        val subscription = RemoteStateSubscription(subscriptionId, query, channel)
        registryMutex.withLock {
            stateSubscriptions[subscriptionId] = subscription
        }

        runCatching {
            val connection = ensureConnected()
            if (!connection.newlyConnected) {
                sendObserveState(connection.session, subscription)
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            scheduleReconnect()
        }

        try {
            val invalidations = flow {
                for (payload in channel) {
                    when (payload) {
                        is StateSyncInvalidatedEvent -> {
                            check(payload.query == query) {
                                "State sync invalidation query ${payload.query} does not match $query"
                            }
                            emit(StateSyncInvalidation(query, payload.cursor.toStateSyncCursor()))
                        }

                        is StateSyncObservationFailedEvent -> error(
                            "State sync observation failed for $query: ${payload.message}"
                        )

                        else -> Unit
                    }
                }
            }
            observeStateSync(
                key = query,
                invalidations = invalidations,
                pull = { invalidation -> pullState(query, invalidation.cursor) },
            ).collect { emit(it) }
        } finally {
            registryMutex.withLock {
                stateSubscriptions.remove(subscriptionId)
            }
            runCatching { sendIfConnected(StopObserveStateSyncCommand(subscriptionId)) }
            channel.close()
        }
    }

    private suspend fun pullState(
        query: RemoteStateSyncQuery,
        invalidationCursor: StateSyncCursor,
    ): StateSyncSnapshot<RemoteStateSyncQuery, RemoteStateSyncPayload> {
        while (true) {
            try {
                return pullStateOnce(query, invalidationCursor)
            } catch (error: RemoteConnectionLostException) {
                scheduleReconnect()
                val state = connectionState.first {
                    it.status == RemoteConnectionState.Status.CONNECTED ||
                        it.status == RemoteConnectionState.Status.CLOSED
                }
                if (state.status == RemoteConnectionState.Status.CLOSED) {
                    throw error
                }
            }
        }
    }

    private suspend fun pullStateOnce(
        query: RemoteStateSyncQuery,
        invalidationCursor: StateSyncCursor,
    ): StateSyncSnapshot<RemoteStateSyncQuery, RemoteStateSyncPayload> {
        val response = requestTyped<PullStateSyncRequest, StateSyncSnapshotResponse>(
            PullStateSyncRequest(query, invalidationCursor.toRemoteStateSyncCursor())
        )
        check(response.query == query) {
            "State sync response query ${response.query} does not match $query"
        }
        return StateSyncSnapshot(
            key = query,
            cursor = response.cursor.toStateSyncCursor(),
            value = response.state,
        )
    }

    fun synthesizeSpeech(
        text: String,
        tone: String,
    ): Flow<ServerPayload> = flow {
        val streamId = uuid7()
        val channel = Channel<ServerPayload>(Channel.UNLIMITED)
        registryMutex.withLock {
            streams[streamId] = channel
        }
        send(SynthesizeSpeechStreamCommand(streamId, text, tone))

        try {
            for (event in channel) {
                emit(event)
                when (event) {
                    is SpeechSynthesisCompletedEvent,
                    is SpeechSynthesisFailedEvent -> break

                    else -> Unit
                }
            }
        } finally {
            registryMutex.withLock {
                streams.remove(streamId)
            }
            channel.close()
        }
    }

    suspend fun startThreadVoiceSession(request: StartThreadVoiceSessionRequest): ThreadVoiceSessionClientSession {
        val connection = ensureConnected().session
        val registration = ThreadVoiceSessionClientRegistration(
            request.sessionId,
            Channel(Channel.UNLIMITED),
            connection,
        )
        registryMutex.withLock {
            check(request.sessionId !in threadVoiceSessions) { "Thread voice session id is already registered" }
            threadVoiceSessions[request.sessionId] = registration
        }
        try {
            val started = when (val response = this.request(request, connection)) {
                is ThreadVoiceSessionStartedResponse -> response
                is ErrorResponse -> response.speechFailure?.let { throw SpeechAvailabilityException(it) }
                    ?: error(response.message)
                else -> error("Unexpected thread voice start response: ${response::class.simpleName}")
            }
            check(started.session.id == request.sessionId) { "Thread voice session response id mismatch" }
            return ThreadVoiceSessionClientSession(started.session, registration.channel)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try {
                    withTimeout(2_000) { cancelThreadVoiceSession(request.sessionId) }
                } catch (cleanupError: Exception) {
                    log.warn { "Thread voice start cancellation could not be sent: type=${cleanupError::class.simpleName}" }
                } finally {
                    closeThreadVoiceSession(request.sessionId)
                }
            }
            throw error
        }
    }

    suspend fun sendThreadVoiceAudioChunk(sessionId: ThreadVoiceSession.Id, chunk: PcmAudioChunk) {
        val registered = registryMutex.withLock { threadVoiceSessions[sessionId] }
            ?: error("Thread voice session is no longer connected")
        try {
            withTimeout(10_000) {
                sendEnvelope(
                    registered.connection,
                    GromozekaClientEnvelope(uuid7(), ThreadVoiceSessionAudioChunkCommand(sessionId, chunk)),
                )
            }
        } catch (error: CancellationException) {
            if (error is TimeoutCancellationException && currentCoroutineContext().isActive) {
                throw IllegalStateException("Thread voice audio connection to Gromozeka timed out", error)
            }
            throw error
        } catch (error: Exception) {
            throw IllegalStateException("Thread voice audio connection to Gromozeka failed", error)
        }
    }

    suspend fun stopThreadVoiceSession(sessionId: ThreadVoiceSession.Id) {
        val registered = registryMutex.withLock { threadVoiceSessions[sessionId] } ?: return
        sendEnvelope(
            registered.connection,
            GromozekaClientEnvelope(uuid7(), StopThreadVoiceSessionCommand(sessionId)),
        )
    }

    suspend fun cancelThreadVoiceSession(sessionId: ThreadVoiceSession.Id) {
        val registered = registryMutex.withLock { threadVoiceSessions[sessionId] } ?: return
        try {
            sendEnvelope(
                registered.connection,
                GromozekaClientEnvelope(uuid7(), CancelThreadVoiceSessionCommand(sessionId)),
            )
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                handleConnectionLoss(registered.connection, error)
            }
            throw error
        }
    }

    suspend fun closeThreadVoiceSession(sessionId: ThreadVoiceSession.Id) {
        registryMutex.withLock { threadVoiceSessions.remove(sessionId) }?.channel?.close()
    }

    suspend fun startRealtimeTranscription(request: StartRealtimeTranscriptionRequest): RealtimeTranscriptionClientSession {
        val connection = ensureConnected().session
        val registered = RealtimeTranscriptionClientSession(request.sessionId, Channel(64), connection)
        registryMutex.withLock {
            check(request.sessionId !in realtimeTranscriptionSessions) { "Realtime transcription session id is already registered" }
            realtimeTranscriptionSessions[request.sessionId] = registered
        }
        try {
            when (val response = this.request(request, connection)) {
                is RealtimeTranscriptionStartedResponse -> check(response.sessionId == request.sessionId) { "Realtime transcription session response id mismatch" }
                is ErrorResponse -> error(response.message)
                else -> error("Unexpected Live start response: ${response::class.simpleName}")
            }
            return registered
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try {
                    withTimeout(2_000) { cancelRealtimeTranscription(request.sessionId) }
                } catch (cleanupError: Exception) {
                    log.warn { "Live start cancellation could not be sent: type=${cleanupError::class.simpleName}" }
                } finally {
                    closeRealtimeTranscriptionSession(request.sessionId)
                }
            }
            throw error
        }
    }

    suspend fun sendRealtimeTranscriptionAudioChunk(sessionId: String, chunk: PcmAudioChunk) {
        val registered = registryMutex.withLock { realtimeTranscriptionSessions[sessionId] }
            ?: throw RealtimeTranscriptionException("Realtime transcription session is no longer connected", retryable = true)
        try {
            withTimeout(10_000) {
                sendEnvelope(
                    registered.connection,
                    GromozekaClientEnvelope(uuid7(), RealtimeTranscriptionAudioChunkCommand(sessionId, chunk)),
                )
            }
        } catch (error: CancellationException) {
            if (error is TimeoutCancellationException && currentCoroutineContext().isActive) {
                throw RealtimeTranscriptionException("Realtime audio connection to Gromozeka timed out", retryable = true, cause = error)
            }
            throw error
        } catch (error: Exception) {
            throw RealtimeTranscriptionException("Realtime audio connection to Gromozeka failed", retryable = true, cause = error)
        }
    }

    suspend fun stopRealtimeTranscription(sessionId: String) {
        val registered = registryMutex.withLock { realtimeTranscriptionSessions[sessionId] } ?: return
        sendEnvelope(registered.connection, GromozekaClientEnvelope(uuid7(), StopRealtimeTranscriptionCommand(sessionId)))
    }

    suspend fun cancelRealtimeTranscription(sessionId: String) {
        val registered = registryMutex.withLock { realtimeTranscriptionSessions[sessionId] } ?: return
        try {
            sendEnvelope(
                registered.connection,
                GromozekaClientEnvelope(uuid7(), CancelRealtimeTranscriptionCommand(sessionId)),
            )
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                handleConnectionLoss(registered.connection, error)
            }
            throw error
        }
    }

    suspend fun closeRealtimeTranscriptionSession(sessionId: String) {
        registryMutex.withLock { realtimeTranscriptionSessions.remove(sessionId) }?.channel?.close()
    }

    private suspend fun send(payload: ClientPayload) {
        sendEnvelope(GromozekaClientEnvelope(uuid7(), payload))
    }

    private suspend fun sendIfConnected(payload: ClientPayload) {
        val activeSession = connectMutex.withLock {
            session?.takeIf { it.isActive }
        } ?: return
        sendEnvelope(activeSession, GromozekaClientEnvelope(uuid7(), payload))
    }

    private suspend fun sendEnvelope(envelope: GromozekaClientEnvelope) {
        val connection = ensureConnected()
        sendEnvelope(connection.session, envelope)
    }

    private suspend fun sendEnvelope(
        activeSession: DefaultClientWebSocketSession,
        envelope: GromozekaClientEnvelope,
    ) {
        try {
            sendEnvelopeRaw(activeSession, envelope)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            handleConnectionLoss(activeSession, error)
            throw error
        }
    }

    private suspend fun sendEnvelopeRaw(
        activeSession: DefaultClientWebSocketSession,
        envelope: GromozekaClientEnvelope,
    ) {
        val frame = when (encodingState.value) {
            RemoteProtocolEncoding.CBOR -> Frame.Binary(true, RemoteProtocolCodec.encodeClientBinary(envelope))
            RemoteProtocolEncoding.JSON -> Frame.Text(RemoteProtocolCodec.encodeClientText(envelope))
        }
        sendWebSocketFrame(activeSession, frame)
    }

    fun setEncoding(encoding: RemoteProtocolEncoding) {
        encodingState.value = encoding
        log.info { "Protocol encoding=${encoding.name}" }
    }

    private suspend fun ensureConnected(reconnectAttempt: Int = 0): ActiveConnection =
        connectMutex.withLock {
            check(!closed) { "Gromozeka WS client is closed" }

            val current = session
            if (current != null && current.isActive) {
                return@withLock ActiveConnection(current, newlyConnected = false)
            }

            _connectionState.value = RemoteConnectionState(
                status = if (hasConnected) {
                    RemoteConnectionState.Status.RECONNECTING
                } else {
                    RemoteConnectionState.Status.CONNECTING
                },
                reconnectAttempt = reconnectAttempt,
                lastError = _connectionState.value.lastError,
            )

            try {
                val newSession = httpClient.webSocketSession(url)
                log.info("Connected")
                sendEnvelopeRaw(
                    newSession,
                    GromozekaClientEnvelope(
                        id = uuid7(),
                        payload = RegisterClientSessionCommand(
                            clientInstanceId = clientInstanceId,
                            clientSessionId = clientSessionId,
                            platform = clientPlatform,
                        ),
                    ),
                )
                session = newSession
                readerJob?.cancel()
                readerJob = scope.launch {
                    readLoop(newSession)
                }
                resubscribe(newSession)
                hasConnected = true
                _connectionState.value = RemoteConnectionState(RemoteConnectionState.Status.CONNECTED)
                ActiveConnection(newSession, newlyConnected = true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                session?.cancel()
                session = null
                _connectionState.value = RemoteConnectionState(
                    status = RemoteConnectionState.Status.OFFLINE,
                    reconnectAttempt = reconnectAttempt,
                    lastError = error.message ?: error.toString(),
                )
                throw error
            }
        }

    private suspend fun readLoop(activeSession: DefaultClientWebSocketSession) {
        var failure: Throwable? = null
        try {
            for (frame in activeSession.incoming) {
                val envelope = when (frame) {
                    is Frame.Binary -> RemoteProtocolCodec.decodeServerBinary(frame.readBytes())
                    is Frame.Text -> RemoteProtocolCodec.decodeServerText(frame.readText())
                    else -> continue
                }
                log.debug { "Incoming id=${envelope.id} type=${envelope.payload::class.simpleName}" }
                when (val payload = envelope.payload) {
                    is ServerResponse -> registryMutex.withLock { pending.remove(envelope.id) }?.complete(payload)
                    is MessageUpsertedEvent -> routeConversationEvent(payload.subscriptionId, payload)
                    is ConversationCompactionWaitChangedEvent -> routeConversationEvent(payload.subscriptionId, payload)
                    is ConversationHistoryChangedEvent -> routeConversationEvent(payload.subscriptionId, payload)
                    is ConversationExecutionCompletedEvent -> routeConversationEvent(payload.subscriptionId, payload)
                    is ConversationReplayCompletedEvent -> routeConversationEvent(payload.subscriptionId, payload)
                    is ConversationAgentResponseCompletedEvent -> routeConversationEvent(payload.subscriptionId, payload)
                    is ConversationAgentTurnFailedEvent -> routeConversationEvent(payload.subscriptionId, payload)
                    is ConversationExecutionFailedEvent -> routeConversationEvent(payload.subscriptionId, payload)
                    is StateSyncInvalidatedEvent -> routeStateEvent(payload.subscriptionId, payload)
                    is StateSyncObservationFailedEvent -> routeStateEvent(payload.subscriptionId, payload)
                    is ClientPresentationDirective -> _presentationDirectives.emit(payload)
                    is SpeechSynthesisStartedEvent -> routeStreamEvent(payload.streamId, payload)
                    is SpeechSynthesisChunkEvent -> routeStreamEvent(payload.streamId, payload)
                    is SpeechSynthesisCompletedEvent -> routeStreamEvent(payload.streamId, payload)
                    is SpeechSynthesisFailedEvent -> routeStreamEvent(payload.streamId, payload)
                    is ThreadVoiceSessionEvent -> routeThreadVoiceSessionEvent(payload)
                    is RealtimeTranscriptionStatusEvent -> routeRealtimeTranscriptionEvent(payload.sessionId, payload)
                    is RealtimeTranscriptionTranscriptEvent -> routeRealtimeTranscriptionEvent(payload.sessionId, payload)
                    is RealtimeTranscriptionCompletedEvent -> routeRealtimeTranscriptionEvent(payload.sessionId, payload)
                    is RealtimeTranscriptionStoppedEvent -> {
                        routeRealtimeTranscriptionEvent(payload.sessionId, payload)
                        closeRealtimeTranscriptionSession(payload.sessionId)
                    }
                    is RealtimeTranscriptionFailedEvent -> {
                        routeRealtimeTranscriptionEvent(payload.sessionId, payload)
                        closeRealtimeTranscriptionSession(payload.sessionId)
                    }
                }
            }
            failure = IllegalStateException("Gromozeka WebSocket closed")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            failure = error
            log.warn(error, "Read loop failed")
        } finally {
            if (!closed && scope.isActive) {
                handleConnectionLoss(
                    activeSession,
                    failure ?: IllegalStateException("Gromozeka WebSocket read loop stopped"),
                )
            }
        }
    }

    private suspend fun resubscribe(activeSession: DefaultClientWebSocketSession) {
        val subscriptions = registryMutex.withLock {
            ResumableSubscriptions(
                conversations = conversationSubscriptions.values.toList(),
                states = stateSubscriptions.values.toList(),
            )
        }
        subscriptions.conversations.forEach { subscription ->
            sendObserveConversationRaw(activeSession, subscription)
        }
        subscriptions.states.forEach { subscription ->
            sendObserveStateRaw(activeSession, subscription)
        }
    }

    private suspend fun sendObserveConversation(
        activeSession: DefaultClientWebSocketSession,
        subscription: ConversationSubscription,
    ) {
        sendEnvelope(
            activeSession,
            observeConversationEnvelope(subscription),
        )
    }

    private suspend fun sendObserveConversationRaw(
        activeSession: DefaultClientWebSocketSession,
        subscription: ConversationSubscription,
    ) {
        sendEnvelopeRaw(
            activeSession,
            observeConversationEnvelope(subscription),
        )
    }

    private suspend fun sendObserveState(
        activeSession: DefaultClientWebSocketSession,
        subscription: RemoteStateSubscription,
    ) {
        sendEnvelope(
            activeSession,
            observeStateEnvelope(subscription),
        )
    }

    private suspend fun sendObserveStateRaw(
        activeSession: DefaultClientWebSocketSession,
        subscription: RemoteStateSubscription,
    ) {
        sendEnvelopeRaw(
            activeSession,
            observeStateEnvelope(subscription),
        )
    }

    private fun observeStateEnvelope(
        subscription: RemoteStateSubscription,
    ): GromozekaClientEnvelope = GromozekaClientEnvelope(
        id = uuid7(),
        payload = ObserveStateSyncCommand(
            subscriptionId = subscription.subscriptionId,
            query = subscription.query,
        ),
    )

    private suspend fun observeConversationEnvelope(
        subscription: ConversationSubscription,
    ): GromozekaClientEnvelope {
        val replayAfterSequence = registryMutex.withLock { subscription.afterEventSequence }
        return GromozekaClientEnvelope(
            id = uuid7(),
            payload = ObserveConversationCommand(
                subscriptionId = subscription.subscriptionId,
                conversationId = subscription.conversationId,
                afterEventSequence = replayAfterSequence,
            ),
        )
    }

    private suspend fun handleConnectionLoss(
        activeSession: DefaultClientWebSocketSession,
        error: Throwable,
    ) {
        val disconnected = connectMutex.withLock {
            if (session !== activeSession || closed) {
                false
            } else {
                session = null
                _connectionState.value = RemoteConnectionState(
                    status = RemoteConnectionState.Status.OFFLINE,
                    lastError = error.message ?: error.toString(),
                )
                true
            }
        }
        if (!disconnected) {
            return
        }

        activeSession.cancel()
        failNonResumableOperations(error)
        scheduleReconnect()
    }

    private suspend fun failNonResumableOperations(error: Throwable) {
        val pendingRequests: List<CompletableDeferred<ServerResponse>>
        val activeStreams: List<Channel<ServerPayload>>
        val activeRealtimeTranscriptionSessions: List<Channel<ServerPayload>>
        val activeThreadVoiceSessions: List<Channel<ThreadVoiceSessionEvent>>
        registryMutex.withLock {
            pendingRequests = pending.values.toList()
            pending.clear()
            activeStreams = streams.values.toList()
            streams.clear()
            activeRealtimeTranscriptionSessions = realtimeTranscriptionSessions.values.map { it.channel }
            realtimeTranscriptionSessions.clear()
            activeThreadVoiceSessions = threadVoiceSessions.values.map { it.channel }
            threadVoiceSessions.clear()
        }
        val connectionError = RemoteConnectionLostException(error)
        pendingRequests.forEach { it.completeExceptionally(connectionError) }
        activeStreams.forEach { it.close(error) }
        activeRealtimeTranscriptionSessions.forEach { it.close(connectionError) }
        activeThreadVoiceSessions.forEach { it.close(connectionError) }
    }

    private suspend fun scheduleReconnect() {
        if (!hasResumableSubscriptions()) {
            return
        }
        connectMutex.withLock {
            if (closed || reconnectJob?.isActive == true) {
                return@withLock
            }
            reconnectJob = scope.launch {
                reconnectLoop()
            }
        }
    }

    private suspend fun reconnectLoop() {
        var attempt = 1
        try {
            while (scope.isActive && !closed && hasResumableSubscriptions()) {
                delay(reconnectDelayMillis(attempt))
                if (!hasResumableSubscriptions()) {
                    return
                }
                try {
                    ensureConnected(reconnectAttempt = attempt)
                    return
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    attempt++
                }
            }
        } finally {
            connectMutex.withLock {
                reconnectJob = null
            }
        }
    }

    private fun reconnectDelayMillis(attempt: Int): Long {
        val exponent = (attempt - 1).coerceIn(0, 5)
        return (RECONNECT_INITIAL_DELAY_MILLIS * (1L shl exponent))
            .coerceAtMost(RECONNECT_MAX_DELAY_MILLIS)
    }

    private suspend fun hasResumableSubscriptions(): Boolean =
        registryMutex.withLock {
            conversationSubscriptions.isNotEmpty() ||
                stateSubscriptions.isNotEmpty()
        }

    private suspend fun routeConversationEvent(subscriptionId: String, payload: ServerPayload) {
        registryMutex.withLock {
            conversationSubscriptions[subscriptionId]?.channel
        }?.send(payload)
    }

    private suspend fun routeStateEvent(subscriptionId: String, payload: ServerPayload) {
        registryMutex.withLock {
            stateSubscriptions[subscriptionId]?.channel
        }?.send(payload)
    }

    private suspend fun routeStreamEvent(streamId: String, payload: ServerPayload) {
        registryMutex.withLock {
            streams[streamId]
        }?.send(payload)
    }

    private suspend fun routeThreadVoiceSessionEvent(event: ThreadVoiceSessionEvent) {
        val sessionId = when (event) {
            is ThreadVoiceSessionStateEvent -> event.session.id
            is ThreadVoiceSegmentFinalizedEvent -> event.segment.sessionId
        }
        val registered = registryMutex.withLock { threadVoiceSessions[sessionId] } ?: return
        registered.channel.send(event)
        if (event is ThreadVoiceSessionStateEvent && event.session.isTerminal) {
            registryMutex.withLock {
                if (threadVoiceSessions[sessionId] === registered) {
                    threadVoiceSessions.remove(sessionId)
                }
            }
            registered.channel.close()
        }
    }

    private suspend fun routeRealtimeTranscriptionEvent(sessionId: String, payload: ServerPayload) {
        val registered = registryMutex.withLock { realtimeTranscriptionSessions[sessionId] } ?: return
        val result = registered.channel.trySend(payload)
        if (!result.isSuccess && !result.isClosed) {
            registered.channel.close(RealtimeTranscriptionException("Realtime event buffer overflow", retryable = true))
            withTimeout(2_000) { cancelRealtimeTranscription(sessionId) }
        }
    }

    fun close() {
        closed = true
        _connectionState.value = RemoteConnectionState(RemoteConnectionState.Status.CLOSED)
        reconnectJob?.cancel()
        reconnectJob = null
        readerJob?.cancel()
        readerJob = null
        session?.cancel()
        session = null
        httpClient.close()
    }

    private data class ActiveConnection(
        val session: DefaultClientWebSocketSession,
        val newlyConnected: Boolean,
    )

    private data class ConversationSubscription(
        val subscriptionId: String,
        val conversationId: Conversation.Id,
        var afterEventSequence: Long?,
        val channel: Channel<ServerPayload>,
    )

    private data class RemoteStateSubscription(
        val subscriptionId: String,
        val query: RemoteStateSyncQuery,
        val channel: Channel<ServerPayload>,
    )

    private data class ResumableSubscriptions(
        val conversations: List<ConversationSubscription>,
        val states: List<RemoteStateSubscription>,
    )

    private companion object {
        const val RECONNECT_INITIAL_DELAY_MILLIS = 500L
        const val RECONNECT_MAX_DELAY_MILLIS = 10_000L
    }
}

internal class RemoteConnectionLostException(
    cause: Throwable,
) : Exception("Gromozeka remote connection was lost", cause)

private fun RemoteStateSyncCursor.toStateSyncCursor(): StateSyncCursor = StateSyncCursor(
    sourceEpoch = sourceEpoch,
    streamEpoch = streamEpoch,
    generation = generation,
)

private fun StateSyncCursor.toRemoteStateSyncCursor(): RemoteStateSyncCursor = RemoteStateSyncCursor(
    sourceEpoch = sourceEpoch,
    streamEpoch = streamEpoch,
    generation = generation,
)

internal class ThreadVoiceSessionClientSession(
    val session: ThreadVoiceSession,
    internal val channel: Channel<ThreadVoiceSessionEvent>,
)

private class ThreadVoiceSessionClientRegistration(
    val sessionId: ThreadVoiceSession.Id,
    val channel: Channel<ThreadVoiceSessionEvent>,
    val connection: DefaultClientWebSocketSession,
)

internal class RealtimeTranscriptionClientSession(
    val sessionId: String,
    internal val channel: Channel<ServerPayload>,
    internal val connection: DefaultClientWebSocketSession,
)

internal suspend inline fun <reified TRequest : ClientRequest, reified TResponse : ServerResponse> GromozekaWsClient.requestTyped(
    payload: TRequest,
): TResponse =
    when (val response = request(payload)) {
        is ErrorResponse -> response.speechFailure?.let { throw SpeechAvailabilityException(it) }
            ?: error(response.message)
        is TResponse -> response
        else -> error("Unexpected response type: $response")
    }
