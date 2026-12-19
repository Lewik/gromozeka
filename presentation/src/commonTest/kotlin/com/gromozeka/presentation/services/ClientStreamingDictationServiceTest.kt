package com.gromozeka.presentation.services

import com.gromozeka.client.RealtimeTranscriptionClient
import com.gromozeka.client.RealtimeTranscriptionRemoteSession
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.presentation.services.translation.localizedText
import com.gromozeka.remote.protocol.LiveInterpreterFailedEvent
import com.gromozeka.remote.protocol.LiveInterpreterStatusEvent
import com.gromozeka.remote.protocol.LiveInterpreterStoppedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionCompletedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import com.gromozeka.remote.protocol.ServerPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ClientStreamingDictationServiceTest {
    @Test
    fun `remote availability failure is exposed before capture`() = runTest {
        val client = FakeRealtimeClient()
        val expected = SpeechAvailabilityFailure(
            SpeechAvailabilityFailure.Code.CONNECTION_DISABLED,
            mapOf("connection" to "disabled-live"),
        )
        client.staticAvailabilityFailure = expected
        val service = ClientStreamingDictationService(client, FakePcmStreamer())

        assertEquals(expected.localizedText(), service.remoteUnavailableReason())
    }

    @Test
    fun `streams microphone chunks and returns ordered final transcripts`() = runTest {
        val client = FakeRealtimeClient()
        val microphone = FakePcmStreamer()
        val service = ClientStreamingDictationService(client, microphone)
        val capture = service.startCapture(backgroundScope)
        microphone.emit(PcmAudioChunk(0, byteArrayOf(1, 2)))
        val starting = async { capture.confirm("dictation-1", listOf("ru")) }
        runCurrent()
        val session = starting.await()
        val remote = client.remote

        remote.output.send(RealtimeTranscriptionCompletedEvent(remote.sessionId, "Hello world."))
        runCurrent()

        assertContentEquals(byteArrayOf(1, 2), remote.chunks.single().data)
        assertEquals(listOf("ru"), client.languages)
        assertEquals("dictation-1", client.requestedSessionId)
        assertEquals(RealtimeTranscriptionResultMode.COMPLETE_TRANSCRIPT, client.resultMode)
        assertFalse(client.sonioxEndpointDetectionEnabled)
        assertEquals("Hello world.", session.stopAndTranscribe().await())
        assertTrue(microphone.session.stopped)
        assertTrue(remote.stopped)
        assertTrue(!remote.cancelled)
        assertTrue(remote.closed)
    }

    @Test
    fun `release before remote readiness preserves and drains speculative audio`() = runTest {
        val client = FakeRealtimeClient().apply { startGate = CompletableDeferred() }
        val microphone = FakePcmStreamer()
        val service = ClientStreamingDictationService(client, microphone)
        val capture = service.startCapture(backgroundScope)
        val first = PcmAudioChunk(0, byteArrayOf(1, 2))
        val second = PcmAudioChunk(1, byteArrayOf(3, 4))
        microphone.emit(first)
        val starting = async { capture.confirm("dictation-delayed", listOf("en")) }
        runCurrent()
        microphone.emit(second)
        capture.stop()

        assertTrue(microphone.session.stopped)
        client.startGate.complete(Unit)
        runCurrent()
        val session = starting.await()
        client.remote.stopAction = { }
        assertEquals(listOf(0, 1), client.remote.chunks.map { it.sequenceNumber })
        assertContentEquals(first.data, client.remote.chunks[0].data)
        assertContentEquals(second.data, client.remote.chunks[1].data)

        val transcript = session.stopAndTranscribe()
        runCurrent()
        assertTrue(client.remote.stopped)
        assertTrue(!transcript.isCompleted)
        client.remote.output.send(RealtimeTranscriptionCompletedEvent(client.remote.sessionId, "Delayed final"))
        client.remote.output.send(LiveInterpreterStoppedEvent(client.remote.sessionId))
        client.remote.output.close()
        runCurrent()
        assertEquals("Delayed final", transcript.await())
    }

    @Test
    fun `finalization handoff waits for microphone release but not provider completion`() = runTest {
        val client = FakeRealtimeClient()
        val microphone = FakePcmStreamer().apply { session.stopGate = CompletableDeferred() }
        val service = ClientStreamingDictationService(client, microphone)
        val capture = service.startCapture(backgroundScope)
        val starting = async { capture.confirm("dictation-release-boundary", listOf("en")) }
        runCurrent()
        val session = starting.await()
        client.remote.stopAction = { }

        val handoff = async { session.stopAndTranscribe() }
        runCurrent()

        assertTrue(microphone.session.stopped)
        assertFalse(handoff.isCompleted)
        microphone.session.stopGate.complete(Unit)
        runCurrent()

        val transcript = handoff.await()
        assertTrue(client.remote.stopped)
        assertFalse(transcript.isCompleted)

        client.remote.output.send(RealtimeTranscriptionCompletedEvent(client.remote.sessionId, "Released final"))
        client.remote.output.send(LiveInterpreterStoppedEvent(client.remote.sessionId))
        client.remote.output.close()
        runCurrent()
        assertEquals("Released final", transcript.await())
    }

    @Test
    fun `provider failure is exposed and finalization fails explicitly`() = runTest {
        val client = FakeRealtimeClient()
        val service = ClientStreamingDictationService(client, FakePcmStreamer())
        val capture = service.startCapture(backgroundScope)
        val starting = async { capture.confirm("dictation-2", listOf("en")) }
        runCurrent()
        val session = starting.await()

        client.remote.output.send(
            LiveInterpreterFailedEvent(client.remote.sessionId, "synthetic provider failure", retryable = true),
        )
        runCurrent()

        assertEquals("synthetic provider failure", session.failure.await().message)
        assertEquals(
            "synthetic provider failure",
            assertFailsWith<Throwable> { session.stopAndTranscribe().await() }.message,
        )
    }

    @Test
    fun `local capture stop is bounded by the finalization deadline`() = runTest {
        val client = FakeRealtimeClient()
        val microphone = FakePcmStreamer().apply { session.stopGate = CompletableDeferred() }
        val service = ClientStreamingDictationService(client, microphone)
        val capture = service.startCapture(backgroundScope)
        val starting = async { capture.confirm("dictation-stop-timeout", listOf("en")) }
        runCurrent()
        val session = starting.await()

        val handoff = async { session.stopAndTranscribe() }
        runCurrent()
        assertTrue(microphone.session.stopped)
        assertFalse(handoff.isCompleted)

        advanceTimeBy(10_001)
        runCurrent()

        val transcript = handoff.await()
        assertFailsWith<TimeoutCancellationException> { transcript.await() }
        assertTrue(microphone.session.cancelled)
        assertTrue(client.remote.cancelled)
        assertTrue(client.remote.closed)
    }

    @Test
    fun `blocked remote stop is bounded by the finalization deadline`() = runTest {
        val client = FakeRealtimeClient()
        val service = ClientStreamingDictationService(client, FakePcmStreamer())
        val capture = service.startCapture(backgroundScope)
        val starting = async { capture.confirm("dictation-remote-stop-timeout", listOf("en")) }
        runCurrent()
        val session = starting.await()
        client.remote.stopAction = { CompletableDeferred<Unit>().await() }

        val transcript = session.stopAndTranscribe()
        runCurrent()
        assertTrue(client.remote.stopped)
        assertTrue(!transcript.isCompleted)

        advanceTimeBy(35_001)
        runCurrent()

        assertFailsWith<TimeoutCancellationException> { transcript.await() }
        assertTrue(client.remote.cancelled)
        assertTrue(client.remote.closed)
    }

    @Test
    fun `cancel interrupts an in-flight finalization`() = runTest {
        val client = FakeRealtimeClient()
        val microphone = FakePcmStreamer().apply { session.stopGate = CompletableDeferred() }
        val service = ClientStreamingDictationService(client, microphone)
        val capture = service.startCapture(backgroundScope)
        val starting = async { capture.confirm("dictation-cancel-finalizing", listOf("en")) }
        runCurrent()
        val session = starting.await()
        val handoff = async { session.stopAndTranscribe() }
        runCurrent()

        session.cancel()
        runCurrent()

        val transcript = handoff.await()
        assertFailsWith<CancellationException> { transcript.await() }
        assertTrue(microphone.session.cancelled)
        assertTrue(client.remote.cancelled)
        assertTrue(client.remote.closed)
    }

    @Test
    fun `speculative cancellation waits for microphone release before the next capture`() = runTest {
        val microphone = ExclusiveReleasePcmStreamer()
        val service = ClientStreamingDictationService(FakeRealtimeClient(), microphone)
        val capture = service.startCapture(backgroundScope)

        val cancelling = async { capture.cancel() }
        runCurrent()
        assertTrue(microphone.firstSession.cancelStarted.isCompleted)
        assertFalse(cancelling.isCompleted)

        microphone.firstRelease.complete(Unit)
        runCurrent()
        cancelling.await()

        val next = service.startCapture(backgroundScope)
        next.cancel()
        assertEquals(2, microphone.starts)
    }

    @Test
    fun `session cancellation waits for microphone release before the next capture`() = runTest {
        val microphone = ExclusiveReleasePcmStreamer()
        val service = ClientStreamingDictationService(FakeRealtimeClient(), microphone)
        val capture = service.startCapture(backgroundScope)
        val starting = async { capture.confirm("dictation-release-cancel", emptyList()) }
        runCurrent()
        val session = starting.await()

        val cancelling = async { session.cancel() }
        runCurrent()
        assertTrue(microphone.firstSession.cancelStarted.isCompleted)
        assertFalse(cancelling.isCompleted)

        microphone.firstRelease.complete(Unit)
        runCurrent()
        cancelling.await()

        val next = service.startCapture(backgroundScope)
        next.cancel()
        assertEquals(2, microphone.starts)
    }

    @Test
    fun `cancelling speculative capture never opens a remote session`() = runTest {
        val client = FakeRealtimeClient()
        val microphone = FakePcmStreamer()
        val service = ClientStreamingDictationService(client, microphone)
        val capture = service.startCapture(backgroundScope)
        microphone.emit(PcmAudioChunk(0, byteArrayOf(1, 2)))

        capture.cancel()

        assertTrue(microphone.session.cancelled)
        assertTrue(!capture.failure.isCompleted)
        assertEquals(0, client.starts)
    }

    @Test
    fun `cancelling dictation stops local capture and closes the remote session`() = runTest {
        val client = FakeRealtimeClient()
        val microphone = FakePcmStreamer()
        val service = ClientStreamingDictationService(client, microphone)
        val capture = service.startCapture(backgroundScope)
        val starting = async { capture.confirm("dictation-3", emptyList()) }
        runCurrent()
        val session = starting.await()

        session.cancel()

        assertTrue(microphone.session.cancelled)
        assertTrue(client.remote.cancelled)
        assertTrue(!client.remote.stopped)
        assertTrue(client.remote.closed)
    }

    private class FakeRealtimeClient : RealtimeTranscriptionClient {
        lateinit var remote: FakeRemote
        var staticAvailabilityFailure: SpeechAvailabilityFailure? = null
        var languages: List<String> = emptyList()
        var requestedSessionId: String? = null
        var resultMode: RealtimeTranscriptionResultMode? = null
        var sonioxEndpointDetectionEnabled = true
        var startGate = CompletableDeferred(Unit)
        var starts = 0

        override suspend fun unavailableReason(): SpeechAvailabilityFailure? = staticAvailabilityFailure

        override suspend fun start(
            languages: List<String>,
            selection: AiRuntimeSelection?,
            nativeTranslationLanguage: String?,
            sonioxEndpointDetectionEnabled: Boolean,
            resultMode: RealtimeTranscriptionResultMode,
            sessionId: String,
        ): RealtimeTranscriptionRemoteSession {
            starts += 1
            startGate.await()
            this.languages = languages
            requestedSessionId = sessionId
            this.sonioxEndpointDetectionEnabled = sonioxEndpointDetectionEnabled
            this.resultMode = resultMode
            return FakeRemote(sessionId).also {
                remote = it
                it.output.trySend(LiveInterpreterStatusEvent(sessionId, "interpreter.status.listening"))
            }
        }
    }

    private class FakeRemote(override val sessionId: String) : RealtimeTranscriptionRemoteSession {
        val output = Channel<ServerPayload>(Channel.UNLIMITED)
        val chunks = mutableListOf<PcmAudioChunk>()
        override val events = output.receiveAsFlow()
        var stopped = false
        var cancelled = false
        var closed = false
        var stopAction: suspend () -> Unit = {
            output.send(LiveInterpreterStoppedEvent(sessionId))
            output.close()
        }

        override suspend fun sendAudioChunk(chunk: PcmAudioChunk) {
            chunks += chunk
        }

        override suspend fun stop() {
            if (stopped) return
            stopped = true
            stopAction()
        }

        override suspend fun cancel() {
            cancelled = true
            output.close()
        }

        override suspend fun close() {
            closed = true
            output.close()
        }
    }

    private class ExclusiveReleasePcmStreamer : ClientPcmAudioStreamer {
        override val unavailableReason = null
        val firstRelease = CompletableDeferred<Unit>()
        lateinit var firstSession: ExclusiveReleasePcmSession
        var starts = 0
        private var active: ExclusiveReleasePcmSession? = null

        override suspend fun start(
            scope: CoroutineScope,
            onChunk: suspend (PcmAudioChunk) -> Unit,
        ): ClientPcmAudioStreamingSession {
            check(active == null) { "Exclusive microphone is already active" }
            starts += 1
            val gate = if (starts == 1) firstRelease else CompletableDeferred(Unit)
            return ExclusiveReleasePcmSession(gate) { session ->
                if (active === session) active = null
            }.also { session ->
                active = session
                if (starts == 1) firstSession = session
            }
        }
    }

    private class ExclusiveReleasePcmSession(
        private val releaseGate: CompletableDeferred<Unit>,
        private val release: (ExclusiveReleasePcmSession) -> Unit,
    ) : ClientPcmAudioStreamingSession {
        override val failure = CompletableDeferred<Throwable>()
        val cancelStarted = CompletableDeferred<Unit>()
        private var released = false

        override suspend fun stop() {
            releaseOnce()
        }

        override suspend fun cancel() {
            cancelStarted.complete(Unit)
            releaseGate.await()
            releaseOnce()
        }

        private fun releaseOnce() {
            if (!released) {
                released = true
                release(this)
            }
        }
    }

    private class FakePcmStreamer : ClientPcmAudioStreamer {
        override val unavailableReason = null
        lateinit var onChunk: suspend (PcmAudioChunk) -> Unit
        val session = FakePcmSession()

        override suspend fun start(
            scope: CoroutineScope,
            onChunk: suspend (PcmAudioChunk) -> Unit,
        ): ClientPcmAudioStreamingSession {
            this.onChunk = onChunk
            return session
        }

        suspend fun emit(chunk: PcmAudioChunk) = onChunk(chunk)
    }

    private class FakePcmSession : ClientPcmAudioStreamingSession {
        override val failure = CompletableDeferred<Throwable>()
        var stopped = false
        var cancelled = false
        var stopGate = CompletableDeferred(Unit)

        override suspend fun stop() {
            stopped = true
            stopGate.await()
        }

        override suspend fun cancel() {
            cancelled = true
        }
    }
}
