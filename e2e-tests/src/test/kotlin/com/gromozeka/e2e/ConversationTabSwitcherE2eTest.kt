package com.gromozeka.e2e

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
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
import com.gromozeka.presentation.ui.UiTestTag
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ConversationTabSwitcherE2eTest {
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

            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.Tab) }
            row(previous).assertIsSelected().assertTextContains(previous.displayName)
            composer().assertIsFocused()
            assertEquals(first.id, app.tabState.value.currentTab?.conversationId)
            saveScreenshot("conversation-tab-switcher-held")

            keys.performKeyInput { pressKey(Key.Tab) }
            row(beforePrevious).assertIsSelected()
            keys.performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.Tab); keyUp(Key.ShiftLeft) }
            row(previous).assertIsSelected()
            keys.performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.Tab); pressKey(Key.Tab); keyUp(Key.ShiftLeft) }
            row(tabs[1]).assertIsSelected().assertIsDisplayed()
            saveScreenshot("conversation-tab-switcher-wrapped")
            keys.performKeyInput { pressKey(Key.Tab); pressKey(Key.Tab) }
            row(previous).assertIsSelected()
            assertEquals(first.id, app.tabState.value.currentTab?.conversationId)
            keys.performKeyInput { keyUp(switchModifier) }
            waitUntil { app.tabState.value.currentTab?.conversationId == previous.id }
            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()

            composer().performClick()
            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.Tab); keyUp(switchModifier) }
            waitUntil { app.tabState.value.currentTab?.conversationId == first.id }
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
            composer().performClick()
            val keys = onNodeWithTag(UiTestTag.AppRoot.value)

            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.Tab); pressKey(Key.Escape); keyUp(switchModifier) }
            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()
            assertEquals(current.id, app.tabState.value.currentTab?.conversationId)

            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.Tab) }
            row(previous).assertIsSelected()
            runBlocking { app.closeConversationTab(previous.id) }
            waitUntil { app.tabState.value.tabs.none { it.conversationId == previous.id } }
            keys.performKeyInput { keyUp(switchModifier) }
            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()
            assertEquals(current.id, app.tabState.value.currentTab?.conversationId)

            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.Tab) }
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

            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.Tab) }
            onNodeWithTag("conversation-tab-switcher").assertExists()
            composer().assertIsFocused()
            keys.performKeyInput { pressKey(Key.Backspace); pressKey(Key.Escape); keyUp(switchModifier) }

            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()
            assertEquals(current.id, client.components.appViewModel.tabState.value.currentTab?.conversationId)
            composer().assertTextContains(draft)

            keys.performKeyInput { pressKey(Key.Backspace) }
            composer().assertTextContains(draft.dropLast(1))
        }

    @Test
    fun configuredNewConversationShortcutClosesTheSwitcherAndRuns() =
        runGromozekaUiTest("conversation-tab-switcher-shortcut", isolatedServer = true) { client ->
            client.openConversations(count = 2)
            client.bindNewConversation(KeyboardShortcutKey.F8)
            val app = client.components.appViewModel
            val keys = onNodeWithTag(UiTestTag.AppRoot.value)

            composer().performClick()
            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.F8); keyUp(switchModifier) }
            waitUntil(timeoutMillis = 10_000) { app.tabState.value.tabs.size == 3 }

            composer().performClick()
            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.Tab) }
            onNodeWithTag("conversation-tab-switcher").assertExists()
            keys.performKeyInput { pressKey(Key.F8) }
            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()
            keys.performKeyInput { keyUp(switchModifier) }
            waitUntil(timeoutMillis = 10_000) { app.tabState.value.tabs.size == 4 }
            assertEquals(app.tabState.value.tabs.last().conversationId, app.tabState.value.currentTab?.conversationId)
        }

    @Test
    fun nonConsumingShortcutDoesNotEditTheDraftWhenItClosesTheSwitcher() =
        runGromozekaUiTest("conversation-tab-switcher-shortcut-draft", isolatedServer = true) { client ->
            val source = client.openConversations(count = 2).last()
            client.bindNewConversation(KeyboardShortcutKey.BACKSPACE, consumeEvent = false)
            val draft = "Keep this WORD"
            val app = client.components.appViewModel
            composer().performClick().performTextInput(draft)
            val keys = onNodeWithTag(UiTestTag.AppRoot.value)

            keys.performKeyInput { keyDown(switchModifier); pressKey(Key.Tab) }
            onNodeWithTag("conversation-tab-switcher").assertExists()
            keys.performKeyInput { keyDown(Key.Backspace); keyUp(switchModifier); keyUp(Key.Backspace) }
            waitUntil(timeoutMillis = 10_000) { app.tabState.value.tabs.size == 3 }
            onNodeWithTag("conversation-tab-switcher").assertDoesNotExist()

            onNodeWithTag(UiTestTag.SessionTab(1).value).performClick()
            waitUntil { app.tabState.value.currentTab?.conversationId == source.id }
            composer().assertTextContains(draft)
        }

    private fun E2eClient.bindNewConversation(key: KeyboardShortcutKey, consumeEvent: Boolean = true) {
        val modifier = if (switchModifier == Key.AltLeft) KeyboardShortcutModifier.ALT else KeyboardShortcutModifier.CONTROL
        components.settingsService.saveSettings {
            val shortcuts = userProfile.keyboardShortcuts.normalized()
            copy(userProfile = userProfile.copy(keyboardShortcuts = shortcuts.copy(bindings = shortcuts.bindings.map {
                if (it.action == KeyboardShortcutAction.NEW_CONVERSATION) {
                    it.copy(key = key, modifiers = setOf(modifier), consumeEvent = consumeEvent)
                } else it
            })))
        }
    }

    private val switchModifier: Key
        get() = if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) Key.AltLeft else Key.CtrlLeft

    private fun ComposeUiTest.composer() = onNodeWithTag(UiTestTag.MessageInput.value)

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
