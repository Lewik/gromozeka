package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.MessageInstructionGroup
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.presentation.services.LiveVoiceInputService
import com.gromozeka.presentation.services.LiveVoiceInputState
import com.gromozeka.presentation.services.PttEventHandler
import com.gromozeka.presentation.services.PttState
import com.gromozeka.presentation.ui.LocalTranslation
import com.gromozeka.presentation.ui.NavigationAction
import com.gromozeka.presentation.ui.NavigationControlDefaults
import com.gromozeka.presentation.ui.OptionalTooltip
import com.gromozeka.presentation.ui.icons.Icon
import com.gromozeka.presentation.ui.icons.Icons
import kotlinx.coroutines.CoroutineScope

enum class ConversationCornerControlSide(val tag: String) {
    LEFT("left"),
    RIGHT("right"),
}

internal fun conversationCornerControlsEnabled(
    hasCurrentConversation: Boolean,
    showTabsAtBottom: Boolean,
    placement: UserDeviceSettings.CornerControlsPlacement,
): Boolean = hasCurrentConversation && !showTabsAtBottom &&
    placement != UserDeviceSettings.CornerControlsPlacement.OFF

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
    Column(
        Modifier.width(NavigationControlDefaults.size).background(MaterialTheme.colorScheme.surface)
            .testTag("corner-controls-${side.tag}-rail"),
    ) {
        PttControlButton(
            pttEventHandler = pttEventHandler,
            coroutineScope = coroutineScope,
            pttState = pttState,
            pttAvailable = pttAvailable,
            pttUnavailableReason = pttUnavailableReason,
            testTag = "corner-controls-${side.tag}-ptt",
            recordingIndicatorTestTag = "corner-controls-${side.tag}-recording-indicator",
        )
        VoiceAutoSendControlButton(
            voiceAutoSend = voiceAutoSend,
            onVoiceAutoSendChange = onVoiceAutoSendChange,
            testTag = "corner-controls-${side.tag}-voice-mode",
        )
        permissionGroup?.let { group ->
            QuickMessageInstructionButton(
                group = group,
                activeInstructionIds = activeInstructionIds,
                onSelect = onSelectInstruction,
                modifier = Modifier.testTag("corner-controls-${side.tag}-permission"),
            )
        }
        SendComposerControlButton(
            canSubmit = canSubmit,
            isSubmittingMessage = isSubmittingMessage,
            pendingMessagesCount = pendingMessagesCount,
            messageDeliveryMode = messageDeliveryMode,
            onSendMessage = onSendMessage,
            testTag = "corner-controls-${side.tag}-send",
        )
        if (showLiveControl) {
            LiveVoiceControlButton(
                liveVoiceInputService = liveVoiceInputService,
                liveVoiceInputState = liveVoiceInputState,
                liveVoiceInputUnavailableReason = liveVoiceInputUnavailableReason,
                coroutineScope = coroutineScope,
                testTag = "corner-controls-${side.tag}-live",
            )
        }
    }
}
