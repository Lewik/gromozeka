package com.gromozeka.presentation.services

import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.LocalizedTextException
import com.gromozeka.presentation.services.translation.localizedText

import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.remote.protocol.RemoteAudioChunk
import com.gromozeka.remote.protocol.RemoteAudioRecording
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

interface ClientAudioRecorder {
    suspend fun isMicrophonePermissionGranted(): Boolean = true

    suspend fun requestMicrophonePermission(): Boolean = true

    suspend fun availableAudioInputs(): List<AudioInput> = listOf(AudioInput.SystemDefault)

    val unavailableReason: LocalizedText?
        get() = null

    val supportsStreamingAudioChunks: Boolean
        get() = false

    val streamingUnavailableReason: LocalizedText?
        get() = unavailableReason ?: if (!supportsStreamingAudioChunks) localizedText("interpreter.streamingUnavailable") else null

    suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession

    suspend fun startStreaming(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioCaptureSession =
        throw LocalizedTextException(localizedText("interpreter.streamingUnavailable"))
}

interface ClientAudioCaptureSession {
    val audioChunks: Flow<ByteArray>
    suspend fun stop()

    /** Returns only after the platform microphone is released. */
    suspend fun cancel()
}

interface ClientAudioRecordingSession {
    val audioChunks: Flow<ByteArray>
        get() = emptyFlow()

    suspend fun stop(): ClientRecordedAudio
    fun cancel()
}

data class ClientRecordedAudio(
    val data: ByteArray,
    val format: SpeechAudioFormat,
) {
    val byteSize: Int
        get() = data.size

    init {
        format.requireValid(data)
    }

    fun toRemoteRecording(sessionId: String): RemoteAudioRecording =
        RemoteAudioRecording(
            sessionId = sessionId,
            format = format,
            chunks = listOf(
                RemoteAudioChunk(
                    sequenceNumber = 0,
                    data = data
                )
            )
        )
}

object NoOpClientAudioRecorder : ClientAudioRecorder {
    override val unavailableReason: LocalizedText = localizedText("voice.unavailable")

    override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession =
        throw LocalizedTextException(localizedText("voice.unavailable"))
}
