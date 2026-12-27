package com.gromozeka.presentation.services

import com.gromozeka.presentation.services.translation.LocalizedTextException
import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.PcmByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SequencedPcmAudioStreamerTest {
    @Test
    fun `microphone PCM is delivered once in order without a retained recording`() = runTest {
        val capture = FakeCapture()
        var streamingStarts = 0
        var selectedInput: AudioInput.Id? = null
        val recorder = object : ClientAudioRecorder {
            override val supportsStreamingAudioChunks = true
            override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession = error("Must not retain a Live recording")
            override suspend fun startStreaming(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioCaptureSession {
                streamingStarts += 1
                selectedInput = inputId
                return capture
            }
        }
        val expectedInput = AudioInput.Id("external-microphone")
        val received = mutableListOf<PcmAudioChunk>()
        val session = SequencedPcmAudioStreamer(recorder) { expectedInput }
            .start(backgroundScope) { received += it }
        val first = byteArrayOf(1, 2, 3, 4)
        val second = byteArrayOf(5, 6)
        capture.chunks.send(first)
        capture.chunks.send(second)
        runCurrent()
        assertEquals(1, streamingStarts)
        assertEquals(expectedInput, selectedInput)
        assertEquals(listOf(0, 1), received.map { it.sequenceNumber })
        assertContentEquals(first, received[0].data)
        assertContentEquals(second, received[1].data)
        assertEquals(PcmByteOrder.BIG_ENDIAN, received[0].byteOrder)
        assertEquals(16_000, received[0].sampleRate)
        session.stop()
        assertTrue(capture.stopped)
        assertEquals(2, received.size)
    }

    @Test
    fun `stop waits until the last queued PCM callback has finished`() = runTest {
        val capture = FakeCapture()
        val recorder = object : ClientAudioRecorder {
            override val supportsStreamingAudioChunks = true
            override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession = error("Must not retain Realtime audio")
            override suspend fun startStreaming(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioCaptureSession = capture
        }
        val entered = CompletableDeferred<Unit>()
        val allowSend = CompletableDeferred<Unit>()
        var delivered = false
        val session = SequencedPcmAudioStreamer(recorder).start(backgroundScope) {
            entered.complete(Unit)
            allowSend.await()
            delivered = true
        }
        capture.chunks.send(byteArrayOf(1, 2))
        runCurrent()
        assertTrue(entered.isCompleted)
        val stop = backgroundScope.launch { session.stop() }
        runCurrent()
        assertTrue(!stop.isCompleted)
        allowSend.complete(Unit)
        runCurrent()
        assertTrue(delivered)
        assertTrue(stop.isCompleted)
    }

    @Test
    fun `cancel waits for platform microphone release`() = runTest {
        val release = CompletableDeferred<Unit>()
        val capture = FakeCapture(cancelGate = release)
        val recorder = object : ClientAudioRecorder {
            override val supportsStreamingAudioChunks = true
            override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession =
                error("Must not retain Realtime audio")
            override suspend fun startStreaming(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioCaptureSession = capture
        }
        val session = SequencedPcmAudioStreamer(recorder).start(backgroundScope) { }

        val cancel = backgroundScope.launch { session.cancel() }
        runCurrent()

        assertTrue(capture.cancelStarted.isCompleted)
        assertTrue(!cancel.isCompleted)
        release.complete(Unit)
        runCurrent()

        assertTrue(cancel.isCompleted)
        assertTrue(capture.stopped)
    }

    @Test
    fun `downstream send failure is exposed and stop does not hide it`() = runTest {
        val capture = FakeCapture()
        val recorder = object : ClientAudioRecorder {
            override val supportsStreamingAudioChunks = true
            override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession = error("Must not retain audio")
            override suspend fun startStreaming(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioCaptureSession = capture
        }
        val expected = IllegalStateException("synthetic downstream failure")
        val session = SequencedPcmAudioStreamer(recorder).start(backgroundScope) { throw expected }

        capture.chunks.send(byteArrayOf(1, 2))
        runCurrent()

        assertEquals(expected, session.failure.await())
        assertEquals(expected, assertFailsWith<IllegalStateException> { session.stop() })
    }

    @Test
    fun `microphone metadata operations are delegated without starting capture`() = runTest {
        var permissionGranted = false
        var requests = 0
        val inputs = listOf(AudioInput.SystemDefault, AudioInput(AudioInput.Id("usb"), "USB microphone"))
        val recorder = object : ClientAudioRecorder {
            override suspend fun isMicrophonePermissionGranted(): Boolean = permissionGranted
            override suspend fun availableAudioInputs(): List<AudioInput> = inputs
            override suspend fun requestMicrophonePermission(): Boolean {
                requests += 1
                permissionGranted = true
                return true
            }
            override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession = error("Capture must not start")
        }
        val streamer = SequencedPcmAudioStreamer(recorder)

        assertTrue(!streamer.isMicrophonePermissionGranted())
        assertTrue(streamer.requestMicrophonePermission())
        assertTrue(streamer.isMicrophonePermissionGranted())
        assertEquals(inputs, streamer.availableAudioInputs())
        assertEquals(1, requests)
    }

    @Test
    fun `unsupported capture does not fall back to segmented recording`() = runTest {
        val recorder = object : ClientAudioRecorder {
            override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession = error("Segmented fallback must not run")
        }
        val streamer = SequencedPcmAudioStreamer(recorder)
        assertTrue(streamer.unavailableReason != null)
        assertFailsWith<LocalizedTextException> { streamer.start(backgroundScope) {} }
    }

    private class FakeCapture(
        val cancelGate: CompletableDeferred<Unit> = CompletableDeferred(Unit),
    ) : ClientAudioCaptureSession {
        val chunks = Channel<ByteArray>(32)
        override val audioChunks = chunks.receiveAsFlow()
        val cancelStarted = CompletableDeferred<Unit>()
        var stopped = false
        override suspend fun stop() { stopped = true; chunks.close() }
        override suspend fun cancel() {
            cancelStarted.complete(Unit)
            cancelGate.await()
            stopped = true
            chunks.cancel()
        }
    }
}
