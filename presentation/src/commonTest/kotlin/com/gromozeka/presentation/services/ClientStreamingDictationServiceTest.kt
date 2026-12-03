package com.gromozeka.presentation.services

import com.gromozeka.client.RealtimeTranscriptionClient
import com.gromozeka.client.RealtimeTranscriptionRemoteSession
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.remote.protocol.LiveInterpreterFailedEvent
import com.gromozeka.remote.protocol.LiveInterpreterStatusEvent
import com.gromozeka.remote.protocol.LiveInterpreterStoppedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionCompletedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import com.gromozeka.remote.protocol.ServerPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ClientStreamingDictationServiceTest {
    @Test
    fun `streams microphone chunks and returns ordered final transcripts`() = runTest {
        val client = FakeRealtimeClient()
        val microphone = FakePcmStreamer()
        val service = ClientStreamingDictationService(client, microphone)
        val starting = async {
            service.start(backgroundScope, "dictation-1", listOf("ru"))
        }
        runCurrent()
        val session = starting.await()
        val remote = client.remote

        microphone.emit(PcmAudioChunk(0, byteArrayOf(1, 2)))
        remote.output.send(RealtimeTranscriptionCompletedEvent(remote.sessionId, "Hello world."))
        runCurrent()

        assertContentEquals(byteArrayOf(1, 2), remote.chunks.single().data)
        assertEquals(listOf("ru"), client.languages)
        assertEquals("dictation-1", client.requestedSessionId)
        assertEquals(RealtimeTranscriptionResultMode.COMPLETE_TRANSCRIPT, client.resultMode)
        assertEquals("Hello world.", session.stopAndTranscribe().await())
        assertTrue(microphone.session.stopped)
        assertTrue(remote.stopped)
        assertTrue(remote.closed)
    }

    @Test
    fun `release stops the microphone before the provider finishes the transcript`() = runTest {
        val client = FakeRealtimeClient()
        val microphone = FakePcmStreamer()
        val service = ClientStreamingDictationService(client, microphone)
        val starting = async { service.start(backgroundScope, "dictation-delayed", listOf("en")) }
        runCurrent()
        val session = starting.await()
        client.remote.stopAction = { }

        val transcript = session.stopAndTranscribe()

        assertTrue(microphone.session.stopped)
        assertTrue(client.remote.stopped)
        assertTrue(!transcript.isCompleted)
        client.remote.output.send(RealtimeTranscriptionCompletedEvent(client.remote.sessionId, "Delayed final"))
        client.remote.output.send(LiveInterpreterStoppedEvent(client.remote.sessionId))
        client.remote.output.close()
        runCurrent()
        assertEquals("Delayed final", transcript.await())
    }

    @Test
    fun `provider failure is exposed and finalization fails explicitly`() = runTest {
        val client = FakeRealtimeClient()
        val service = ClientStreamingDictationService(client, FakePcmStreamer())
        val starting = async { service.start(backgroundScope, "dictation-2", listOf("en")) }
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
    fun `cancelling dictation stops local capture and closes the remote session`() = runTest {
        val client = FakeRealtimeClient()
        val microphone = FakePcmStreamer()
        val service = ClientStreamingDictationService(client, microphone)
        val starting = async { service.start(backgroundScope, "dictation-3", emptyList()) }
        runCurrent()
        val session = starting.await()

        session.cancel()

        assertTrue(microphone.session.cancelled)
        assertTrue(client.remote.closed)
    }

    private class FakeRealtimeClient : RealtimeTranscriptionClient {
        lateinit var remote: FakeRemote
        var languages: List<String> = emptyList()
        var requestedSessionId: String? = null
        var resultMode: RealtimeTranscriptionResultMode? = null

        override suspend fun start(
            languages: List<String>,
            selection: AiRuntimeSelection?,
            nativeTranslationLanguage: String?,
            resultMode: RealtimeTranscriptionResultMode,
            sessionId: String,
        ): RealtimeTranscriptionRemoteSession {
            this.languages = languages
            requestedSessionId = sessionId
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

        override suspend fun close() {
            closed = true
            output.close()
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

        override suspend fun stop() {
            stopped = true
        }

        override fun cancel() {
            cancelled = true
        }
    }
}
