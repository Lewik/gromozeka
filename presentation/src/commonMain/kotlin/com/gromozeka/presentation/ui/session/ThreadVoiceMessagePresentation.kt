package com.gromozeka.presentation.ui.session

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ThreadVoiceSession
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

internal data class ThreadVoiceMessageDetails(
    val speakerId: String,
    val language: String?,
    val startMillis: Long?,
    val endMillis: Long?,
)

internal fun Conversation.Message.threadVoiceDetailsOrNull(): ThreadVoiceMessageDetails? {
    if ((providerMetadata[ThreadVoiceSession.METADATA_SESSION_ID] as? JsonPrimitive)
            ?.takeIf { it.isString }?.contentOrNull.isNullOrBlank()
    ) return null
    val speakerId = (providerMetadata[ThreadVoiceSession.METADATA_SPEAKER_ID] as? JsonPrimitive)
        ?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank)
        ?: return null
    return ThreadVoiceMessageDetails(
        speakerId = speakerId,
        language = (providerMetadata[ThreadVoiceSession.METADATA_LANGUAGE] as? JsonPrimitive)
            ?.takeIf { it.isString }?.contentOrNull,
        startMillis = (providerMetadata[ThreadVoiceSession.METADATA_START_MILLIS] as? JsonPrimitive)
            ?.takeUnless { it.isString }?.longOrNull,
        endMillis = (providerMetadata[ThreadVoiceSession.METADATA_END_MILLIS] as? JsonPrimitive)
            ?.takeUnless { it.isString }?.longOrNull,
    )
}

internal fun ThreadVoiceMessageDetails.timelineLabel(): String? {
    val start = startMillis ?: return null
    val end = endMillis ?: return null
    return "${start.asVoiceOffset()}–${end.asVoiceOffset()}"
}

private fun Long.asVoiceOffset(): String {
    val totalSeconds = this / 1_000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    val tenths = this % 1_000 / 100
    return if (tenths == 0L) "$minutes:${seconds.toString().padStart(2, '0')}"
    else "$minutes:${seconds.toString().padStart(2, '0')}.$tenths"
}
