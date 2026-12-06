package com.gromozeka.presentation.services

import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.shared.audio.AudioConfig
import com.gromozeka.shared.audio.AudioOutputFormat
import com.gromozeka.shared.audio.AudioRecorder
import com.gromozeka.shared.audio.JvmAudioInputHardware
import com.gromozeka.shared.audio.RecordingSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import javax.sound.sampled.AudioFormat

class DesktopClientAudioRecorder : ClientAudioRecorder {
    private val audioConfig = AudioConfig(
        sampleRate = 16000,
        channels = 1,
        bitDepth = 16,
        outputFormat = AudioOutputFormat.WAV
    )
    private val audioFormat = AudioFormat(
        audioConfig.sampleRate.toFloat(),
        audioConfig.bitDepth,
        audioConfig.channels,
        true,
        true,
    )

    override val supportsStreamingAudioChunks: Boolean = true

    override suspend fun availableAudioInputs(): List<AudioInput> = buildList {
        if (JvmAudioInputHardware.supportsDefault(audioFormat)) add(AudioInput.SystemDefault)
        JvmAudioInputHardware.inputs(audioFormat).forEach { input ->
            add(AudioInput(AudioInput.Id(input.id), input.displayName))
        }
    }

    override suspend fun startStreaming(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioCaptureSession {
        val session = AudioRecorder().launchRecording(
            scope,
            audioConfig.copy(retainRecording = false),
            if (inputId == AudioInput.SystemDefault.id) null else inputId.value,
        )
        return object : ClientAudioCaptureSession {
            override val audioChunks: Flow<ByteArray> = session.audioChunks
            override suspend fun stop() = session.stopCapture()
            override suspend fun cancel() = withContext(NonCancellable) { session.stopCapture() }
        }
    }

    override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession =
        DesktopClientAudioRecordingSession(
            session = AudioRecorder().launchRecording(
                scope,
                audioConfig,
                if (inputId == AudioInput.SystemDefault.id) null else inputId.value,
            ),
            audioConfig = audioConfig
        )
}

private class DesktopClientAudioRecordingSession(
    private val session: RecordingSession,
    private val audioConfig: AudioConfig,
) : ClientAudioRecordingSession {
    override val audioChunks: Flow<ByteArray> = session.audioChunks

    override suspend fun stop(): ClientRecordedAudio {
        val bytes = session.stop()
        return ClientRecordedAudio(
            data = bytes,
            format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
        )
    }

    override fun cancel() {
        session.cancel()
    }
}
