package com.gromozeka.presentation.services

import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.LocalizedTextException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

interface ClientPcmAudioStreamer {
    val unavailableReason: LocalizedText?
    suspend fun isMicrophonePermissionGranted(): Boolean = true
    suspend fun requestMicrophonePermission(): Boolean = true
    suspend fun availableAudioInputs(): List<AudioInput> = listOf(AudioInput.SystemDefault)
    suspend fun start(scope: CoroutineScope, onChunk: suspend (PcmAudioChunk) -> Unit): ClientPcmAudioStreamingSession
}

interface ClientPcmAudioStreamingSession {
    val failure: Deferred<Throwable>
    suspend fun stop()

    /** Returns only after the platform microphone is released. */
    suspend fun cancel()
}

class SequencedPcmAudioStreamer(
    private val recorder: ClientAudioRecorder,
    private val selectedInputId: () -> AudioInput.Id = { AudioInput.SystemDefault.id },
) : ClientPcmAudioStreamer {
    override val unavailableReason: LocalizedText? get() = recorder.streamingUnavailableReason

    override suspend fun isMicrophonePermissionGranted(): Boolean = recorder.isMicrophonePermissionGranted()

    override suspend fun requestMicrophonePermission(): Boolean = recorder.requestMicrophonePermission()

    override suspend fun availableAudioInputs(): List<AudioInput> = recorder.availableAudioInputs()

    override suspend fun start(
        scope: CoroutineScope,
        onChunk: suspend (PcmAudioChunk) -> Unit,
    ): ClientPcmAudioStreamingSession {
        unavailableReason?.let { throw LocalizedTextException(it) }
        val capture = recorder.startStreaming(scope, selectedInputId())
        val stopping = CompletableDeferred<Unit>()
        val streamFailure = CompletableDeferred<Throwable>()
        val sender = scope.launch {
            try {
                var sequence = 0
                capture.audioChunks.collect { pcm ->
                    if (pcm.isNotEmpty()) onChunk(PcmAudioChunk(sequenceNumber = sequence++, data = pcm))
                }
                check(stopping.isCompleted) { "Microphone PCM stream ended unexpectedly" }
            } catch (error: Throwable) {
                if (error !is CancellationException || !stopping.isCompleted) {
                    streamFailure.complete(error)
                }
            }
        }
        return object : ClientPcmAudioStreamingSession {
            override val failure: Deferred<Throwable> = streamFailure

            override suspend fun stop() {
                stopping.complete(Unit)
                capture.stop()
                sender.join()
                if (streamFailure.isCompleted) throw streamFailure.await()
            }

            override suspend fun cancel() = withContext(NonCancellable) {
                stopping.complete(Unit)
                sender.cancel()
                try {
                    capture.cancel()
                } finally {
                    sender.join()
                }
            }
        }
    }
}
