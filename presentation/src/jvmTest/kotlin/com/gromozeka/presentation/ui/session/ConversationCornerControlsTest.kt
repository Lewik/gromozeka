package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.model.MessageInstructionGroup
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.presentation.services.LiveVoiceInputState
import com.gromozeka.presentation.services.NoOpLiveVoiceInputService
import com.gromozeka.presentation.services.NoOpPttEventHandler
import com.gromozeka.presentation.services.PttState
import com.gromozeka.presentation.ui.GromozekaTheme
import com.gromozeka.presentation.ui.NavigationControlDefaults
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConversationCornerControlsTest {
    @Test
    fun visibilityDependsOnConversationAndSettingsRatherThanLayoutWidth() {
        for (placement in listOf(
            UserDeviceSettings.CornerControlsPlacement.LEFT,
            UserDeviceSettings.CornerControlsPlacement.RIGHT,
            UserDeviceSettings.CornerControlsPlacement.BOTH,
        )) {
            assertTrue(conversationCornerControlsEnabled(true, false, placement))
        }
        assertFalse(conversationCornerControlsEnabled(false, false, UserDeviceSettings.CornerControlsPlacement.BOTH))
        assertFalse(conversationCornerControlsEnabled(true, true, UserDeviceSettings.CornerControlsPlacement.BOTH))
        assertFalse(conversationCornerControlsEnabled(true, false, UserDeviceSettings.CornerControlsPlacement.OFF))
    }

    @Test
    fun armAndFloatingRailUseContiguousNavigationCells() = runComposeUiTest {
        setContent {
            GromozekaTheme {
                val scope = rememberCoroutineScope()
                Row {
                    ConversationCornerTabArm(
                        side = ConversationCornerControlSide.LEFT,
                        canNavigateTabs = true,
                        onPreviousTab = {},
                        onNextTab = {},
                    )
                    ConversationCornerControlRail(
                        side = ConversationCornerControlSide.LEFT,
                        pttEventHandler = NoOpPttEventHandler,
                        coroutineScope = scope,
                        pttState = PttState.RECORDING,
                        pttAvailable = true,
                        pttUnavailableReason = null,
                        voiceAutoSend = false,
                        onVoiceAutoSendChange = {},
                        permissionGroup = MessageInstructionGroup.defaults().single { it.id == "write_access" },
                        activeInstructionIds = setOf("mode_readonly"),
                        onSelectInstruction = { _, _ -> },
                        canSubmit = false,
                        isSubmittingMessage = false,
                        pendingMessagesCount = 0,
                        messageDeliveryMode = MessageDelivery.STEER,
                        onSendMessage = {},
                        showLiveControl = true,
                        liveVoiceInputService = NoOpLiveVoiceInputService(),
                        liveVoiceInputState = LiveVoiceInputState.IDLE,
                        liveVoiceInputUnavailableReason = "Unavailable in test",
                    )
                }
            }
        }

        onNodeWithTag("corner-controls-left-arm").assertWidthIsEqualTo(96.dp)
            .assertHeightIsEqualTo(NavigationControlDefaults.size)
        val previous = cellBounds("corner-controls-left-previous-tab")
        val next = cellBounds("corner-controls-left-next-tab")
        assertEquals(previous.right, next.left)

        onNodeWithTag("corner-controls-left-rail").assertWidthIsEqualTo(NavigationControlDefaults.size)
            .assertHeightIsEqualTo(240.dp)
        onNodeWithTag("corner-controls-left-recording-indicator", useUnmergedTree = true).assertExists()
        val rail = listOf("ptt", "voice-mode", "permission", "send", "live")
            .map { cellBounds("corner-controls-left-$it") }
        rail.zipWithNext().forEach { (upper, lower) -> assertEquals(upper.bottom, lower.top) }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.cellBounds(tag: String): Rect {
        val node = onNodeWithTag(tag).assertWidthIsEqualTo(NavigationControlDefaults.size)
            .assertHeightIsEqualTo(NavigationControlDefaults.size)
        val bounds = node.fetchSemanticsNode().boundsInRoot
        assertEquals(bounds.width, bounds.height)
        return bounds
    }
}
