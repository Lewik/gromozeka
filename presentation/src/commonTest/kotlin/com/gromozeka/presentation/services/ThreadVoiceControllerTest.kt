package com.gromozeka.presentation.services

import com.gromozeka.client.ThreadVoiceClient
import com.gromozeka.client.ThreadVoiceClientSession
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.ThreadVoiceSegmentFinalizedEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionAvailabilityResponse
import com.gromozeka.remote.protocol.ThreadVoiceSessionEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionStateEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class ThreadVoiceControllerTest {
    @Test
    fun `session survives target navigation and stops after microphone flush`() = runTest {
        val actions = mutableListOf<String>()
        val client = FakeClient(actions)
        val audio = FakeAudioStreamer(actions)
        val controller = ThreadVoiceController(client, audio, this)
        val target = ThreadVoiceTarget(CONVERSATION_ID, THREAD_ID, AGENT_ID, "Planning", "Luna")

        controller.start(target, listOf("en"))
        assertEquals(target, controller.state.value.target)
        audio.emit(byteArrayOf(1, 2, 3, 4))
        assertContentEquals(byteArrayOf(1, 2, 3, 4), client.session.sent.single().data)

        client.session.eventsChannel.send(ThreadVoiceSessionStateEvent(client.session.initialState.copy(
            status = ThreadVoiceSession.Status.ACTIVE,
            revision = 1,
        )))
        client.session.eventsChannel.send(ThreadVoiceSegmentFinalizedEvent(segment()))
        advanceUntilIdle()
        assertEquals(ThreadVoicePhase.ACTIVE, controller.state.value.phase)
        assertEquals(1, controller.state.value.finalizedSegments)

        controller.stop()
        assertEquals(ThreadVoicePhase.STOPPED, controller.state.value.phase)
        assertTrue(actions.indexOf("capture.stop") < actions.indexOf("remote.stop"))
    }

    @Test
    fun `connection close without terminal state fails visibly`() = runTest {
        val client = FakeClient(mutableListOf())
        val controller = ThreadVoiceController(client, FakeAudioStreamer(mutableListOf()), this)
        controller.start(ThreadVoiceTarget(CONVERSATION_ID, THREAD_ID, AGENT_ID, "Planning", "Luna"), listOf("en"))

        client.session.eventsChannel.close()
        advanceUntilIdle()

        assertEquals(ThreadVoicePhase.FAILED, controller.state.value.phase)
        assertTrue(controller.state.value.error != null)
    }

    private class FakeClient(private val actions: MutableList<String>) : ThreadVoiceClient {
        private var startedSession: FakeSession? = null
        val session: FakeSession get() = requireNotNull(startedSession)
        override suspend fun availability() = ThreadVoiceSessionAvailabilityResponse(null)
        override suspend fun start(request: StartThreadVoiceSessionRequest): ThreadVoiceClientSession {
            assertEquals(CONVERSATION_ID, request.conversationId)
            return FakeSession(actions, session(request.sessionId)).also { startedSession = it }
        }
    }

    private class FakeSession(
        private val actions: MutableList<String>,
        override val initialState: ThreadVoiceSession,
    ) : ThreadVoiceClientSession {
        val eventsChannel = Channel<ThreadVoiceSessionEvent>(Channel.UNLIMITED)
        override val events: Flow<ThreadVoiceSessionEvent> = eventsChannel.receiveAsFlow()
        val sent = mutableListOf<PcmAudioChunk>()

        override suspend fun send(chunk: PcmAudioChunk) { sent += chunk }
        override suspend fun stop() {
            actions += "remote.stop"
            eventsChannel.send(ThreadVoiceSessionStateEvent(initialState.copy(
                status = ThreadVoiceSession.Status.STOPPED,
                revision = 2,
            )))
            eventsChannel.close()
        }
        override suspend fun cancel() { actions += "remote.cancel"; eventsChannel.close() }
        override suspend fun close() { actions += "remote.close" }
    }

    private class FakeAudioStreamer(private val actions: MutableList<String>) : ClientPcmAudioStreamer {
        override val unavailableReason = null
        private lateinit var onChunk: suspend (PcmAudioChunk) -> Unit
        override suspend fun availableAudioInputs() = listOf(AudioInput.SystemDefault)
        override suspend fun start(scope: kotlinx.coroutines.CoroutineScope, onChunk: suspend (PcmAudioChunk) -> Unit): ClientPcmAudioStreamingSession {
            this.onChunk = onChunk
            return object : ClientPcmAudioStreamingSession {
                override val failure = CompletableDeferred<Throwable>()
                override suspend fun stop() { actions += "capture.stop" }
                override suspend fun cancel() { actions += "capture.cancel" }
            }
        }
        suspend fun emit(bytes: ByteArray) = onChunk(PcmAudioChunk(0, bytes))
    }

    private companion object {
        val NOW = Instant.parse("2026-12-21T15:00:00Z")
        val CONVERSATION_ID = Conversation.Id("conversation")
        val THREAD_ID = Conversation.Thread.Id("thread")
        val AGENT_ID = AgentDefinition.Id("agent")

        fun session(id: ThreadVoiceSession.Id) = ThreadVoiceSession(
            id = id,
            conversationId = CONVERSATION_ID,
            threadId = THREAD_ID,
            agentDefinitionId = AGENT_ID,
            ownerUserId = com.gromozeka.domain.model.User.Id("owner"),
            status = ThreadVoiceSession.Status.PREPARING,
            revision = 0,
            createdAt = NOW,
            updatedAt = NOW,
        )

        fun segment() = ThreadVoiceSession.Segment(
            sessionId = ThreadVoiceSession.Id("initial"),
            segmentId = "segment",
            sequenceNumber = 0,
            speakerId = "1",
            text = "Hello",
        )
    }
}
