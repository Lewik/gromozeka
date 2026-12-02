package com.gromozeka.presentation.services

import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.LocalizedTextException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

interface ClientPcmAudioStreamer {
    val unavailableReason: LocalizedText?
    suspend fun start(scope: CoroutineScope, onChunk: suspend (PcmAudioChunk) -> Unit): ClientPcmAudioStreamingSession
}

interface ClientPcmAudioStreamingSession {
    suspend fun stop()
    fun cancel()
}

class SequencedPcmAudioStreamer(private val recorder: ClientAudioRecorder) : ClientPcmAudioStreamer {
    override val unavailableReason: LocalizedText? get() = recorder.streamingUnavailableReason

    override suspend fun start(
        scope: CoroutineScope,
        onChunk: suspend (PcmAudioChunk) -> Unit,
    ): ClientPcmAudioStreamingSession {
        unavailableReason?.let { throw LocalizedTextException(it) }
        val capture = recorder.startStreaming(scope)
        val stopping = CompletableDeferred<Unit>()
        val sender = scope.launch {
            var sequence = 0
            capture.audioChunks.collect { pcm ->
                if (pcm.isNotEmpty()) onChunk(PcmAudioChunk(sequenceNumber = sequence++, data = pcm))
            }
            check(stopping.isCompleted) { "Microphone PCM stream ended unexpectedly" }
        }
        return object : ClientPcmAudioStreamingSession {
            override suspend fun stop() {
                stopping.complete(Unit)
                capture.stop()
                sender.join()
            }

            override fun cancel() {
                stopping.complete(Unit)
                try {
                    capture.cancel()
                } finally {
                    sender.cancel()
                }
            }
        }
    }
}
