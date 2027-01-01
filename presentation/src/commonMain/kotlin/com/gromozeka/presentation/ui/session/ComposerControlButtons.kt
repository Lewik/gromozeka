package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.presentation.services.PTTEvent
import com.gromozeka.presentation.services.PttEventHandler
import com.gromozeka.presentation.services.PttState
import com.gromozeka.presentation.services.ThreadVoicePhase
import com.gromozeka.presentation.ui.GromozekaLoadingIndicator
import com.gromozeka.presentation.ui.LocalTranslation
import com.gromozeka.presentation.ui.NavigationAction
import com.gromozeka.presentation.ui.NavigationActionDefaults
import com.gromozeka.presentation.ui.NavigationControlDefaults
import com.gromozeka.presentation.ui.OptionalTooltip
import com.gromozeka.presentation.ui.advancedPttGestures
import com.gromozeka.presentation.ui.displayLabel
import com.gromozeka.presentation.ui.icons.Icon
import com.gromozeka.presentation.ui.icons.Icons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun VoiceControlButton(
    pttEventHandler: PttEventHandler,
    coroutineScope: CoroutineScope,
    pttState: PttState,
    pttAvailable: Boolean,
    pttUnavailableReason: String?,
    testTag: String,
    recordingIndicatorTestTag: String = "ptt-recording-indicator",
    modifier: Modifier = Modifier,
    threadVoiceRecording: ThreadVoiceRecordingControl? = null,
) {
    val localization = LocalTranslation.current
    val recording = threadVoiceRecording?.let { it.phase == ThreadVoicePhase.ACTIVE } ?: (pttState == PttState.RECORDING)
    val permissionRequired = threadVoiceRecording == null && pttEventHandler.microphonePermissionRequired
    val permissionHint = localization.text("client.voice.microphonePermissionRequired")
    val tooltip = threadVoiceRecording?.tooltip(localization) ?: listOfNotNull(
        when {
            permissionRequired -> permissionHint
            pttAvailable -> localization.text("chat.voice.control.hint")
            else -> localization.text("chat.voice.control.interruptHint")
        },
        pttUnavailableReason?.takeUnless { permissionRequired && it == permissionHint },
    ).joinToString("\n")
    val sized = modifier.size(NavigationControlDefaults.size)
    val buttonModifier = if (threadVoiceRecording == null) {
        sized.advancedPttGestures(pttEventHandler, coroutineScope)
    } else sized
    val onDictationClick: () -> Unit = {
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (pttEventHandler.microphonePermissionRequired) {
                pttEventHandler.requestMicrophonePermission()
            } else {
                pttEventHandler.handlePTTEvent(PTTEvent.SINGLE_CLICK)
            }
        }
    }
    OptionalTooltip(tooltip) {
        NavigationAction(
            onClick = threadVoiceRecording?.onStop ?: onDictationClick,
            selected = threadVoiceRecording != null || recording,
            enabled = threadVoiceRecording?.stopping != true,
            colors = NavigationActionDefaults.surfaceColors(),
            modifier = buttonModifier.testTag(testTag),
        ) {
            BadgedBox(
                badge = {
                    if (recording) {
                        Badge(
                            modifier = Modifier.testTag(recordingIndicatorTestTag),
                            containerColor = MaterialTheme.colorScheme.error,
                        )
                    }
                },
            ) {
                if (threadVoiceRecording == null && (pttState == PttState.PREPARING || pttState == PttState.FINALIZING)) {
                    GromozekaLoadingIndicator(Modifier.size(NavigationControlDefaults.iconSize))
                } else {
                    Icon(
                        when {
                            threadVoiceRecording != null || recording -> Icons.Default.Stop
                            permissionRequired -> Icons.Default.Mic
                            !pttAvailable -> Icons.Default.Stop
                            else -> Icons.Default.Mic
                        },
                        contentDescription = when {
                            threadVoiceRecording != null -> localization.text("threadVoice.stop")
                            permissionRequired -> permissionHint
                            pttAvailable -> localization.pushToTalkText
                            else -> localization.runtime.stopButton
                        },
                        modifier = Modifier.size(NavigationControlDefaults.iconSize),
                        tint = if (permissionRequired) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                        } else {
                            LocalContentColor.current
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun VoiceAutoSendControlButton(
    voiceAutoSend: Boolean,
    onVoiceAutoSendChange: (Boolean) -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val localization = LocalTranslation.current
    val modeLabel = localization.text(if (voiceAutoSend) "chat.voice.afterDictation.send" else "chat.voice.afterDictation.input")
    val modeHint = localization.text(if (voiceAutoSend) "chat.voice.afterDictation.sendHint" else "chat.voice.afterDictation.inputHint")
    OptionalTooltip(modeHint) {
        NavigationAction(
            onClick = { onVoiceAutoSendChange(!voiceAutoSend) },
            selected = voiceAutoSend,
            colors = NavigationActionDefaults.surfaceColors(),
            modifier = modifier.size(NavigationControlDefaults.size).testTag(testTag)
                .semantics { contentDescription = modeHint; stateDescription = modeLabel },
        ) {
            Icon(
                if (voiceAutoSend) Icons.Default.DictationSend else Icons.Default.DictationInput,
                contentDescription = null,
                modifier = Modifier.size(NavigationControlDefaults.iconSize),
            )
        }
    }
}

@Composable
internal fun SendComposerControlButton(
    canSubmit: Boolean,
    isSubmittingMessage: Boolean,
    pendingMessagesCount: Int,
    messageDeliveryMode: MessageDelivery,
    onSendMessage: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val localization = LocalTranslation.current
    OptionalTooltip(messageDeliveryMode.displayLabel(localization)) {
        BadgedBox(badge = { if (pendingMessagesCount > 0) Badge { Text("$pendingMessagesCount") } }) {
            NavigationAction(
                onClick = onSendMessage,
                enabled = canSubmit,
                colors = NavigationActionDefaults.surfaceColors(),
                modifier = modifier.size(NavigationControlDefaults.size).testTag(testTag)
                    .semantics { contentDescription = localization.text("chat.input.send") },
            ) {
                if (isSubmittingMessage) {
                    GromozekaLoadingIndicator(
                        Modifier.size(NavigationControlDefaults.iconSize).testTag("composer-submitting"),
                    )
                } else {
                    Icon(
                        Icons.Default.Send,
                        contentDescription = null,
                        modifier = Modifier.size(NavigationControlDefaults.iconSize),
                    )
                }
            }
        }
    }
}
