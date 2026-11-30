package com.gromozeka.infrastructure.ai.speech

import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.shared.audio.AudioConfig
import com.gromozeka.shared.audio.AudioOutputFormat
import com.gromozeka.shared.audio.isAudioLongEnough

internal fun AiSpeechTranscriptionRequest.hasTranscribableAudio(): Boolean {
    when (format) {
        SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ -> {
            format.requireValid(audioData)
            val audioConfig = AudioConfig(
                sampleRate = format.sampleRate,
                channels = format.channels,
                bitDepth = format.bitDepth,
            )
            return audioData.isAudioLongEnough(
                AudioOutputFormat.WAV,
                audioConfig,
                minSeconds = 0.1,
            )
        }
    }
}
