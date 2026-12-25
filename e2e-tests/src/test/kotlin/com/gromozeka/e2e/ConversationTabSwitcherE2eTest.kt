package com.gromozeka.e2e

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationInitiator
import com.gromozeka.domain.model.KeyboardShortcutAction
import com.gromozeka.domain.model.KeyboardShortcutKey
import com.gromozeka.domain.model.KeyboardShortcutModifier
import com.gromozeka.domain.model.KeyboardShortcutSettings
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.presentation.ui.UiTestTag
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConversationTabSwitcherE2eTest {
    @Test
    fun switchesWithoutClickingInsideTheWindow() =
        runGromozekaUiTest("conversation-tab-switcher-initial-focus", isolatedServer = true) { client ->
            val (previous, current) = client.openConversations(count = 2)
            val app = client.components.appViewModel
            assertEquals(current.id, app.tabState.value.currentTab?.conversationId)

            openSwitcher()
            row(previous).assertIsSelected()
            closeSwitcher()
            waitUntil { app.tabState.value.currentTab?.conversationId == previous.id }
        }

    @Test
    fun switchesByRecencyFromTheComposerWithoutChangingSelectionDuringPreview() =
        runGromozekaUiTest("conversation-tab-switcher", viewportWidth = 1050, viewportHeight = 680, isolatedServer = true) { client ->
            val tabs = client.openConversations()
            val first = tabs.first()
            val previous = tabs.last()
            val beforePrevious = tabs[tabs.lastIndex - 1]
            val app = client.components.appViewModel
            onNodeWithTag(UiTestTag.SessionTab(0).value).performClick()
            waitUntil { app.tabState.value.currentTab?.conversationId == first.id }
            composer().performClick().performTextInput("Draft stays in the original conversation")
            val keys = onNodeWithTag(UiTestTag.AppRoot.value)

            openSwitcher()
            row(previous).assertIsSelected().assertTextContains(previous.displayName)
            switcher().assertIsFocused()
            assertEquals(first.id, app.tabState.value.currentTab?.conversationId)
            saveScreenshot("conversation-tab-switcher-held")

            switcher().performKeyInput { pressKey(Key.Tab) }
            row(beforePrevious).assertIsSelected()
            switcher().performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.Tab); keyUp(Key.ShiftLeft) }
            row(previous).assertIsSelected()
            switcher().performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.Tab); pressKey(Key.Tab); keyUp(Key.ShiftLeft) }
            row(tabs[1]).assertIsSelected().assertIsDisplayed()
            saveScreenshot("conversation-tab-switcher-wrapped")
            switcher().performKeyInput { pressKey(Key.Tab); pressKey(Key.Tab) }
            row(previous).assertIsSelected()
            assertEquals(first.id, app.tabState.value.currentTab?.conversationId)
            closeSwitcher()
            waitUntil { app.tabState.value.currentTab?.conversationId == previous.id }
            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()

            composer().performClick()
            // A quick tap can finish before Compose creates the dialog layer.
            mainClock.autoAdvance = false
            try {
                keys.performKeyInput { keyDown(switchModifier); pressKey(Key.Tab, 0L); keyUp(switchModifier) }
                assertEquals(first.id, app.tabState.value.currentTab?.conversationId)
            } finally {
                mainClock.autoAdvance = true
            }
            composer().assertTextContains("Draft stays in the original conversation")
            assertEquals(tabs.map { it.id }, app.tabState.value.tabs.map { it.conversationId })
        }

    @Test
    fun escapeAndClosingTheHighlightedTabCancelButClickingConfirms() =
        runGromozekaUiTest("conversation-tab-switcher-cancel", isolatedServer = true) { client ->
            val tabs = client.openConversations(count = 3)
            val current = tabs.last()
            val previous = tabs[1]
            val app = client.components.appViewModel
            val keys = onNodeWithTag(UiTestTag.AppRoot.value)

            composer().performClick()
            openSwitcher()
            closeSwitcher(cancel = true)
            switcher().assertDoesNotExist()
            assertEquals(current.id, app.tabState.value.currentTab?.conversationId)

            openSwitcher()
            row(previous).assertIsSelected()
            runBlocking { app.closeConversationTab(previous.id) }
            waitUntil { app.tabState.value.tabs.none { it.conversationId == previous.id } }
            keys.performKeyInput { keyUp(switchModifier) }
            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()
            assertEquals(current.id, app.tabState.value.currentTab?.conversationId)

            openSwitcher()
            row(tabs.first()).performMouseInput { click(center) }
            keys.performKeyInput { keyUp(switchModifier) }
            waitUntil { app.tabState.value.currentTab?.conversationId == tabs.first().id }
            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()
            assertEquals(listOf(tabs.first().id, current.id), app.tabState.value.tabs.map { it.conversationId })
        }

    @Test
    fun cancellingTheSwitcherDoesNotEditTheFocusedDraft() =
        runGromozekaUiTest("conversation-tab-switcher-draft", isolatedServer = true) { client ->
            val current = client.openConversations(count = 2).last()
            val draft = "Keep this WORD"
            composer().performClick().performTextInput(draft)
            composer().assertTextContains(draft)
            val keys = onNodeWithTag(UiTestTag.AppRoot.value)

            openSwitcher()
            onNodeWithTag("conversation-tab-switcher").assertExists()
            switcher().assertIsFocused()
            switcher().performKeyInput { pressKey(Key.Backspace) }
            closeSwitcher(cancel = true)

            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()
            assertEquals(current.id, client.components.appViewModel.tabState.value.currentTab?.conversationId)
            composer().assertTextContains(draft)

            keys.performKeyInput { pressKey(Key.Backspace) }
            composer().assertTextContains(draft.dropLast(1))
        }

    @Test
    fun configuredShortcutIsIgnoredUntilTheSwitcherCloses() =
        runGromozekaUiTest("conversation-tab-switcher-modal-shortcut", isolatedServer = true) { client ->
            val tabs = client.openConversations(count = 2)
            client.bindNewConversationToF8()
            val app = client.components.appViewModel
            val keys = onNodeWithTag(UiTestTag.AppRoot.value)
            val switcher = onNodeWithTag("conversation-tab-switcher")

            composer().performClick()
            openSwitcher()
            switcher.assertExists()
            switcher.performKeyInput { pressKey(Key.F8) }
            switcher.assertExists()
            assertEquals(tabs.last().id, app.tabState.value.currentTab?.conversationId)
            assertEquals(tabs.map { it.id }, app.tabState.value.tabs.map { it.conversationId })

            closeSwitcher(cancel = true)
            switcher.assertDoesNotExist()
            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.F8); keyUp(switchModifier) }
            waitUntil(timeoutMillis = 10_000) { app.tabState.value.tabs.size == 3 }
            assertEquals(app.tabState.value.tabs.last().conversationId, app.tabState.value.currentTab?.conversationId)
        }

    @Test
    fun sendBeforeTheNextFrameDoesNotSubmitFromThePreviousTab() =
        runGromozekaUiTest("conversation-tab-switcher-stale-send", isolatedServer = true) { client ->
            val (from, to) = client.openConversations(count = 2)
            val app = client.components.appViewModel
            val previousDraft = "Draft in the previous tab"
            val currentDraft = "Draft in the newly selected tab"
            composer().performClick().performTextInput(currentDraft)
            onNodeWithTag(UiTestTag.SessionTab(0).value).performClick()
            waitUntil { app.tabState.value.currentTab?.conversationId == from.id }
            val previousTab = checkNotNull(app.tabState.value.currentTab)
            composer().performClick().performTextInput(previousDraft)
            val previousSend = sendAction(UiTestTag.SendButton.value)
            val keys = onNodeWithTag(UiTestTag.AppRoot.value)

            openSwitcher()
            row(to).assertIsSelected()
            mainClock.autoAdvance = false
            try {
                closeSwitcher()
                assertEquals(to.id, app.tabState.value.currentTab?.conversationId)
                composer(useUnmergedTree = true).assertTextContains(previousDraft)
                runOnIdle { previousSend() }
                assertEquals(previousDraft, previousTab.uiState.value.userInput)
            } finally {
                mainClock.autoAdvance = true
            }

            composer().assertTextContains(currentDraft).performClick()
            keys.performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.Enter); keyUp(Key.ShiftLeft) }
            waitUntilRemote { client.sentUserTexts(to) == listOf(currentDraft) }
            assertEquals(emptyList(), runBlocking { client.sentUserTexts(from) })
        }

    @Test
    fun bothSendButtonsKeepTheDraftWhileTheSwitcherIsOpen() =
        runGromozekaUiTest("conversation-tab-switcher-accessibility", isolatedServer = true) { client ->
            val tabs = client.openConversations(count = 2)
            val active = tabs.last()
            val draft = "Draft behind the switcher"
            client.components.settingsService.saveSettings {
                val desktop = userDeviceSettings as UserDeviceSettings.Desktop
                copy(userDeviceSettings = desktop.copy(
                    uiSettings = desktop.uiSettings.copy(
                        showTabsAtBottom = false,
                        cornerControlsPlacement = UserDeviceSettings.CornerControlsPlacement.LEFT,
                    ),
                ))
            }
            composer().performClick().performTextInput(draft)
            val cornerSend = "corner-controls-left-send"
            val sendActions = listOf(UiTestTag.SendButton.value, cornerSend).map { sendAction(it) }

            openSwitcher()
            row(tabs.first()).assertIsSelected()
            // The desktop accessibility client can retain actions fetched before opening the dialog.
            runOnIdle { sendActions.forEach { it() } }
            closeSwitcher(cancel = true)
            composer().assertTextContains(draft)
            assertTrue(runBlocking { client.sentUserTexts(active).isEmpty() })

            onNodeWithTag(cornerSend).assertIsEnabled().performClick()
            waitUntilRemote { client.sentUserTexts(active) == listOf(draft) }
        }

    private suspend fun E2eClient.sentUserTexts(conversation: Conversation): List<String> =
        components.loadRecentHistoryMessages(conversation.id).flatMap { message ->
            message.content.filterIsInstance<Conversation.Message.ContentItem.UserMessage>().map { it.text }
        }

    private fun E2eClient.bindNewConversationToF8() {
        val modifier = if (switchModifier == Key.AltLeft) KeyboardShortcutModifier.ALT else KeyboardShortcutModifier.CONTROL
        components.settingsService.saveSettings {
            val shortcuts = KeyboardShortcutSettings()
            copy(userProfile = userProfile.copy(keyboardShortcuts = shortcuts.copy(bindings = shortcuts.bindings.map {
                if (it.action == KeyboardShortcutAction.NEW_CONVERSATION) {
                    it.copy(key = KeyboardShortcutKey.F8, modifiers = setOf(modifier))
                } else it
            })))
        }
    }

    private val switchModifier: Key
        get() = if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) Key.AltLeft else Key.CtrlLeft

    private fun ComposeUiTest.openSwitcher() {
        val appKeys = onNodeWithTag(UiTestTag.AppRoot.value)
        appKeys.performKeyInput { keyDown(switchModifier); keyDown(Key.Tab) }
        // The dialog's test root did not receive the opening press. Transfer the held keys before release.
        switcher().performKeyInput { keyDown(switchModifier); keyDown(Key.Tab); keyUp(Key.Tab) }
        appKeys.performKeyInput { keyUp(Key.Tab) }
    }

    private fun ComposeUiTest.closeSwitcher(cancel: Boolean = false) {
        switcher().performKeyInput {
            if (cancel) pressKey(Key.Escape)
            keyUp(switchModifier)
        }
        onNodeWithTag(UiTestTag.AppRoot.value).performKeyInput { keyUp(switchModifier) }
    }

    private fun ComposeUiTest.switcher() = onNodeWithTag("conversation-tab-switcher")

    private fun ComposeUiTest.sendAction(tag: String) = checkNotNull(
        onNodeWithTag(tag).assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action,
    )

    private fun ComposeUiTest.composer(useUnmergedTree: Boolean = false) =
        onNodeWithTag(UiTestTag.MessageInput.value, useUnmergedTree = useUnmergedTree)

    private fun ComposeUiTest.row(conversation: Conversation) = onNodeWithTag("conversation-tab-switcher-item:${conversation.id.value}")

    private fun E2eClient.openConversations(count: Int = 7): List<Conversation> = runBlocking {
        val project = components.projectService.create("Tab switcher", "Keyboard navigation regression")
        List(count) { index ->
            val conversation = components.conversationService.create(
                projectId = project.id,
                participants = setOf(Conversation.Participant.User(components.authenticatedUser.id)),
                displayName = "Desktop navigation review — keyboard behavior and accessibility — scenario ${index + 1}",
            )
            components.appViewModel.createTab(
                projectId = project.id,
                conversationId = conversation.id,
                setAsCurrent = true,
                initiator = ConversationInitiator.User,
            )
            conversation
        }
    }
}
