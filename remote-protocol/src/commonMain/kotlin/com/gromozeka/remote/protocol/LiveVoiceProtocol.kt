package com.gromozeka.remote.protocol

import com.gromozeka.domain.model.Artifact
import com.gromozeka.domain.model.Conversation
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("start_live_voice")
data class StartLiveVoiceRequest(
    val conversationId: Conversation.Id,
    val threadId: Conversation.Thread.Id,
    val voice: String,
    val offerSdp: String,
) : ClientRequest

@Serializable
@SerialName("live_voice_started")
data class LiveVoiceStartedResponse(val sessionId: String, val answerSdp: String) : ServerResponse

@Serializable
enum class LiveVoiceTextKind {
    CALLER_TRANSCRIPT,
    LIVE_TRANSCRIPT,
    DELEGATION,
}

@Serializable
@SerialName("submit_live_voice_text")
data class SubmitLiveVoiceTextRequest(
    val sessionId: String,
    val eventId: String,
    val kind: LiveVoiceTextKind,
    val text: String,
    val screen: Artifact.Reference? = null,
) : ClientRequest {
    val messageId: Conversation.Message.Id
        get() = Conversation.Message.Id("live:$sessionId:${kind.name}:$eventId")
}

@Serializable
@SerialName("capture_live_screen")
data class CaptureLiveScreenDirective(val sessionId: String, val captureId: String) : ClientPresentationDirective

@Serializable
@SerialName("submit_live_screen")
data class SubmitLiveScreenRequest(val sessionId: String, val captureId: String, val jpegBase64: String?) : ClientRequest

const val MAX_LIVE_SCREEN_BASE64_CHARS = 1_200_000

@Serializable
@SerialName("close_live_voice")
data class CloseLiveVoiceRequest(val sessionId: String) : ClientRequest
