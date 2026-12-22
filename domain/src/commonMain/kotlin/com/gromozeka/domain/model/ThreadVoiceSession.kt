package com.gromozeka.domain.model

import com.gromozeka.shared.utils.sha256
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline
import kotlin.time.Instant

@Serializable
data class ThreadVoiceSession(
    val id: Id,
    val conversationId: Conversation.Id,
    val threadId: Conversation.Thread.Id,
    val agentDefinitionId: AgentDefinition.Id,
    val ownerUserId: User.Id,
    val status: Status,
    val revision: Long,
    val createdAt: Instant,
    val updatedAt: Instant,
    val failure: Failure? = null,
) {
    init {
        require(revision >= 0) { "Thread voice session revision must not be negative" }
        require(updatedAt >= createdAt) { "Thread voice session update cannot precede creation" }
        require((status == Status.FAILED) == (failure != null)) {
            "Only a failed thread voice session may contain a failure"
        }
    }

    val isTerminal: Boolean
        get() = status == Status.STOPPED || status == Status.CANCELED || status == Status.FAILED

    fun messageIdFor(segment: Segment): Conversation.Message.Id {
        require(segment.sessionId == id) { "Thread voice segment belongs to another session" }
        val source = buildString {
            append("thread-voice-message:v1|")
            append(conversationId.value.length).append(':').append(conversationId.value).append('|')
            append(id.value.length).append(':').append(id.value).append('|')
            append(segment.segmentId.length).append(':').append(segment.segmentId)
        }
        return Conversation.Message.Id("voice-v1:${source.sha256()}")
    }

    @Serializable
    @JvmInline
    value class Id(val value: String) {
        init {
            require(value.matches(ID_PATTERN)) { "Invalid thread voice session id" }
        }

        override fun toString(): String = value

        companion object {
            private val ID_PATTERN = Regex("[A-Za-z0-9._:-]{1,128}")
        }
    }

    @Serializable
    enum class Status {
        PREPARING,
        ACTIVE,
        STOPPING,
        STOPPED,
        CANCELED,
        FAILED,
    }

    @Serializable
    data class Segment(
        val sessionId: Id,
        val segmentId: String,
        val sequenceNumber: Int,
        val speakerId: String,
        val text: String,
        val language: String? = null,
        val startMillis: Long? = null,
        val endMillis: Long? = null,
    ) {
        init {
            require(segmentId.isNotBlank() && segmentId.length <= MAX_SEGMENT_ID_LENGTH) {
                "Thread voice segment id is invalid"
            }
            require(sequenceNumber >= 0) { "Thread voice segment sequence must not be negative" }
            require(speakerId.isNotBlank() && speakerId.length <= MAX_SPEAKER_ID_LENGTH) {
                "Thread voice speaker id is invalid"
            }
            require(text.isNotBlank() && text.length <= MAX_TEXT_LENGTH) { "Thread voice segment text is invalid" }
            require(language == null || language.matches(LANGUAGE_TAG_PATTERN)) {
                "Thread voice segment language is invalid"
            }
            require((startMillis == null) == (endMillis == null) &&
                (startMillis == null || startMillis >= 0 && endMillis!! >= startMillis)) {
                "Thread voice segment audio range is invalid"
            }
        }

        companion object {
            const val UNKNOWN_SPEAKER_ID: String = "unknown"
            const val MAX_SEGMENT_ID_LENGTH: Int = 512
            const val MAX_SPEAKER_ID_LENGTH: Int = 64
            const val MAX_TEXT_LENGTH: Int = 65_536
            private val LANGUAGE_TAG_PATTERN = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*")
        }
    }

    @Serializable
    data class Failure(
        val message: String,
        val retryable: Boolean,
    ) {
        init {
            require(message.isNotBlank()) { "Thread voice session failure must not be blank" }
            require(message.length <= MAX_FAILURE_LENGTH) { "Thread voice session failure is too long" }
        }

        companion object {
            const val MAX_FAILURE_LENGTH: Int = 1_024
        }
    }

    companion object {
        const val METADATA_SESSION_ID: String = "voiceSessionId"
        const val METADATA_SEGMENT_ID: String = "voiceSegmentId"
        const val METADATA_SPEAKER_ID: String = "voiceSpeakerId"
        const val METADATA_SEQUENCE_NUMBER: String = "voiceSequenceNumber"
        const val METADATA_LANGUAGE: String = "voiceLanguage"
        const val METADATA_START_MILLIS: String = "voiceStartMillis"
        const val METADATA_END_MILLIS: String = "voiceEndMillis"
    }
}
