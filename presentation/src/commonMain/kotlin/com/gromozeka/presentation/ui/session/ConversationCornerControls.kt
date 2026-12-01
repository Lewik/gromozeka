package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.MessageInstructionGroup
import com.gromozeka.presentation.services.LiveVoiceInputService
import com.gromozeka.presentation.services.LiveVoiceInputState
import com.gromozeka.presentation.services.PTTEvent
import com.gromozeka.presentation.services.PttEventHandler
import com.gromozeka.presentation.services.PttState
import com.gromozeka.presentation.ui.GromozekaLoadingIndicator
import com.gromozeka.presentation.ui.LocalTranslation
import com.gromozeka.presentation.ui.NavigationAction
import com.gromozeka.presentation.ui.NavigationActionDefaults
import com.gromozeka.presentation.ui.NavigationActionLabel
import com.gromozeka.presentation.ui.NavigationControlDefaults
import com.gromozeka.presentation.ui.OptionalTooltip
import com.gromozeka.presentation.ui.advancedPttGestures
import com.gromozeka.presentation.ui.displayDescription
import com.gromozeka.presentation.ui.displayLabel
import com.gromozeka.presentation.ui.displayShortLabel
import com.gromozeka.presentation.ui.displayTitle
import com.gromozeka.presentation.ui.icons.Icon
import com.gromozeka.presentation.ui.icons.Icons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

enum class ConversationCornerControlSide(val tag: String) {
    LEFT("left"),
    RIGHT("right"),
}

@Composable
internal fun ConversationCornerTabArm(
    side: ConversationCornerControlSide,
    canNavigateTabs: Boolean,
    onPreviousTab: () -> Unit,
    onNextTab: () -> Unit,
) {
    val translation = LocalTranslation.current
    Row(
        Modifier.width(NavigationControlDefaults.size * 2).background(MaterialTheme.colorScheme.surface)
            .testTag("corner-controls-${side.tag}-arm"),
    ) {
        OptionalTooltip(translation.text("chat.navigation.previousConversation")) {
            NavigationAction(
                selected = false,
                onClick = onPreviousTab,
                enabled = canNavigateTabs,
                modifier = Modifier.size(NavigationControlDefaults.size).testTag("corner-controls-${side.tag}-previous-tab"),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    translation.text("chat.navigation.previousConversation"),
                    Modifier.size(NavigationControlDefaults.iconSize).graphicsLayer { rotationZ = 180f },
                )
            }
        }
        OptionalTooltip(translation.text("chat.navigation.nextConversation")) {
            NavigationAction(
                selected = false,
                onClick = onNextTab,
                enabled = canNavigateTabs,
                modifier = Modifier.size(NavigationControlDefaults.size).testTag("corner-controls-${side.tag}-next-tab"),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    translation.text("chat.navigation.nextConversation"),
                    Modifier.size(NavigationControlDefaults.iconSize),
                )
            }
        }
    }
}

@Composable
internal fun ConversationCornerControlRail(
    side: ConversationCornerControlSide,
    pttEventHandler: PttEventHandler,
    coroutineScope: CoroutineScope,
    pttState: PttState,
    pttAvailable: Boolean,
    pttUnavailableReason: String?,
    voiceAutoSend: Boolean,
    onVoiceAutoSendChange: (Boolean) -> Unit,
    permissionGroup: MessageInstructionGroup?,
    activeInstructionIds: Set<String>,
    onSelectInstruction: (MessageInstructionGroup, Int) -> Unit,
    canSubmit: Boolean,
    isSubmittingMessage: Boolean,
    pendingMessagesCount: Int,
    messageDeliveryMode: MessageDelivery,
    onSendMessage: () -> Unit,
    showLiveControl: Boolean,
    liveVoiceInputService: LiveVoiceInputService,
    liveVoiceInputState: LiveVoiceInputState,
    liveVoiceInputUnavailableReason: String?,
) {
    val translation = LocalTranslation.current
    Column(
        Modifier.width(NavigationControlDefaults.size).background(MaterialTheme.colorScheme.surface)
            .testTag("corner-controls-${side.tag}-rail"),
    ) {
        val pttTooltip = listOfNotNull(
            translation.text(if (pttAvailable) "chat.voice.control.hint" else "chat.voice.control.interruptHint"),
            pttUnavailableReason,
        ).joinToString("\n")
        OptionalTooltip(pttTooltip) {
            NavigationAction(
                selected = pttState == PttState.RECORDING,
                onClick = { coroutineScope.launch { pttEventHandler.handlePTTEvent(PTTEvent.SINGLE_CLICK) } },
                colors = NavigationActionDefaults.surfaceColors(),
                modifier = Modifier.size(NavigationControlDefaults.size)
                    .advancedPttGestures(pttEventHandler, coroutineScope)
                    .testTag("corner-controls-${side.tag}-ptt"),
            ) {
                BadgedBox(
                    badge = {
                        if (pttState == PttState.RECORDING) {
                            Badge(
                                modifier = Modifier.testTag("corner-controls-${side.tag}-recording-indicator"),
                                containerColor = MaterialTheme.colorScheme.error,
                            )
                        }
                    },
                ) {
                    if (pttState == PttState.PREPARING || pttState == PttState.FINALIZING) {
                        GromozekaLoadingIndicator(Modifier.size(NavigationControlDefaults.iconSize))
                    } else {
                        Icon(
                            if (pttState == PttState.RECORDING || !pttAvailable) Icons.Default.Stop else Icons.Default.Mic,
                            if (pttAvailable) translation.pushToTalkText else translation.runtime.stopButton,
                            Modifier.size(NavigationControlDefaults.iconSize),
                        )
                    }
                }
            }
        }
        val modeLabel = translation.text(if (voiceAutoSend) "chat.voice.afterDictation.send" else "chat.voice.afterDictation.input")
        val modeHint = translation.text(if (voiceAutoSend) "chat.voice.afterDictation.sendHint" else "chat.voice.afterDictation.inputHint")
        OptionalTooltip(modeHint) {
            NavigationAction(
                selected = voiceAutoSend,
                onClick = { onVoiceAutoSendChange(!voiceAutoSend) },
                colors = NavigationActionDefaults.surfaceColors(),
                modifier = Modifier.size(NavigationControlDefaults.size).testTag("corner-controls-${side.tag}-voice-mode")
                    .semantics { contentDescription = modeHint; stateDescription = modeLabel },
            ) {
                Icon(
                    if (voiceAutoSend) Icons.Default.DictationSend else Icons.Default.DictationInput,
                    contentDescription = null,
                    modifier = Modifier.size(NavigationControlDefaults.iconSize),
                )
            }
        }
        permissionGroup?.let { group ->
            val activeIndex = group.controls.indexOfFirst { it.data.id in activeInstructionIds }
                .takeIf { it >= 0 } ?: group.selectedByDefault
            val activeControl = group.controls[activeIndex]
            val nextIndex = (activeIndex + 1) % group.controls.size
            val tooltip = "${group.displayTitle(translation)}: ${activeControl.data.displayTitle(translation)}\n${activeControl.data.displayDescription(translation)}"
            OptionalTooltip(tooltip) {
                NavigationAction(
                    selected = activeControl.data.id == "mode_writable",
                    onClick = { onSelectInstruction(group, nextIndex) },
                    colors = NavigationActionDefaults.surfaceColors(),
                    modifier = Modifier.size(NavigationControlDefaults.size).testTag("corner-controls-${side.tag}-permission"),
                ) {
                    NavigationActionLabel(activeControl.displayShortLabel(translation))
                }
            }
        }
        OptionalTooltip(messageDeliveryMode.displayLabel(translation)) {
            NavigationAction(
                selected = false,
                onClick = onSendMessage,
                enabled = canSubmit,
                colors = NavigationActionDefaults.surfaceColors(),
                modifier = Modifier.size(NavigationControlDefaults.size).testTag("corner-controls-${side.tag}-send")
                    .semantics { contentDescription = translation.text("chat.input.send") },
            ) {
                BadgedBox(badge = { if (pendingMessagesCount > 0) Badge { Text("$pendingMessagesCount") } }) {
                    if (isSubmittingMessage) {
                        GromozekaLoadingIndicator(Modifier.size(NavigationControlDefaults.iconSize))
                    } else {
                        Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(NavigationControlDefaults.iconSize))
                    }
                }
            }
        }
        if (showLiveControl) {
            val liveActive = liveVoiceInputState != LiveVoiceInputState.IDLE
            val liveLabel = if (liveActive) translation.text("chat.voice.continuous.stop")
                else liveVoiceInputUnavailableReason ?: translation.text("chat.voice.continuous.start")
            OptionalTooltip(liveLabel) {
                NavigationAction(
                    selected = liveActive,
                    onClick = { coroutineScope.launch { liveVoiceInputService.toggle() } },
                    enabled = liveActive || liveVoiceInputUnavailableReason == null,
                    colors = NavigationActionDefaults.tonalColors(
                        selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        selectedContentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    ),
                    modifier = Modifier.size(NavigationControlDefaults.size).testTag("corner-controls-${side.tag}-live"),
                ) {
                    Icon(
                        Icons.Default.VoiceWave,
                        translation.text(if (liveActive) "chat.voice.continuous.stop" else "chat.voice.continuous.start"),
                        Modifier.size(NavigationControlDefaults.iconSize),
                    )
                }
            }
        }
    }
}
