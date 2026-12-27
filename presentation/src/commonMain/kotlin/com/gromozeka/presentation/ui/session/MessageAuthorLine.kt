package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gromozeka.presentation.services.translation.data.Translation
import com.gromozeka.presentation.ui.LocalTranslation
import com.gromozeka.presentation.ui.OptionalTooltip
import com.gromozeka.presentation.ui.formatElapsedAge
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.format.char
import kotlinx.datetime.offsetAt
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

private val messageMinuteFormat = LocalTime.Format { hour(); char(':'); minute() }
private val messageSecondFormat = LocalTime.Format { hour(); char(':'); minute(); char(':'); second() }

internal data class MessageTimestamp(val localTime: String, val age: String, val exactTime: String)

internal fun formatMessageTimestamp(
    createdAt: Instant,
    now: Instant,
    timeZone: TimeZone,
    translation: Translation,
): MessageTimestamp {
    val local = createdAt.toLocalDateTime(timeZone)
    val clock = messageMinuteFormat.format(local.time)
    val localTime = if (local.date == now.toLocalDateTime(timeZone).date) clock else "${local.date} $clock"
    val offset = timeZone.offsetAt(createdAt)
    val zoneLabel = if (offset == UtcOffset.ZERO) "UTC" else "UTC$offset"
    return MessageTimestamp(
        localTime = localTime,
        age = formatElapsedAge(now - createdAt, translation),
        exactTime = "${local.date} ${messageSecondFormat.format(local.time)} ($zoneLabel)",
    )
}

@Composable
internal fun MessageAuthorLine(author: String, createdAt: Instant, now: () -> Instant, detailsEnabled: Boolean) {
    val timestamp = formatMessageTimestamp(createdAt, now(), TimeZone.currentSystemDefault(), LocalTranslation.current)
    val style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.padding(top = 4.dp, bottom = 2.dp)) {
        val fullLine = "$author · ${timestamp.localTime} · ${timestamp.age}"
        val showAge = measurer.measure(fullLine, style, softWrap = false, maxLines = 1).size.width <= constraints.maxWidth
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Reserve room for the timestamp before shortening a long author or voice label.
            Text(author, Modifier.weight(1f, fill = false), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TimestampLabel(timestamp, showAge, style, detailsEnabled)
        }
    }
}

@Composable
private fun TimestampLabel(timestamp: MessageTimestamp, showAge: Boolean, style: TextStyle, detailsEnabled: Boolean) {
    val timeStyle = style.copy(textDirection = TextDirection.Ltr)
    var detailsVisible by remember(detailsEnabled) { mutableStateOf(false) }
    val tooltip = "${timestamp.exactTime}\n${timestamp.age}".takeIf { detailsEnabled && !detailsVisible }
    Box {
        OptionalTooltip(tooltip) {
            val modifier = if (detailsEnabled) Modifier.clickable(role = Role.Button) { detailsVisible = true } else Modifier
            Row(modifier, verticalAlignment = Alignment.CenterVertically) {
                Text(" · ", style = style, maxLines = 1)
                Text(timestamp.localTime, style = timeStyle, maxLines = 1)
                if (showAge) Text(" · ${timestamp.age}", style = style, maxLines = 1)
            }
        }
        DropdownMenu(expanded = detailsVisible, onDismissRequest = { detailsVisible = false }) {
            val detailStyle = MaterialTheme.typography.bodySmall
            Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(timestamp.exactTime, style = detailStyle.copy(textDirection = TextDirection.Ltr))
                Text(timestamp.age, style = detailStyle)
            }
        }
    }
}
