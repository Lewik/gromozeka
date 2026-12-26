package com.gromozeka.presentation.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.gromozeka.presentation.services.LiveVoiceController

@Composable
internal fun LiveVoiceBar(
    state: LiveVoiceController.State,
    voice: String,
    onVoiceChange: (String) -> Unit,
    onStart: (() -> Unit)?,
    onOpenOperator: (() -> Unit)?,
    openingOperator: Boolean,
    operatorOpenError: String?,
    onStop: () -> Unit,
    onToggleScreen: () -> Unit,
) {
    val translation = LocalTranslation.current
    var showVoices by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onOpenOperator != null) {
                TextButton(onClick = onOpenOperator, enabled = !openingOperator, modifier = Modifier.testTag("live-open-operator")) {
                    Text(translation.text("live_voice.open_operator"))
                }
            }
            val phase = state.phase
            if (phase == null && onStart != null) {
                Button(onClick = onStart, modifier = Modifier.testTag("live-voice-start")) { Text(translation.text("live_voice.start")) }
                Box {
                    TextButton(onClick = { showVoices = true }) {
                        Text(translation.text("live_voice.voice", "voice" to voice.replaceFirstChar { it.uppercase() }))
                    }
                    DropdownMenu(expanded = showVoices, onDismissRequest = { showVoices = false }) {
                        liveVoiceNames.forEach { name ->
                            DropdownMenuItem(text = { Text(name.replaceFirstChar { it.uppercase() }) }, onClick = {
                                showVoices = false
                                onVoiceChange(name)
                            })
                        }
                    }
                }
            } else if (phase != null) {
                Text(translation.text(when (phase) {
                    LiveVoiceController.Phase.STARTING -> "live_voice.starting"
                    LiveVoiceController.Phase.CONNECTED -> "live_voice.connected"
                    LiveVoiceController.Phase.STOPPING -> "live_voice.stopping"
                }))
                if (phase == LiveVoiceController.Phase.CONNECTED) {
                    TextButton(onClick = onToggleScreen, enabled = !state.screenChanging,
                        modifier = Modifier.testTag("live-share-screen")) {
                        Text(translation.text(if (state.screenShared) "live_voice.stop_screen" else "live_voice.share_screen"))
                    }
                }
                TextButton(onClick = onStop, enabled = phase != LiveVoiceController.Phase.STOPPING,
                    modifier = Modifier.testTag("live-voice-stop")) { Text(translation.text("live_voice.stop")) }
            }
        }
        (operatorOpenError ?: state.error)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

private val liveVoiceNames = """
    marin cedar aabha alloy ash bailin ballad beacon bossa brise calandria cinder compas coral delta destello echo
    flitz gleam halo harema hornero juni lino luciernaga meridian nader nira noeul nuri orkun pearl quartz ripple
    sage sandeul senda shida shimmer sillage stone tanyang tempo verse vesper willow yaz yomna
""".trim().split(Regex("\\s+"))
