package com.gromozeka.domain.service

import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import kotlinx.coroutines.flow.Flow

interface RealtimeTranscriptionProvider {
    fun availabilityFailure(selection: AiRuntimeSelection): SpeechAvailabilityFailure?

    suspend fun open(
        userStableId: String,
        selection: AiRuntimeSelection,
        languages: List<String>,
        nativeTranslationLanguage: String? = null,
        sonioxEndpointDetectionEnabled: Boolean = false,
    ): RealtimeTranscriptionSession
}

enum class RealtimeTranscriptionTurnDetection { CLIENT, PROVIDER }

interface RealtimeTranscriptionSession {
    val events: Flow<RealtimeTranscriptionEvent>
    val turnDetection: RealtimeTranscriptionTurnDetection
    val speakerDiarizationEnabled: Boolean get() = false

    /** The client microphone supplies mono PCM16, 16 kHz, big endian. */
    suspend fun appendAudio(pcm: ByteArray)
    suspend fun commit()
    /** Flushes pending audio and completes events after all final transcripts. */
    suspend fun finishInput()
    suspend fun close(outcome: AiAdmissionOutcome = AiAdmissionOutcome.CANCELLED)
}

sealed interface RealtimeTranscriptionEvent {
    data class Committed(val itemId: String, val previousItemId: String?) : RealtimeTranscriptionEvent
    data class Transcript(
        val itemId: String,
        val text: String,
        val isFinal: Boolean,
        val speakerId: String? = null,
        val language: String? = null,
        val startMillis: Long? = null,
        val endMillis: Long? = null,
    ) : RealtimeTranscriptionEvent {
        init {
            require(speakerId == null || speakerId.isNotBlank() && speakerId.length <= 64) {
                "Live transcript speaker id is invalid"
            }
            require(language == null || language.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*"))) {
                "Live transcript language is invalid"
            }
            require((startMillis == null) == (endMillis == null) &&
                (startMillis == null || startMillis >= 0 && endMillis!! >= startMillis)) {
                "Live transcript audio range is invalid"
            }
        }
    }

    data class Translation(
        val itemId: String,
        val text: String,
        val isFinal: Boolean,
        val targetLanguage: String,
        val sourceLanguage: String? = null,
        val speakerId: String? = null,
    ) : RealtimeTranscriptionEvent {
        init {
            require(itemId.isNotBlank()) { "Live native translation item id is invalid" }
            require(targetLanguage.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*"))) {
                "Live native translation target language is invalid"
            }
            require(sourceLanguage == null || sourceLanguage.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*"))) {
                "Live native translation source language is invalid"
            }
            require(speakerId == null || speakerId.isNotBlank() && speakerId.length <= 64) {
                "Live native translation speaker id is invalid"
            }
        }
    }
}

class RealtimeTranscriptionException(
    message: String,
    val retryable: Boolean,
    cause: Throwable? = null,
) : Exception(message, cause)
