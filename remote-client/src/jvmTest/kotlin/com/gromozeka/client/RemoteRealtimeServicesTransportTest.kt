package com.gromozeka.client

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.RealtimeTranscriptionException
import com.gromozeka.remote.protocol.CancelRealtimeTranscriptionCommand
import com.gromozeka.remote.protocol.ConversationMessageTranslatedResponse
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import com.gromozeka.remote.protocol.CancelThreadVoiceSessionCommand
import com.gromozeka.remote.protocol.ClientInstanceId
import com.gromozeka.remote.protocol.ClientPayload
import com.gromozeka.remote.protocol.RealtimeTranscriptionAudioChunkCommand
import com.gromozeka.remote.protocol.ErrorResponse
import com.gromozeka.remote.protocol.GetRealtimeTranscriptionAvailabilityRequest
import com.gromozeka.remote.protocol.GetSettingsRequest
import com.gromozeka.remote.protocol.GromozekaClientEnvelope
import com.gromozeka.remote.protocol.GromozekaServerEnvelope
import com.gromozeka.remote.protocol.RealtimeTranscriptionStartedResponse
import com.gromozeka.remote.protocol.RealtimeTranscriptionStatusEvent
import com.gromozeka.remote.protocol.ThreadVoiceSegmentFinalizedEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionStartedResponse
import com.gromozeka.remote.protocol.ThreadVoiceSessionStateEvent
import com.gromozeka.remote.protocol.RemoteClientPlatform
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.remote.protocol.RealtimeTranscriptionAvailabilityResponse
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import com.gromozeka.remote.protocol.RemoteProtocolCodec
import com.gromozeka.remote.protocol.ServerPayload
import com.gromozeka.remote.protocol.StartRealtimeTranscriptionRequest
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.StopRealtimeTranscriptionCommand
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

class RemoteRealtimeServicesTransportTest {
    private val selection = AiRuntimeSelection(AiModelConfiguration.Id("live-test"))

    @Test
    fun `realtime availability uses an independent typed RPC`() = testApplication {
        val expected = SpeechAvailabilityFailure(
            SpeechAvailabilityFailure.Code.CONNECTION_DISABLED,
            mapOf("connection" to "disabled-live"),
        )
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                incoming.receive()
                val request = incoming.receive().envelope()
                assertEquals(GetRealtimeTranscriptionAvailabilityRequest, request.payload)
                sendPayload(request.id, RealtimeTranscriptionAvailabilityResponse(expected))
            } }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("live-availability"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) {
                assertEquals(expected, RemoteRealtimeTranscriptionService(client).unavailableReason())
            }
        } finally {
            client.close()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun `events arriving before the start response are not lost`() = testApplication {
        val stopped = CompletableDeferred<Unit>()
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                incoming.receive()
                val request = incoming.receive().envelope()
                val start = request.payload as StartRealtimeTranscriptionRequest
                assertTrue(start.sonioxEndpointDetectionEnabled)
                sendPayload("early-status", RealtimeTranscriptionStatusEvent(start.sessionId, "voice.status.listening"))
                sendPayload(request.id, RealtimeTranscriptionStartedResponse(start.sessionId))
                val cancel = incoming.receive().envelope().payload as CancelRealtimeTranscriptionCommand
                assertEquals(start.sessionId, cancel.sessionId)
                stopped.complete(Unit)
            } }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("live-early"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) {
                val session = RemoteRealtimeTranscriptionService(client).start(
                    listOf("he", "en", "ru"),
                    selection,
                    sonioxEndpointDetectionEnabled = true,
                )
                val status = session.events.first() as RealtimeTranscriptionStatusEvent
                assertEquals("voice.status.listening", status.messageKey)
                session.close()
                stopped.await()
            }
        } finally {
            client.close()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun `thread voice state arriving before start response remains attached to the registered session`() = testApplication {
        val canceled = CompletableDeferred<Unit>()
        val sessionId = ThreadVoiceSession.Id("thread-voice-early")
        val conversationId = Conversation.Id("conversation-1")
        val threadId = Conversation.Thread.Id("thread-1")
        val agentId = AgentDefinition.Id("agent-1")
        val at = Instant.parse("2026-12-20T17:00:00Z")
        val preparing = ThreadVoiceSession(
            id = sessionId,
            conversationId = conversationId,
            threadId = threadId,
            agentDefinitionId = agentId,
            ownerUserId = User.Id("user-1"),
            status = ThreadVoiceSession.Status.PREPARING,
            revision = 0,
            createdAt = at,
            updatedAt = at,
        )
        val segment = ThreadVoiceSession.Segment(
            sessionId = sessionId,
            segmentId = "soniox-1",
            sequenceNumber = 0,
            speakerId = "1",
            text = "hello",
            language = "en",
            startMillis = 100,
            endMillis = 500,
        )
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                incoming.receive()
                val request = incoming.receive().envelope()
                val start = request.payload as StartThreadVoiceSessionRequest
                assertEquals(sessionId, start.sessionId)
                sendPayload(
                    "early-active",
                    ThreadVoiceSessionStateEvent(
                        preparing.copy(status = ThreadVoiceSession.Status.ACTIVE, revision = 1),
                    ),
                )
                sendPayload(request.id, ThreadVoiceSessionStartedResponse(preparing))
                sendPayload("finalized", ThreadVoiceSegmentFinalizedEvent(segment))
                val cancel = incoming.receive().envelope().payload as CancelThreadVoiceSessionCommand
                assertEquals(sessionId, cancel.sessionId)
                canceled.complete(Unit)
            } }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("thread-voice-early"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) {
                val session = client.startThreadVoiceSession(
                    StartThreadVoiceSessionRequest(sessionId, conversationId, threadId, agentId),
                )
                assertEquals(0, session.session.revision)
                val active = session.channel.receive() as ThreadVoiceSessionStateEvent
                assertEquals(ThreadVoiceSession.Status.ACTIVE, active.session.status)
                assertEquals(1, active.session.revision)
                assertEquals(segment, (session.channel.receive() as ThreadVoiceSegmentFinalizedEvent).segment)
                client.cancelThreadVoiceSession(sessionId)
                canceled.await()
            }
        } finally {
            client.close()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun `canceling thread voice start before the response cancels only that session`() = testApplication {
        val started = CompletableDeferred<ThreadVoiceSession.Id>()
        val canceled = CompletableDeferred<ThreadVoiceSession.Id>()
        val sessionId = ThreadVoiceSession.Id("thread-voice-pending")
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                incoming.receive()
                val start = incoming.receive().envelope().payload as StartThreadVoiceSessionRequest
                started.complete(start.sessionId)
                val cancel = incoming.receive().envelope().payload as CancelThreadVoiceSessionCommand
                canceled.complete(cancel.sessionId)

                val next = incoming.receive().envelope()
                assertEquals(GetSettingsRequest, next.payload)
                sendPayload(next.id, ErrorResponse(message = "Original socket still open"))
            } }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("thread-voice-pending-cancel"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) {
                val starting = launch {
                    RemoteThreadVoiceService(client).start(StartThreadVoiceSessionRequest(
                        sessionId, Conversation.Id("conversation-1"), Conversation.Thread.Id("thread-1"), AgentDefinition.Id("agent-1"),
                    ))
                }
                assertEquals(sessionId, started.await())
                starting.cancelAndJoin()
                assertEquals(sessionId, canceled.await())
                assertEquals("Original socket still open", (client.request(GetSettingsRequest) as ErrorResponse).message)
            }
        } finally {
            client.close()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun `blocked thread voice cancel invalidates the owning socket without retrying the send`() = testApplication {
        val disconnected = CompletableDeferred<Unit>()
        val sessionId = ThreadVoiceSession.Id("thread-voice-blocked-cancel")
        val conversationId = Conversation.Id("conversation-1")
        val threadId = Conversation.Thread.Id("thread-1")
        val agentId = AgentDefinition.Id("agent-1")
        val at = Instant.parse("2026-12-20T17:00:00Z")
        val preparing = ThreadVoiceSession(
            id = sessionId,
            conversationId = conversationId,
            threadId = threadId,
            agentDefinitionId = agentId,
            ownerUserId = User.Id("user-1"),
            status = ThreadVoiceSession.Status.PREPARING,
            revision = 0,
            createdAt = at,
            updatedAt = at,
        )
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                incoming.receive()
                val request = incoming.receive().envelope()
                request.payload as StartThreadVoiceSessionRequest
                sendPayload(request.id, ThreadVoiceSessionStartedResponse(preparing))
                sendPayload("active", ThreadVoiceSessionStateEvent(preparing.copy(
                    status = ThreadVoiceSession.Status.ACTIVE,
                    revision = 1,
                )))
                try {
                    for (frame in incoming) {
                        error("Blocked Thread Voice cancel must not reach the Server fixture: ${frame.envelope().payload}")
                    }
                } finally {
                    disconnected.complete(Unit)
                }
            } }
        }
        val owner = SupervisorJob()
        val cancelAttempts = AtomicInteger()
        val cancelBlocked = CompletableDeferred<Unit>()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("thread-voice-blocked-cancel"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
            sendWebSocketFrame = { connection, frame ->
                if (frame.envelope().payload is CancelThreadVoiceSessionCommand) {
                    cancelAttempts.incrementAndGet()
                    cancelBlocked.complete(Unit)
                    awaitCancellation()
                }
                connection.outgoing.send(frame)
            },
        )
        try {
            withTimeout(10_000) {
                val session = RemoteThreadVoiceService(client).start(
                    StartThreadVoiceSessionRequest(sessionId, conversationId, threadId, agentId),
                )
                assertEquals(
                    ThreadVoiceSession.Status.ACTIVE,
                    (session.events.first() as ThreadVoiceSessionStateEvent).session.status,
                )

                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(500) { session.cancel() }
                }

                cancelBlocked.await()
                disconnected.await()
                assertEquals(1, cancelAttempts.get())
                assertEquals(RemoteConnectionState.Status.OFFLINE, client.connectionState.value.status)
                assertFailsWith<RemoteConnectionLostException> { session.events.first() }
                session.close()
                assertEquals(1, cancelAttempts.get())
            }
        } finally {
            client.close()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun `an old thread voice session never sends audio stop or cancel to a reconnected socket`() = testApplication {
        val disconnect = CompletableDeferred<Unit>()
        val connections = AtomicInteger()
        val foreignCommands = Channel<ClientPayload>(Channel.UNLIMITED)
        val sessionId = ThreadVoiceSession.Id("thread-voice-disconnect")
        val conversationId = Conversation.Id("conversation-1")
        val threadId = Conversation.Thread.Id("thread-1")
        val agentId = AgentDefinition.Id("agent-1")
        val at = Instant.parse("2026-12-20T17:00:00Z")
        val active = ThreadVoiceSession(
            id = sessionId,
            conversationId = conversationId,
            threadId = threadId,
            agentDefinitionId = agentId,
            ownerUserId = User.Id("user-1"),
            status = ThreadVoiceSession.Status.ACTIVE,
            revision = 1,
            createdAt = at,
            updatedAt = at,
        )
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                val number = connections.incrementAndGet()
                incoming.receive()
                if (number == 1) {
                    val request = incoming.receive().envelope()
                    request.payload as StartThreadVoiceSessionRequest
                    sendPayload(request.id, ThreadVoiceSessionStartedResponse(active.copy(
                        status = ThreadVoiceSession.Status.PREPARING,
                        revision = 0,
                    )))
                    sendPayload("active", ThreadVoiceSessionStateEvent(active))
                    disconnect.await()
                    close()
                } else {
                    for (frame in incoming) {
                        val envelope = frame.envelope()
                        when (val payload = envelope.payload) {
                            GetSettingsRequest -> sendPayload(envelope.id, ErrorResponse(message = "synthetic fixture response"))
                            else -> foreignCommands.send(payload)
                        }
                    }
                }
            } }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("thread-voice-disconnect"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) {
                val session = client.startThreadVoiceSession(
                    StartThreadVoiceSessionRequest(sessionId, conversationId, threadId, agentId),
                )
                assertEquals(
                    ThreadVoiceSession.Status.ACTIVE,
                    (session.channel.receive() as ThreadVoiceSessionStateEvent).session.status,
                )
                disconnect.complete(Unit)
                assertFailsWith<RemoteConnectionLostException> { session.channel.receive() }
                client.request(GetSettingsRequest)
                assertEquals(2, connections.get())
                assertFailsWith<IllegalStateException> {
                    client.sendThreadVoiceAudioChunk(sessionId, PcmAudioChunk(0, byteArrayOf(0, 0)))
                }
                client.stopThreadVoiceSession(sessionId)
                client.cancelThreadVoiceSession(sessionId)
                client.request(GetSettingsRequest)
                assertTrue(foreignCommands.tryReceive().isFailure)
            }
        } finally {
            disconnect.complete(Unit)
            client.close()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun `an old live session never sends audio commit or stop to a reconnected socket`() = testApplication {
        val disconnect = CompletableDeferred<Unit>()
        val connections = AtomicInteger()
        val foreignCommands = Channel<ClientPayload>(Channel.UNLIMITED)
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                val number = connections.incrementAndGet()
                incoming.receive()
                if (number == 1) {
                    val request = incoming.receive().envelope()
                    val start = request.payload as StartRealtimeTranscriptionRequest
                    sendPayload(request.id, RealtimeTranscriptionStartedResponse(start.sessionId))
                    sendPayload("ready", RealtimeTranscriptionStatusEvent(start.sessionId, "voice.status.listening"))
                    disconnect.await()
                    close()
                } else {
                    for (frame in incoming) {
                        val envelope = frame.envelope()
                        when (val payload = envelope.payload) {
                            GetSettingsRequest -> sendPayload(envelope.id, ErrorResponse(message = "synthetic fixture response"))
                            else -> foreignCommands.send(payload)
                        }
                    }
                }
            } }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("live-reconnect"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) {
                val old = RemoteRealtimeTranscriptionService(client).start(emptyList(), selection)
                old.events.first()
                disconnect.complete(Unit)
                assertTrue(assertFailsWith<RealtimeTranscriptionException> { old.events.first() }.retryable)
                client.request(GetSettingsRequest)
                assertEquals(2, connections.get())
                assertFailsWith<RealtimeTranscriptionException> { old.sendAudioChunk(PcmAudioChunk(0, byteArrayOf(0, 0))) }
                old.close()
                client.request(GetSettingsRequest)
                assertTrue(foreignCommands.tryReceive().isFailure)
                assertEquals(RemoteConnectionState.Status.CONNECTED, client.connectionState.value.status)
            }
        } finally {
            disconnect.complete(Unit)
            client.close()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun `conversation translation uses an independent typed RPC without an active ASR session`() = testApplication {
        val request = TranslateConversationMessageRequest(
            Conversation.Id("conversation"),
            Conversation.Thread.Id("thread"),
            Conversation.Message.Id("message"),
            AgentDefinition.Id("agent"),
            "he",
        )
        val expected = ConversationMessageTranslatedResponse(
            request.messageId,
            "he",
            "תרגום",
            "a".repeat(64),
        )
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                incoming.receive()
                val incomingRequest = incoming.receive().envelope()
                assertEquals(request, incomingRequest.payload)
                sendPayload(incomingRequest.id, expected)
            } }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws", httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("live-text"), clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) { assertEquals(expected, RemoteTextTranslationService(client).translate(request)) }
        } finally { client.close(); owner.cancelAndJoin() }
    }

    @Test
    fun `audio chunks and stop retain their WebSocket order`() = testApplication {
        val observed = CompletableDeferred<List<ClientPayload>>()
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                incoming.receive()
                val request = incoming.receive().envelope()
                val start = request.payload as StartRealtimeTranscriptionRequest
                assertEquals(RealtimeTranscriptionResultMode.COMPLETE_TRANSCRIPT, start.resultMode)
                sendPayload(request.id, RealtimeTranscriptionStartedResponse(start.sessionId))
                sendPayload("ready", RealtimeTranscriptionStatusEvent(start.sessionId, "voice.status.listening"))
                observed.complete((0 until 3).map { incoming.receive().envelope().payload })
            } }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws", httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined), clientInstanceId = ClientInstanceId("live-manual"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) {
                val session = RemoteRealtimeTranscriptionService(client).start(
                    listOf("en"),
                    selection,
                    resultMode = RealtimeTranscriptionResultMode.COMPLETE_TRANSCRIPT,
                )
                session.events.first()
                val first = PcmAudioChunk(0, byteArrayOf(0, 1))
                val second = PcmAudioChunk(1, byteArrayOf(0, 2))
                session.sendAudioChunk(first)
                session.sendAudioChunk(second)
                session.stop()
                val commands = observed.await()
                assertEquals(3, commands.size)
                val a = commands[0] as RealtimeTranscriptionAudioChunkCommand
                val b = commands[1] as RealtimeTranscriptionAudioChunkCommand
                assertEquals(session.sessionId, a.sessionId)
                assertEquals(session.sessionId, b.sessionId)
                assertEquals(0, a.chunk.sequenceNumber)
                assertEquals(1, b.chunk.sequenceNumber)
                assertContentEquals(first.data, a.chunk.data)
                assertContentEquals(second.data, b.chunk.data)
                assertEquals(StopRealtimeTranscriptionCommand(session.sessionId), commands[2])
                session.close()
            }
        } finally { client.close(); owner.cancelAndJoin() }
    }

    @Test
    fun `blocked realtime cancel invalidates the owning socket without retrying the send`() = testApplication {
        val disconnected = CompletableDeferred<Unit>()
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                incoming.receive()
                val request = incoming.receive().envelope()
                val start = request.payload as StartRealtimeTranscriptionRequest
                sendPayload(request.id, RealtimeTranscriptionStartedResponse(start.sessionId))
                sendPayload("ready", RealtimeTranscriptionStatusEvent(start.sessionId, "voice.status.listening"))
                try {
                    for (frame in incoming) {
                        error("Blocked Cancel must not reach the Server fixture: ${frame.envelope().payload}")
                    }
                } finally {
                    disconnected.complete(Unit)
                }
            } }
        }
        val owner = SupervisorJob()
        val cancelAttempts = AtomicInteger()
        val cancelBlocked = CompletableDeferred<Unit>()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("live-blocked-cancel"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
            sendWebSocketFrame = { connection, frame ->
                if (frame.envelope().payload is CancelRealtimeTranscriptionCommand) {
                    cancelAttempts.incrementAndGet()
                    cancelBlocked.complete(Unit)
                    awaitCancellation()
                }
                connection.outgoing.send(frame)
            },
        )
        try {
            withTimeout(10_000) {
                val session = RemoteRealtimeTranscriptionService(client).start(emptyList(), selection)
                session.events.first()

                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(500) { session.cancel() }
                }

                cancelBlocked.await()
                disconnected.await()
                assertEquals(1, cancelAttempts.get())
                assertEquals(RemoteConnectionState.Status.OFFLINE, client.connectionState.value.status)
                assertTrue(assertFailsWith<RealtimeTranscriptionException> { session.events.first() }.retryable)
                session.close()
                assertEquals(1, cancelAttempts.get())
            }
        } finally {
            client.close()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun `cancel overrides an in-flight graceful stop with a distinct command`() = testApplication {
        val observed = CompletableDeferred<List<ClientPayload>>()
        application {
            install(WebSockets)
            routing { webSocket("/ws") {
                incoming.receive()
                val request = incoming.receive().envelope()
                val start = request.payload as StartRealtimeTranscriptionRequest
                sendPayload(request.id, RealtimeTranscriptionStartedResponse(start.sessionId))
                sendPayload("ready", RealtimeTranscriptionStatusEvent(start.sessionId, "voice.status.listening"))
                observed.complete((0 until 2).map { incoming.receive().envelope().payload })
            } }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws", httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined), clientInstanceId = ClientInstanceId("live-cancel"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) {
                val session = RemoteRealtimeTranscriptionService(client).start(emptyList(), selection)
                session.events.first()
                session.stop()
                session.cancel()
                assertEquals(
                    listOf(
                        StopRealtimeTranscriptionCommand(session.sessionId),
                        CancelRealtimeTranscriptionCommand(session.sessionId),
                    ),
                    observed.await(),
                )
                session.close()
            }
        } finally { client.close(); owner.cancelAndJoin() }
    }

    private fun Frame.envelope(): GromozekaClientEnvelope = when (this) {
        is Frame.Binary -> RemoteProtocolCodec.decodeClientBinary(data)
        is Frame.Text -> RemoteProtocolCodec.decodeClientText(readText())
        else -> error("Unexpected fixture frame: $frameType")
    }

    private suspend fun DefaultWebSocketServerSession.sendPayload(id: String, payload: ServerPayload) {
        send(Frame.Binary(true, RemoteProtocolCodec.encodeServerBinary(GromozekaServerEnvelope(id, payload))))
    }
}
