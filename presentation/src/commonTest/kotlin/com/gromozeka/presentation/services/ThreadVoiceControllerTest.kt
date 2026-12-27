package com.gromozeka.presentation.services

import com.gromozeka.client.ThreadVoiceClient
import com.gromozeka.client.ThreadVoiceClientSession
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.ThreadVoiceSegmentFinalizedEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionAvailabilityResponse
import com.gromozeka.remote.protocol.ThreadVoiceSessionEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionStateEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
    fun `assistant TTS is replaced with silence without breaking PCM sequence`() = runTest {
        val client = FakeClient(mutableListOf())
        val audio = FakeAudioStreamer(mutableListOf())
        var ttsPlaying = false
        val controller = ThreadVoiceController(client, audio, this) { ttsPlaying }
        controller.start(
            ThreadVoiceTarget(CONVERSATION_ID, THREAD_ID, AGENT_ID, "Planning", "Luna"),
            listOf("en"),
        )

        audio.emit(byteArrayOf(1, 2))
        ttsPlaying = true
        audio.emit(byteArrayOf(3, 4, 5, 6))
        ttsPlaying = false
        audio.emit(byteArrayOf(7, 8))

        assertEquals(listOf(0, 1, 2), client.session.sent.map { it.sequenceNumber })
        assertContentEquals(byteArrayOf(1, 2), client.session.sent[0].data)
        assertContentEquals(ByteArray(4), client.session.sent[1].data)
        assertContentEquals(byteArrayOf(7, 8), client.session.sent[2].data)
        controller.stop()
    }

    @Test
    fun `availability observation reports failures and recovers after configuration and connection changes`() = runTest {
        val client = FakeClient(mutableListOf()).apply {
            unavailableReason = SpeechAvailabilityFailure(
                SpeechAvailabilityFailure.Code.SPEECH_TO_TEXT_DISABLED,
                diagnostic = "Soniox is not configured",
            )
        }
        val controller = ThreadVoiceController(
            client,
            FakeAudioStreamer(mutableListOf()),
            backgroundScope,
            availabilityRefreshMillis = 100,
        )
        backgroundScope.launch { controller.observeAvailability() }

        runCurrent()
        assertTrue(controller.state.value.unavailableReason != null)

        client.unavailableReason = null
        advanceTimeBy(100)
        runCurrent()
        assertNull(controller.state.value.unavailableReason)

        client.availabilityError = IllegalStateException("offline")
        advanceTimeBy(100)
        runCurrent()
        assertTrue(controller.state.value.unavailableReason != null)

        client.availabilityError = null
        advanceTimeBy(100)
        runCurrent()
        assertNull(controller.state.value.unavailableReason)
    }

    @Test
    fun `stop releases a blocked availability check before the next start`() = runTest {
        val client = FakeClient(mutableListOf())
        val firstProbeEnded = CompletableDeferred<Unit>()
        var probes = 0
        client.beforeAvailability = {
            if (++probes == 1) {
                try {
                    awaitCancellation()
                } finally {
                    firstProbeEnded.complete(Unit)
                }
            }
        }
        val controller = ThreadVoiceController(client, FakeAudioStreamer(mutableListOf()), backgroundScope)
        val target = ThreadVoiceTarget(CONVERSATION_ID, THREAD_ID, AGENT_ID, "Planning", "Luna")
        val first = backgroundScope.launch { controller.start(target, listOf("en")) }
        runCurrent()
        assertEquals(1, probes)
        assertTrue(!client.startEntered.isCompleted)

        controller.stop()
        runCurrent()
        assertTrue(first.isCompleted)
        assertEquals(ThreadVoicePhase.CANCELED, controller.state.value.phase)
        val second = backgroundScope.launch { controller.start(target, listOf("en")) }
        runCurrent()

        assertTrue(second.isCompleted, "The stopped probe must not block the next start")
        assertTrue(firstProbeEnded.isCompleted)
        assertEquals(2, probes)
        assertEquals(client.session.initialState.id, controller.state.value.session?.id)
        controller.stop()
    }

    @Test
    fun `canceling a stopped start caller does not cancel its replacement`() = runTest {
        val client = FakeClient(mutableListOf())
        var firstProbe = true
        client.beforeAvailability = {
            if (firstProbe) {
                firstProbe = false
                awaitCancellation()
            }
        }
        val controller = ThreadVoiceController(client, FakeAudioStreamer(mutableListOf()), backgroundScope)
        val target = ThreadVoiceTarget(CONVERSATION_ID, THREAD_ID, AGENT_ID, "Planning", "Luna")
        val first = backgroundScope.launch { controller.start(target, listOf("en")) }
        runCurrent()
        controller.stop()
        val replacement = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            controller.start(target, listOf("en"))
        }
        first.cancelAndJoin()
        runCurrent()

        assertTrue(first.isCancelled)
        assertTrue(replacement.isCompleted)
        assertEquals(client.session.initialState.id, controller.state.value.session?.id)
        controller.stop()
    }

    @Test
    fun `a blocked background availability check times out without blocking start or stopping observation`() = runTest {
        val client = FakeClient(mutableListOf())
        val backgroundProbeEnded = CompletableDeferred<Unit>()
        var probes = 0
        client.beforeAvailability = {
            if (++probes == 1) {
                try {
                    awaitCancellation()
                } finally {
                    backgroundProbeEnded.complete(Unit)
                }
            }
        }
        val controller = ThreadVoiceController(client, FakeAudioStreamer(mutableListOf()), backgroundScope)
        val observation = backgroundScope.launch { controller.observeAvailability() }
        runCurrent()
        assertEquals(1, probes)
        val target = ThreadVoiceTarget(CONVERSATION_ID, THREAD_ID, AGENT_ID, "Planning", "Luna")
        val start = backgroundScope.launch { controller.start(target, listOf("en")) }
        runCurrent()
        assertTrue(!client.startEntered.isCompleted)

        advanceTimeBy(5_000)
        runCurrent()

        assertTrue(start.isCompleted, "A timed-out background probe must release the refresh lock")
        assertTrue(backgroundProbeEnded.isCompleted)
        assertTrue(observation.isActive)
        assertEquals(2, probes)
        assertNull(controller.state.value.unavailableReason)
        assertEquals(client.session.initialState.id, controller.state.value.session?.id)
        controller.stop()
    }

    @Test
    fun `stop and cancel promptly abandon a blocked start and clean a delayed remote session`() = runTest {
        for (stop in listOf(true, false)) {
            val actions = mutableListOf<String>()
            val client = FakeClient(actions).apply { blockStart = true }
            val audio = FakeAudioStreamer(actions)
            val controller = ThreadVoiceController(client, audio, this)
            val startJob = backgroundScope.launch {
                controller.start(
                    ThreadVoiceTarget(CONVERSATION_ID, THREAD_ID, AGENT_ID, "Planning", "Luna"),
                    listOf("en"),
                )
            }

            try {
                client.startEntered.await()
                assertEquals(ThreadVoicePhase.STARTING, controller.state.value.phase)
                if (stop) controller.stop() else controller.cancel()
                runCurrent()

                assertEquals(ThreadVoicePhase.CANCELED, controller.state.value.phase)
                assertTrue(startJob.isCompleted)
                assertTrue("capture.start" !in actions)
            } finally {
                client.releaseStart()
            }
            advanceUntilIdle()

            assertTrue("remote.cancel" in actions, "stop=$stop actions=$actions")
            assertTrue("remote.close" in actions, "stop=$stop actions=$actions")
            assertTrue("capture.start" !in actions)
        }
    }

    @Test
    fun `blocked active cancel is bounded and still finishes locally`() = runTest {
        val actions = mutableListOf<String>()
        val client = FakeClient(actions).apply { blockSessionCancel = true }
        val controller = ThreadVoiceController(client, FakeAudioStreamer(actions), this)
        controller.start(
            ThreadVoiceTarget(CONVERSATION_ID, THREAD_ID, AGENT_ID, "Planning", "Luna"),
            listOf("en"),
        )
        client.session.eventsChannel.send(ThreadVoiceSessionStateEvent(client.session.initialState.copy(
            status = ThreadVoiceSession.Status.ACTIVE,
            revision = 1,
        )))
        runCurrent()

        val cancelJob = backgroundScope.launch { controller.cancel() }
        client.session.cancelEntered.await()
        assertTrue("capture.cancel" in actions)
        assertTrue(!cancelJob.isCompleted)

        advanceTimeBy(4_999)
        runCurrent()
        assertTrue(!cancelJob.isCompleted)
        advanceTimeBy(1)
        runCurrent()

        assertTrue(cancelJob.isCompleted)
        assertEquals(ThreadVoicePhase.CANCELED, controller.state.value.phase)
        assertTrue("remote.close" in actions)
    }

    @Test
    fun `late events from a retired session cannot hide Stop for the current recording`() = runTest {
        val actions = mutableListOf<String>()
        val client = FakeClient(actions).apply { blockSessionCancel = true }
        val audio = FakeAudioStreamer(actions)
        val controller = ThreadVoiceController(client, audio, backgroundScope)
        val target = ThreadVoiceTarget(CONVERSATION_ID, THREAD_ID, AGENT_ID, "Planning", "Luna")
        controller.start(target, listOf("en"))
        val first = client.session
        try {
            audio.fail(IllegalStateException("First capture failed"))
            runCurrent()
            assertTrue(first.cancelEntered.isCompleted)
            assertTrue("capture.cancel" in actions)
            assertEquals(ThreadVoicePhase.FAILED, controller.state.value.phase)

            client.blockSessionCancel = false
            controller.start(target, listOf("en"))
            val second = client.session
            second.eventsChannel.send(ThreadVoiceSessionStateEvent(second.initialState.copy(
                status = ThreadVoiceSession.Status.ACTIVE,
                revision = 1,
            )))
            runCurrent()
            assertEquals(ThreadVoicePhase.ACTIVE, controller.state.value.phase)

            first.eventsChannel.send(ThreadVoiceSegmentFinalizedEvent(segment().copy(sessionId = first.initialState.id)))
            first.eventsChannel.send(ThreadVoiceSessionStateEvent(first.initialState.copy(
                status = ThreadVoiceSession.Status.FAILED,
                failure = ThreadVoiceSession.Failure("Old remote failure", retryable = true),
                revision = 2,
            )))
            runCurrent()
            val pcm = byteArrayOf(1, 2)
            audio.emit(pcm)
            assertContentEquals(pcm, second.sent.single().data)

            val state = controller.state.value
            assertTrue(state.isActive, "Stop must stay available while the second session is recording")
            assertEquals(ThreadVoicePhase.ACTIVE, state.phase)
            assertEquals(second.initialState.id, state.session?.id)
            assertEquals(0, state.finalizedSegments)
            assertNull(state.error)

            controller.stop()
            assertEquals(ThreadVoicePhase.STOPPED, controller.state.value.phase)
            assertEquals(1, second.stopCalls)
            assertEquals(0, first.stopCalls)
        } finally {
            first.releaseCancel()
            runCurrent()
        }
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
        private val startRelease = CompletableDeferred<Unit>()
        val startEntered = CompletableDeferred<Unit>()
        var blockStart = false
        var blockSessionCancel = false
        var unavailableReason: SpeechAvailabilityFailure? = null
        var availabilityError: Throwable? = null
        var beforeAvailability: suspend () -> Unit = {}
        val session: FakeSession get() = requireNotNull(startedSession)
        override suspend fun availability(): ThreadVoiceSessionAvailabilityResponse {
            beforeAvailability()
            availabilityError?.let { throw it }
            return ThreadVoiceSessionAvailabilityResponse(unavailableReason)
        }
        override suspend fun start(request: StartThreadVoiceSessionRequest): ThreadVoiceClientSession {
            assertEquals(CONVERSATION_ID, request.conversationId)
            startEntered.complete(Unit)
            if (blockStart) withContext(NonCancellable) { startRelease.await() }
            return FakeSession(actions, session(request.sessionId), blockSessionCancel).also { startedSession = it }
        }
        fun releaseStart() {
            startRelease.complete(Unit)
        }
    }

    private class FakeSession(
        private val actions: MutableList<String>,
        override val initialState: ThreadVoiceSession,
        private val blockCancel: Boolean,
    ) : ThreadVoiceClientSession {
        val eventsChannel = Channel<ThreadVoiceSessionEvent>(Channel.UNLIMITED)
        val cancelEntered = CompletableDeferred<Unit>()
        private val cancelRelease = CompletableDeferred<Unit>()
        override val events: Flow<ThreadVoiceSessionEvent> = eventsChannel.receiveAsFlow()
        val sent = mutableListOf<PcmAudioChunk>()
        var stopCalls = 0
            private set

        override suspend fun send(chunk: PcmAudioChunk) { sent += chunk }
        override suspend fun stop() {
            stopCalls++
            actions += "remote.stop"
            eventsChannel.send(ThreadVoiceSessionStateEvent(initialState.copy(
                status = ThreadVoiceSession.Status.STOPPED,
                revision = 2,
            )))
            eventsChannel.close()
        }
        override suspend fun cancel() {
            actions += "remote.cancel"
            cancelEntered.complete(Unit)
            if (blockCancel) cancelRelease.await()
            eventsChannel.close()
        }
        override suspend fun close() {
            actions += "remote.close"
            eventsChannel.close()
        }
        fun releaseCancel() {
            cancelRelease.complete(Unit)
        }
    }

    private class FakeAudioStreamer(private val actions: MutableList<String>) : ClientPcmAudioStreamer {
        override val unavailableReason = null
        private lateinit var onChunk: suspend (PcmAudioChunk) -> Unit
        private lateinit var captureFailure: CompletableDeferred<Throwable>
        private var sequenceNumber = 0
        override suspend fun availableAudioInputs() = listOf(AudioInput.SystemDefault)
        override suspend fun start(scope: kotlinx.coroutines.CoroutineScope, onChunk: suspend (PcmAudioChunk) -> Unit): ClientPcmAudioStreamingSession {
            actions += "capture.start"
            this.onChunk = onChunk
            val failureSignal = CompletableDeferred<Throwable>()
            captureFailure = failureSignal
            return object : ClientPcmAudioStreamingSession {
                override val failure = failureSignal
                override suspend fun stop() { actions += "capture.stop" }
                override suspend fun cancel() { actions += "capture.cancel" }
            }
        }
        suspend fun emit(bytes: ByteArray) = onChunk(PcmAudioChunk(sequenceNumber++, bytes))
        fun fail(error: Throwable) {
            check(captureFailure.complete(error))
        }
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
