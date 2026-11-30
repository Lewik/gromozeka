package com.gromozeka.infrastructure.ai.speech

import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.AiAdmissionTarget
import com.gromozeka.domain.service.AiCallAdmission
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.DirectLocalSpeechToTextProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Service

@Service
class LocalWhisperSpeechTranscriptionProvider(
    private val localWhisper: LocalWhisperTranscriptionService,
    private val admission: AiCallAdmission,
) : DirectLocalSpeechToTextProvider {
    override suspend fun transcribe(
        settings: UserProfile.SpeechSettings.SpeechToText.LocalWhisper,
        request: AiSpeechTranscriptionRequest,
    ): String = withContext(Dispatchers.IO) {
        if (!request.hasTranscribableAudio()) return@withContext ""
        admission.execute(AiAdmissionTarget.LocalInference, "SPEECH_TO_TEXT") {
            localWhisper.transcribe(
                audioData = request.audioData,
                language = requireNotNull(request.language) { "Local Whisper language is missing" },
                prompt = request.prompt,
                settings = settings,
            )
        }
    }
}
