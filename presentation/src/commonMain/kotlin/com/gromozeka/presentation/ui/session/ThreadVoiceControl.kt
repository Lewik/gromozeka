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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.Conversation
import com.gromozeka.presentation.services.ThreadVoiceControllerState
import com.gromozeka.presentation.services.ThreadVoicePhase
import com.gromozeka.presentation.services.ThreadVoiceTarget
import com.gromozeka.presentation.services.translation.data.Translation
import com.gromozeka.presentation.ui.AgentMentionCandidate
import com.gromozeka.presentation.ui.LocalTranslation
import com.gromozeka.presentation.ui.OptionalTooltip

@Composable
internal fun rememberThreadVoiceAgentSelection(
    conversationId: Conversation.Id?,
    candidates: List<AgentMentionCandidate>,
): MutableState<AgentDefinition.Id?> {
    val selection = remember(conversationId) { mutableStateOf(candidates.preferredVoiceAgent()?.agentDefinitionId) }
    LaunchedEffect(conversationId, candidates) {
        if (candidates.none { it.connected && it.agentDefinitionId == selection.value }) {
            selection.value = candidates.preferredVoiceAgent()?.agentDefinitionId
        }
    }
    return selection
}

@Composable
internal fun ThreadVoiceControl(
    conversation: Conversation,
    conversationTitle: String,
    candidates: List<AgentMentionCandidate>,
    selectedAgentId: AgentDefinition.Id?,
    onSelectAgent: (AgentDefinition.Id) -> Unit,
    state: ThreadVoiceControllerState,
    selectedAudioInputId: AudioInput.Id,
    onSelectAudioInput: (AudioInput.Id) -> Unit,
    onStart: (ThreadVoiceTarget) -> Unit,
    actionError: String? = null,
) {
    val translation = LocalTranslation.current
    var agentMenu by remember { mutableStateOf(false) }
    var inputMenu by remember { mutableStateOf(false) }
    val selectedAgent = candidates.firstOrNull { it.agentDefinitionId == selectedAgentId }
    val selectedInput = state.audioInputs.firstOrNull { it.id == selectedAudioInputId }
        ?: state.audioInputs.firstOrNull { it.isDefault }
        ?: AudioInput.SystemDefault

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row {
                OutlinedButton(onClick = { agentMenu = true }, enabled = !state.isActive && candidates.any { it.connected }) {
                    Text(selectedAgent?.name ?: translation.text("threadVoice.selectAgent"))
                }
                DropdownMenu(expanded = agentMenu && !state.isActive, onDismissRequest = { agentMenu = false }) {
                    candidates.filter { it.connected }.forEach { candidate ->
                        DropdownMenuItem(
                            text = { Text(candidate.name) },
                            onClick = { onSelectAgent(candidate.agentDefinitionId); agentMenu = false },
                        )
                    }
                }
            }
            Row {
                OutlinedButton(onClick = { inputMenu = true }, enabled = !state.isActive && state.audioInputs.isNotEmpty()) {
                    Text(selectedInput.displayName, maxLines = 1)
                }
                DropdownMenu(expanded = inputMenu && !state.isActive, onDismissRequest = { inputMenu = false }) {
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
                enabled = !state.isActive && selectedAgent?.connected == true && state.unavailableReason == null,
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
        val diagnostic = actionError ?: state.unavailableReason?.resolve(translation)
        if (!state.isActive && diagnostic != null) {
            Text(
                text = diagnostic,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("thread-voice-diagnostic"),
                color = if (actionError != null) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

internal data class ThreadVoiceRecordingControl(
    val target: ThreadVoiceTarget,
    val phase: ThreadVoicePhase,
    val onStop: () -> Unit,
) {
    val stopping: Boolean get() = phase == ThreadVoicePhase.STOPPING

    fun tooltip(translation: Translation): String {
        val recording = translation.text(
            "threadVoice.recording", "conversation" to target.conversationTitle, "agent" to target.agentName,
        )
        return "$recording\n${translation.text("threadVoice.stop")}"
    }
}

internal fun ThreadVoiceControllerState.recordingControl(onStop: () -> Unit): ThreadVoiceRecordingControl? =
    if (isActive) ThreadVoiceRecordingControl(checkNotNull(target), phase, onStop) else null

@Composable
internal fun ThreadVoiceGlobalIndicator(recording: ThreadVoiceRecordingControl) {
    val translation = LocalTranslation.current
    OptionalTooltip(recording.tooltip(translation)) {
        OutlinedButton(
            onClick = recording.onStop, enabled = !recording.stopping,
            modifier = Modifier.testTag("thread-voice-global-stop"),
        ) {
            Text(
                translation.text("threadVoice.globalIndicator", "agent" to recording.target.agentName),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun List<AgentMentionCandidate>.preferredVoiceAgent(): AgentMentionCandidate? =
    firstOrNull { it.connected && it.autoRespond }
        ?: firstOrNull { it.connected }
