package com.gromozeka.presentation.ui

import com.gromozeka.domain.model.Conversation
import com.gromozeka.presentation.services.translation.data.Translation
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

fun Conversation.displayPreview(translation: Translation): String {
    // Messages are loaded separately through bounded conversation-history pages.
    // so we can only show displayName here
    return effectiveDisplayName(translation)
}

fun Conversation.displayTime(translation: Translation): String {
    val duration = Clock.System.now() - updatedAt
    val exactTime = updatedAt.toString().substring(0, 16).replace('T', ' ')

    val relativeTime = if (duration.inWholeDays < 7) formatElapsedAge(duration, translation) else null

    return if (relativeTime != null) {
        "$exactTime ($relativeTime)"
    } else {
        exactTime
    }
}

fun Conversation.effectiveDisplayName(translation: Translation): String {
    return displayName.takeIf { it.isNotBlank() } ?: translation.text("common.newConversation")
}

fun formatRelativeTime(timestamp: Instant, translation: Translation): String {
    val elapsed = Clock.System.now() - timestamp
    return if (elapsed.inWholeDays < 7) formatElapsedAge(elapsed, translation)
    else timestamp.toString().substring(0, 16).replace('T', ' ')
}

internal fun formatElapsedAge(elapsed: Duration, translation: Translation): String = when {
    elapsed.inWholeMinutes < 1 -> translation.text("common.now")
    elapsed.inWholeMinutes < 60 -> translation.plural("common.minutesAgo", elapsed.inWholeMinutes)
    elapsed.inWholeHours < 24 -> translation.plural("common.hoursAgo", elapsed.inWholeHours)
    else -> translation.plural("common.daysAgo", elapsed.inWholeDays)
}
