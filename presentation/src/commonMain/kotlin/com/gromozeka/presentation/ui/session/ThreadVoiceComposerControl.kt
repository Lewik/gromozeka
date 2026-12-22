package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.Conversation
import com.gromozeka.presentation.services.ThreadVoiceControllerState
import com.gromozeka.presentation.services.ThreadVoiceTarget
import com.gromozeka.presentation.ui.AgentMentionCandidate
import com.gromozeka.presentation.ui.LocalTranslation

@Composable
internal fun ThreadVoiceComposerControl(
    conversation: Conversation?,
    conversationTitle: String,
    candidates: List<AgentMentionCandidate>,
    state: ThreadVoiceControllerState,
    selectedAudioInputId: AudioInput.Id,
    onSelectAudioInput: (AudioInput.Id) -> Unit,
    onStart: (ThreadVoiceTarget) -> Unit,
    onStop: () -> Unit,
) {
    val translation = LocalTranslation.current
    var selectedAgentId by remember(conversation?.id) { mutableStateOf(candidates.preferredVoiceAgent()?.agentDefinitionId) }
    var agentMenu by remember { mutableStateOf(false) }
    var inputMenu by remember { mutableStateOf(false) }
    LaunchedEffect(candidates) {
        if (candidates.none { it.connected && it.agentDefinitionId == selectedAgentId }) {
            selectedAgentId = candidates.preferredVoiceAgent()?.agentDefinitionId
        }
    }
    val selectedAgent = candidates.firstOrNull { it.agentDefinitionId == selectedAgentId }
    val selectedInput = state.audioInputs.firstOrNull { it.id == selectedAudioInputId }
        ?: state.audioInputs.firstOrNull { it.isDefault }
        ?: AudioInput.SystemDefault

    if (state.isActive) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                translation.text(
                    "threadVoice.recording",
                    "conversation" to (state.target?.conversationTitle ?: "—"),
                    "agent" to (state.target?.agentName ?: "—"),
                ),
                Modifier.weight(1f),
                maxLines = 1,
            )
            OutlinedButton(onClick = onStop) { Text(translation.text("threadVoice.stop")) }
        }
        return
    }
    if (conversation == null) return

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row {
                OutlinedButton(onClick = { agentMenu = true }, enabled = candidates.any { it.connected }) {
                    Text(selectedAgent?.name ?: translation.text("threadVoice.selectAgent"))
                }
                DropdownMenu(expanded = agentMenu, onDismissRequest = { agentMenu = false }) {
                    candidates.filter { it.connected }.forEach { candidate ->
                        DropdownMenuItem(
                            text = { Text(candidate.name) },
                            onClick = { selectedAgentId = candidate.agentDefinitionId; agentMenu = false },
                        )
                    }
                }
            }
            Row {
                OutlinedButton(onClick = { inputMenu = true }, enabled = state.audioInputs.isNotEmpty()) {
                    Text(selectedInput.displayName, maxLines = 1)
                }
                DropdownMenu(expanded = inputMenu, onDismissRequest = { inputMenu = false }) {
                    state.audioInputs.ifEmpty { listOf(AudioInput.SystemDefault) }.forEach { input ->
                        DropdownMenuItem(
                            text = { Text(input.displayName) },
                            onClick = { onSelectAudioInput(input.id); inputMenu = false },
                        )
                    }
                }
            }
            OutlinedButton(
                modifier = Modifier.testTag("thread-voice-start"),
                enabled = selectedAgent?.connected == true && state.unavailableReason == null,
                onClick = {
                    val agent = selectedAgent ?: return@OutlinedButton
                    onStart(ThreadVoiceTarget(
                        conversationId = conversation.id,
                        threadId = conversation.currentThread,
                        agentDefinitionId = agent.agentDefinitionId,
                        conversationTitle = conversationTitle,
                        agentName = agent.name,
                    ))
                },
            ) { Text(translation.text("threadVoice.start")) }
        }
        val diagnostic = state.error ?: state.unavailableReason
        if (diagnostic != null) {
            Text(
                text = diagnostic.resolve(translation),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("thread-voice-diagnostic"),
                color = if (state.error != null) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
internal fun ThreadVoiceGlobalIndicator(
    state: ThreadVoiceControllerState,
    onStop: () -> Unit,
) {
    if (!state.isActive) return
    val translation = LocalTranslation.current
    OutlinedButton(onClick = onStop) {
        Text(translation.text("threadVoice.globalIndicator", "agent" to (state.target?.agentName ?: "—")))
    }
}

private fun List<AgentMentionCandidate>.preferredVoiceAgent(): AgentMentionCandidate? =
    firstOrNull { it.connected && it.autoRespond }
        ?: firstOrNull { it.connected }
