package com.gromozeka.domain.model

import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

@Serializable
sealed interface SpeechAudioSource {
    @Serializable
    @SerialName("current_client")
    data object CurrentClient : SpeechAudioSource

    @Serializable
    @SerialName("worker_input")
    data class WorkerInput(
        val workerId: ConversationRuntimeWorkerId,
        val inputId: AudioInput.Id,
    ) : SpeechAudioSource
}

@Serializable
data class AudioInput(
    val id: Id,
    val displayName: String,
    val isDefault: Boolean = false,
) {
    init {
        require(displayName.isNotBlank()) { "Audio input display name must not be blank" }
    }

    @Serializable
    @JvmInline
    value class Id(val value: String) {
        init {
            require(value.isNotBlank()) { "Audio input id must not be blank" }
        }
    }

    companion object {
        val SystemDefault = AudioInput(
            id = Id("system-default"),
            displayName = "System default microphone",
            isDefault = true,
        )
    }
}
