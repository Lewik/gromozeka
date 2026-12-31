package com.gromozeka.presentation.ui.viewmodel

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.*
import com.gromozeka.domain.service.ConversationDomainService
import com.gromozeka.domain.service.ConversationTabLayoutService
import com.gromozeka.domain.service.SettingsService
import com.gromozeka.presentation.services.NoOpAttachmentAcquisitionController
import com.gromozeka.presentation.services.NoOpPttEventHandler
import com.gromozeka.presentation.services.NoOpTurnCompletionNotificationSink
import com.gromozeka.presentation.services.TurnCompletionNotificationService
import com.gromozeka.presentation.services.UnifiedGestureDetector
import com.gromozeka.presentation.services.translation.data.Translation
import com.gromozeka.presentation.ui.ConversationTabSwitcher
import com.gromozeka.presentation.ui.ConversationTabSwitcherDialog
import com.gromozeka.presentation.ui.DesktopWindowShortcuts
import com.gromozeka.presentation.ui.FocusedKeyboardShortcuts
import com.gromozeka.presentation.ui.conversationTabModifierForOs
import com.gromozeka.presentation.ui.keyboardShortcutModifiers
import com.gromozeka.presentation.ui.session.ConversationActivity
import com.gromozeka.presentation.ui.session.ConversationActivityPresentation
import com.gromozeka.presentation.ui.session.ConversationIndicatorState
import com.gromozeka.presentation.ui.session.ConversationPressure
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelConversationSyncTest {
    @Test
    fun externalRenameUpdatesAnOpenTabWithoutUiObservers() = runTest {
        val fixture = Fixture(backgroundScope)
        val conversation = fixture.add("one", "project-a")
        fixture.open(conversation)
        runCurrent()

        fixture.renameExternally(conversation, "Renamed by an agent")
        runCurrent()

        assertEquals("Renamed by an agent", fixture.app.conversations.value[conversation.id]?.displayName)
    }

    @Test
    fun observesEveryOpenProjectEvenWhileASystemTabIsSelected() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("one", "project-a")
        val second = fixture.add("two", "project-b")
        fixture.open(first)
        fixture.open(second)
        fixture.app.selectTab(-2)
        runCurrent()

        fixture.renameExternally(first, "First renamed")
        fixture.renameExternally(second, "Second renamed")
        runCurrent()

        assertEquals("First renamed", fixture.app.conversations.value[first.id]?.displayName)
        assertEquals("Second renamed", fixture.app.conversations.value[second.id]?.displayName)
    }

    @Test
    fun projectObservationReplacesMissingConversationsAndAnEmptySnapshot() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("one", "project-a")
        val removed = fixture.add("two", "project-a")
        val otherProject = fixture.add("three", "project-b")
        fixture.open(first)
        fixture.open(otherProject)
        runCurrent()
        assertEquals(setOf(first.id, removed.id, otherProject.id), fixture.app.conversations.value.keys)

        fixture.removeExternally(removed)
        runCurrent()
        assertEquals(setOf(first.id, otherProject.id), fixture.app.conversations.value.keys)

        fixture.removeExternally(first)
        runCurrent()
        assertEquals(setOf(otherProject.id), fixture.app.conversations.value.keys)
    }

    @Test
    fun conversationObservationRecoversWhileItsTabRemainsOpen() = runTest {
        val fixture = Fixture(backgroundScope)
        val conversation = fixture.add("one", "project-a")
        fixture.open(conversation)
        runCurrent()

        fixture.failNextConversationObservation(conversation.projectId)
        fixture.renameExternally(conversation, "Dropped update")
        runCurrent()
        fixture.renameExternally(conversation, "Recovered update")
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals("Recovered update", fixture.app.conversations.value[conversation.id]?.displayName)
        assertEquals(2, fixture.startedObservers[conversation.projectId])
    }

    @Test
    fun agentObservationRecoversWhileItsTabRemainsOpen() = runTest {
        val fixture = Fixture(backgroundScope)
        val conversation = fixture.add("one", "project-a")
        fixture.open(conversation)
        runCurrent()

        fixture.failNextAgentObservation(conversation.projectId)
        fixture.updateAgents(conversation.projectId, listOf(fixture.defaultAgent.copy(name = "Dropped update")))
        runCurrent()
        fixture.updateAgents(conversation.projectId, listOf(fixture.defaultAgent.copy(name = "Recovered agent")))
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals("Recovered agent", fixture.app.tabState.value.tabs.single().agentMentionCandidates.value.single().name)
        assertEquals(2, fixture.startedAgentObservers[conversation.projectId])
    }

    @Test
    fun reopeningAProjectDoesNotReplayAgentsFromItsClosedTab() = runTest {
        val fixture = Fixture(backgroundScope)
        val conversation = fixture.add("one", "project-a")
        fixture.open(conversation)
        runCurrent()
        assertEquals("Default", fixture.app.tabState.value.tabs.single().agentMentionCandidates.value.single().name)

        fixture.app.closeTab(0)
        runCurrent()
        fixture.updateAgents(conversation.projectId, listOf(fixture.defaultAgent.copy(name = "Fresh agent")))
        val observationGate = fixture.pauseNextAgentObservation(conversation.projectId)

        fixture.open(conversation)
        runCurrent()
        assertTrue(fixture.app.tabState.value.tabs.single().agentMentionCandidates.value.isEmpty())

        observationGate.complete(Unit)
        runCurrent()
        assertEquals("Fresh agent", fixture.app.tabState.value.tabs.single().agentMentionCandidates.value.single().name)
    }

    @Test
    fun sharesProjectObservationUntilItsLastTabClosesAndStopsOnCleanup() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("one", "project-a")
        val second = fixture.add("two", "project-a")
        fixture.open(first)
        runCurrent()
        fixture.open(second)
        runCurrent()
        assertEquals(1, fixture.activeObservers[first.projectId])
        assertEquals(1, fixture.startedObservers[first.projectId])
        assertEquals(1, fixture.activeAgentObservers[first.projectId])
        assertEquals(1, fixture.startedAgentObservers[first.projectId])

        fixture.app.closeTab(0)
        runCurrent()
        assertEquals(1, fixture.activeObservers[first.projectId])
        assertEquals(1, fixture.startedObservers[first.projectId])
        assertEquals(1, fixture.activeAgentObservers[first.projectId])
        assertEquals(1, fixture.startedAgentObservers[first.projectId])

        fixture.app.closeTab(0)
        runCurrent()
        assertEquals(0, fixture.activeObservers[first.projectId])
        assertEquals(0, fixture.activeAgentObservers[first.projectId])

        fixture.open(first)
        runCurrent()
        fixture.app.cleanup()
        runCurrent()
        assertEquals(0, fixture.activeObservers[first.projectId])
        assertEquals(0, fixture.activeAgentObservers[first.projectId])
    }

    @Test
    fun movingATabAppliesTheCanonicalOrderAndKeepsTheSelectedConversation() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("one", "project-a")
        val second = fixture.add("two", "project-a")
        val third = fixture.add("three", "project-a")
        fixture.open(first); fixture.open(second); fixture.open(third)
        fixture.app.selectTab(1)
        fixture.nextMovedLayout = ConversationTabLayout(listOf(second.id, third.id, first.id), revision = 4)

        fixture.app.moveTab(first.id, 2)
        runCurrent()

        assertEquals(listOf(first.id to 2), fixture.movedTabs)
        assertEquals(listOf(second.id, third.id, first.id), fixture.app.tabState.value.tabs.map { it.conversationId })
        assertEquals(0, fixture.app.tabState.value.currentTabIndex)
        assertEquals(second.id, fixture.app.tabState.value.currentTab?.conversationId)
    }

    @Test
    fun conversationSwitchOrderFollowsSelectionAndSelectsOnlyStillOpenIds() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("one", "project-a")
        val second = fixture.add("two", "project-a")
        val third = fixture.add("three", "project-a")
        fixture.open(first); fixture.open(second); fixture.open(third)
        val app = fixture.app
        app.selectTab(0)
        assertEquals(listOf(first.id, third.id, second.id), app.tabState.value.conversationSwitchOrder())

        app.applyConversationTabLayout(ConversationTabLayout(listOf(second.id, first.id, third.id), revision = 4))
        assertEquals(listOf(first.id, third.id, second.id), app.tabState.value.conversationSwitchOrder())
        app.selectOpenConversation(third.id, previous = first.id)
        assertEquals(third.id, app.tabState.value.currentTab?.conversationId)
        assertEquals(listOf(third.id, first.id, second.id), app.tabState.value.conversationSwitchOrder())

        app.applyConversationTabLayout(ConversationTabLayout(listOf(second.id, third.id), revision = 5))
        app.selectOpenConversation(first.id, previous = third.id)
        app.selectOpenConversation(second.id, previous = first.id)
        assertEquals(third.id, app.tabState.value.currentTab?.conversationId)
        assertEquals(listOf(third.id, second.id), app.tabState.value.conversationSwitchOrder())
        assertEquals(listOf(second.id, third.id), app.tabState.value.tabs.map { it.conversationId })
    }

    @Test
    fun desktopTabGestureFreezesCandidatesDespiteChangesToTheOpenLayout() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("one", "project-a")
        val second = fixture.add("two", "project-a")
        val third = fixture.add("three", "project-a")
        val fourth = fixture.add("four", "project-a")
        fixture.open(first)
        val app = fixture.app
        for (tab in listOf(second, third)) app.createTab(tab.projectId, conversationId = tab.id, setAsCurrent = false)
        val switcher = ConversationTabSwitcher(KeyboardShortcutModifier.CONTROL)
        val selections = mutableListOf<Conversation.Id>()
        fun tabs() = app.tabState.value
        fun tab(type: KeyEventType) = switcher.handleKey(Key.Tab, type, setOf(KeyboardShortcutModifier.CONTROL),
            tabs(), enabled = true, reserved = emptySet()) { id, _ -> selections += id }

        assertTrue(tab(KeyEventType.KeyDown))
        assertEquals(second.id, switcher.selection(tabs())?.highlighted)
        assertTrue(tab(KeyEventType.KeyDown)) // Autorepeat is not a second press.
        assertEquals(second.id, switcher.selection(tabs())?.highlighted)
        assertTrue(tab(KeyEventType.KeyUp))
        app.applyConversationTabLayout(ConversationTabLayout(listOf(third.id, first.id, fourth.id, second.id), revision = 4))
        assertTrue(tab(KeyEventType.KeyDown))
        assertEquals(listOf(first.id, second.id, third.id), switcher.selection(tabs())?.order)
        assertEquals(third.id, switcher.selection(tabs())?.highlighted)
        assertEquals(emptyList(), selections)

        assertTrue(switcher.handleKey(Key.CtrlLeft, KeyEventType.KeyUp, emptySet(), tabs(), true, emptySet()) { id, _ -> selections += id })
        assertTrue(tab(KeyEventType.KeyUp))
        assertEquals(listOf(third.id), selections)
        assertNull(switcher.selection(tabs()))
    }

    @Test
    fun desktopTabGestureHonorsOtherBindingsOnlyBeforeOpeningAndCancelsOnBlur() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open(fixture.add("one", "project-a"))
        fixture.open(fixture.add("two", "project-a"))
        val tabs = fixture.app.tabState.value
        val expectedModifiers = mapOf("Mac OS X" to KeyboardShortcutModifier.ALT,
            "Windows 11" to KeyboardShortcutModifier.CONTROL, "Linux" to KeyboardShortcutModifier.CONTROL)
        for ((os, expected) in expectedModifiers) {
            assertEquals(expected, conversationTabModifierForOs(os))
            val switcher = ConversationTabSwitcher(expected)
            val chord = setOf(expected)
            fun handle(
                key: Key = Key.Tab,
                type: KeyEventType = KeyEventType.KeyDown,
                modifiers: Set<KeyboardShortcutModifier> = chord,
                reserved: Set<Set<KeyboardShortcutModifier>> = emptySet(),
            ) = switcher.handleKey(key, type, modifiers, tabs, true, reserved) { _, _ -> error("Should not switch") }

            val reverse = chord + KeyboardShortcutModifier.SHIFT
            val reserved = setOf(reverse)
            assertFalse(handle(modifiers = emptySet()))
            assertFalse(handle(reserved = setOf(chord)))
            assertFalse(handle(modifiers = reverse, reserved = reserved))
            switcher.composerIsComposing = { true }
            assertFalse(handle())
            switcher.composerIsComposing = null
            assertTrue(handle())
            assertTrue(handle(type = KeyEventType.KeyUp))
            assertTrue(handle(modifiers = reverse, reserved = reserved))
            assertEquals(tabs.currentTab?.conversationId, switcher.selection(tabs)?.highlighted)
            assertTrue(handle(type = KeyEventType.KeyUp, modifiers = reverse))
            switcher.reset()
            val modifierKey = if (expected == KeyboardShortcutModifier.ALT) Key.AltLeft else Key.CtrlLeft
            assertFalse(handle(modifierKey, KeyEventType.KeyUp, emptySet()))
            assertNull(switcher.selection(tabs))
        }
    }

    @Test
    fun desktopTabShortcutWorksAfterTheFocusedControlIsRemoved() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.open(fixture.add("one", "project-a"))
        fixture.open(fixture.add("two", "project-a"))
        val settings = fixture.app.tabState.value.copy(currentTabIndex = null)
        DesktopTabShortcutScene(settings, backgroundScope).use { window ->
            window.draw()
            assertTrue(window.mainHasFocus)
            window.key(Key.CtrlLeft, KeyEventType.KeyDown)
            window.pressTab()
            val selected = checkNotNull(window.highlighted)
            assertTrue(window.key(Key.CtrlLeft, KeyEventType.KeyUp, control = false))
            window.draw()
            assertEquals(selected, window.current)
            assertFalse(window.mainHasFocus, "Switching must detach the focused control without blurring the window")

            window.key(Key.CtrlLeft, KeyEventType.KeyDown)
            window.pressTab()
            val other = settings.tabs.single { it.conversationId != selected }.conversationId
            assertEquals(other, window.highlighted)
        }
    }

    @Test
    fun desktopTabShortcutReopensBeforeTheNextFrameAndClosesWithoutALingeringLayer() = runTest {
        val fixture = Fixture(backgroundScope)
        val previous = fixture.add("one", "project-a").also { fixture.open(it) }
        fixture.open(fixture.add("two", "project-a"))
        DesktopTabShortcutScene(fixture.app.tabState.value, backgroundScope).use { window ->
            window.draw()
            window.key(Key.CtrlLeft, KeyEventType.KeyDown)
            window.pressTab()
            window.draw(frames = 16)
            assertEquals(2, window.layers)
            assertTrue(window.key(Key.Escape, KeyEventType.KeyDown))
            assertTrue(window.key(Key.Escape, KeyEventType.KeyUp))
            assertNull(window.highlighted)
            assertEquals(2, window.layers, "The previous frame still contains the dialog layer")

            window.pressTab()
            assertEquals(previous.id, window.highlighted)
            assertTrue(window.key(Key.CtrlLeft, KeyEventType.KeyUp, control = false))
            assertEquals(previous.id, window.current)
            window.draw()
            assertEquals(1, window.layers, "The next frame must remove the dialog layer")
        }
    }

    @Test
    fun lateMoveResponseCannotRollBackANewerLayoutOrPublishTheWrongCurrentTab() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("one", "project-a")
        val second = fixture.add("two", "project-a")
        val third = fixture.add("three", "project-a")
        fixture.open(first); fixture.open(second); fixture.open(third)
        fixture.app.applyConversationTabLayout(
            ConversationTabLayout(listOf(first.id, second.id, third.id), revision = 3),
        )
        fixture.app.selectTab(1)
        runCurrent()

        val currentTabEmissions = mutableListOf<Conversation.Id?>()
        backgroundScope.launch {
            fixture.app.tabState.map { it.currentTab?.conversationId }.collect(currentTabEmissions::add)
        }
        runCurrent()

        fixture.moveResponseGate = CompletableDeferred()
        val move = backgroundScope.launch { fixture.app.moveTab(first.id, 2) }
        runCurrent()
        assertEquals(listOf(first.id to 2), fixture.movedTabs)

        fixture.app.applyConversationTabLayout(
            ConversationTabLayout(listOf(second.id, third.id, first.id), revision = 5),
        )
        runCurrent()
        fixture.moveResponseGate?.complete(
            ConversationTabLayout(listOf(third.id, first.id, second.id), revision = 4),
        )
        move.join()
        runCurrent()

        assertEquals(listOf(second.id, third.id, first.id), fixture.app.tabState.value.tabs.map { it.conversationId })
        assertEquals(0, fixture.app.tabState.value.currentTabIndex)
        assertEquals(second.id, fixture.app.tabState.value.currentTab?.conversationId)
        assertTrue(currentTabEmissions.isNotEmpty())
        assertTrue(currentTabEmissions.all { it == second.id }, "Unexpected current-tab emissions: $currentTabEmissions")
    }

    @Test
    fun olderLayoutIsIgnoredButEqualRevisionCanUpdateTheVisibleProjection() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("one", "project-a")
        val second = fixture.add("two", "project-a")
        fixture.open(first); fixture.open(second)

        fixture.app.applyConversationTabLayout(ConversationTabLayout(listOf(first.id, second.id), revision = 4))
        fixture.app.applyConversationTabLayout(ConversationTabLayout(listOf(second.id, first.id), revision = 3))
        assertEquals(listOf(first.id, second.id), fixture.app.tabState.value.tabs.map { it.conversationId })

        fixture.app.applyConversationTabLayout(ConversationTabLayout(listOf(second.id, first.id), revision = 4))
        assertEquals(listOf(second.id, first.id), fixture.app.tabState.value.tabs.map { it.conversationId })
    }

    @Test
    fun equalRevisionRetriesATabThatWasTemporarilyUnavailable() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("one", "project-a")
        val unavailableId = Conversation.Id("two")

        fixture.app.applyConversationTabLayout(
            ConversationTabLayout(listOf(first.id, unavailableId), revision = 4),
        )
        assertEquals(listOf(first.id), fixture.app.tabState.value.tabs.map { it.conversationId })

        val second = fixture.add("two", "project-a")
        fixture.app.applyConversationTabLayout(
            ConversationTabLayout(listOf(first.id, second.id), revision = 4),
        )
        assertEquals(listOf(first.id, second.id), fixture.app.tabState.value.tabs.map { it.conversationId })
    }

    @Test
    fun restoredTabsReceiveExternalRenames() = runTest {
        val fixture = Fixture(backgroundScope)
        val conversation = fixture.add("restored", "project-a")
        fixture.app.applyConversationTabLayout(ConversationTabLayout(conversationIds = listOf(conversation.id)))
        runCurrent()

        fixture.renameExternally(conversation, "Restored and renamed")
        runCurrent()

        assertEquals("Restored and renamed", fixture.app.conversations.value[conversation.id]?.displayName)
    }

    @Test
    fun localRenameImmediatelyAppliesTheServerResultAndTrimsInput() = runTest {
        val fixture = Fixture(backgroundScope)
        val conversation = fixture.add("one", "project-a")
        fixture.open(conversation)
        runCurrent()

        val result = fixture.app.renameConversation(conversation.id, "  New title  ")

        assertEquals("New title", result.displayName)
        assertEquals(result, fixture.app.conversations.value[conversation.id])
    }

    @Test
    fun restartCopiesPinsWithTheCurrentDefaultAgentAndClosesOnlyTheCapturedSource() = runTest {
        val fixture = Fixture(backgroundScope)
        val source = fixture.add("source", "project-a")
        val other = fixture.add("other", "project-a")
        fixture.open(source); fixture.open(other); runCurrent()
        fixture.app.restartWithCopiedPins(source.id)
        runCurrent()
        assertEquals(listOf(source.id), fixture.copiedSources)
        assertEquals(listOf(source.id), fixture.closedTabs)
        val expected = setOf(Conversation.Participant.User(User.Id("user")), Conversation.Participant.Agent(fixture.defaultAgent.id))
        assertEquals(listOf(expected), fixture.copiedParticipants)
        assertEquals(listOf(other.id, Conversation.Id("restart-1")), fixture.app.tabState.value.tabs.map { it.conversationId })
        assertEquals(Conversation.Id("restart-1"), fixture.app.tabState.value.currentTab?.conversationId)
    }

    @Test
    fun failedPinCopyDoesNotCloseTheOldTabOrFallBackToCreate() = runTest {
        val fixture = Fixture(backgroundScope)
        val source = fixture.add("source", "project-a")
        fixture.open(source); runCurrent(); fixture.failCopy = true
        assertFailsWith<ConversationPinOperationFailedException> { fixture.app.restartWithCopiedPins(source.id) }
        assertEquals(listOf(source.id), fixture.app.tabState.value.tabs.map { it.conversationId })
        assertTrue(fixture.closedTabs.isEmpty())
        assertTrue(fixture.copiedSources.isEmpty())
    }

    @Test
    fun messagePinReadsTheFullMessageInsteadOfTheLoadedHistoryProjection() = runTest {
        val fixture = Fixture(backgroundScope)
        val source = fixture.add("source", "project-a")
        fixture.open(source); runCurrent()
        val text = "  full text beyond a preview\r\nשלום 😀  "
        val message = Conversation.Message(Conversation.Message.Id("full-message"), source.id,
            role = Conversation.Message.Role.USER, content = listOf(Conversation.Message.ContentItem.UserMessage(text)),
            createdAt = Instant.fromEpochSeconds(0))
        fixture.fullMessages[message.id.value] = message
        val tab = fixture.app.tabState.value.tabs.single()
        assertTrue(tab.allMessages.value.isEmpty())
        assertEquals(text, tab.loadPinMessageText(message.id))
        assertEquals(listOf(source.id.value to message.id.value), fixture.messageLoads)
    }

    @Test
    fun messagePinRejectsAFullMessageFromAnotherConversation() = runTest {
        val fixture = Fixture(backgroundScope)
        val source = fixture.add("source", "project-a")
        fixture.open(source); runCurrent()
        val id = Conversation.Message.Id("wrong-owner")
        fixture.fullMessages[id.value] = Conversation.Message(id, Conversation.Id("other"), role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage("PRIVATE_OTHER_TEXT")), createdAt = Instant.fromEpochSeconds(0))
        val failure = assertFailsWith<IllegalArgumentException> { fixture.app.tabState.value.tabs.single().loadPinMessageText(id) }
        assertTrue(!failure.message.orEmpty().contains("PRIVATE_OTHER_TEXT"))
    }

    @Test
    fun messageSelectionStateIsIsolatedAndRestoredAcrossConversationTabs() = runTest {
        val fixture = Fixture(backgroundScope)
        val first = fixture.add("first", "project-a")
        val second = fixture.add("second", "project-a")
        val firstMessages = (1..4).map { fixture.message(first, "first-$it", it.toLong()) }
        val secondMessages = (1..2).map { fixture.message(second, "second-$it", it.toLong()) }
        fixture.historyMessages[first.id] = firstMessages
        fixture.historyMessages[second.id] = secondMessages
        fixture.historySelectionIds[first.id to ConversationMessageSelection.THINKING] = listOf(firstMessages.last().id)

        fixture.open(first)
        fixture.open(second)
        runCurrent()
        val firstTab = fixture.app.tabState.value.tabs[0]
        val secondTab = fixture.app.tabState.value.tabs[1]
        assertEquals(firstMessages.map { it.id }, firstTab.allMessages.value.map { it.id })
        assertEquals(secondMessages.map { it.id }, secondTab.allMessages.value.map { it.id })

        fixture.app.selectTab(0)
        runCurrent()
        firstTab.toggleMessageSelectionRange(firstMessages.first().id, isShiftPressed = false)
        firstTab.toggleMessageSelectionRange(firstMessages[2].id, isShiftPressed = true)
        firstTab.toggleHistorySelection(ConversationMessageSelection.THINKING)
        runCurrent()
        val expectedFirstIds = firstMessages.map { it.id }.toSet()
        assertEquals(expectedFirstIds, firstTab.uiState.value.selectedMessageIds)
        assertEquals(firstMessages[2].id, firstTab.uiState.value.lastToggledMessageId)
        assertEquals(true, firstTab.uiState.value.lastToggleAction)
        assertEquals(setOf(ConversationMessageSelection.THINKING), firstTab.selectedHistoryKinds.value)

        fixture.app.selectTab(1)
        runCurrent()
        assertEquals(secondTab, fixture.app.tabState.value.currentTab)
        assertTrue(secondTab.uiState.value.selectedMessageIds.isEmpty())
        assertEquals(null, secondTab.uiState.value.lastToggledMessageId)
        assertEquals(null, secondTab.uiState.value.lastToggleAction)
        assertTrue(secondTab.selectedHistoryKinds.value.isEmpty())
        secondTab.toggleMessageSelectionRange(secondMessages.first().id, isShiftPressed = false)

        assertEquals(expectedFirstIds, firstTab.uiState.value.selectedMessageIds)
        assertEquals(firstMessages[2].id, firstTab.uiState.value.lastToggledMessageId)
        assertEquals(true, firstTab.uiState.value.lastToggleAction)
        assertEquals(setOf(ConversationMessageSelection.THINKING), firstTab.selectedHistoryKinds.value)

        fixture.app.selectTab(0)
        runCurrent()
        assertEquals(firstTab, fixture.app.tabState.value.currentTab)
        assertEquals(expectedFirstIds, firstTab.uiState.value.selectedMessageIds)
        assertEquals(firstMessages[2].id, firstTab.uiState.value.lastToggledMessageId)
        assertEquals(true, firstTab.uiState.value.lastToggleAction)
        assertEquals(setOf(ConversationMessageSelection.THINKING), firstTab.selectedHistoryKinds.value)
        assertEquals(setOf(secondMessages.first().id), secondTab.uiState.value.selectedMessageIds)
    }

    @Test
    fun fullHistoryCompactionSendsExplicitScopeWithoutMessageIds() = runTest {
        val fixture = Fixture(backgroundScope)
        val conversation = fixture.add("full-compact", "project-a")
        val messages = (1..3).map { fixture.message(conversation, "message-$it", it.toLong()) }
        fixture.historyMessages[conversation.id] = messages
        fixture.historySelectionIds[conversation.id to ConversationMessageSelection.ALL] = messages.map { it.id }
        fixture.open(conversation)
        runCurrent()
        val tab = fixture.app.tabState.value.tabs.single()

        tab.toggleHistorySelection(ConversationMessageSelection.ALL)
        runCurrent()
        tab.compactSelectedMessages()

        assertEquals(
            listOf(CompactCall(conversation.id, emptyList(), true, SquashType.COMPACT)),
            fixture.compactCalls,
        )
    }

    private data class CompactCall(
        val conversationId: Conversation.Id,
        val messageIds: List<Conversation.Message.Id>,
        val fullSelection: Boolean,
        val strategy: SquashType,
    )

    @OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
    private class DesktopTabShortcutScene(initialTabs: AppTabsState, scope: CoroutineScope) : AutoCloseable {
        private var tabs by mutableStateOf(initialTabs)
        private val shortcuts = DesktopWindowShortcuts(KeyboardShortcutModifier.CONTROL)
        private val switcher = checkNotNull(shortcuts.tabSwitcher)
        private val rootFocus = FocusRequester()
        private val childFocus = FocusRequester()
        private val scene = ImageComposeScene(width = 640, height = 480)
        private var frameTime = 0L
        var mainHasFocus = false
            private set
        val layers: Int get() = scene.semanticsOwners.size
        val highlighted: Conversation.Id? get() = switcher.selection(tabs)?.highlighted
        val current: Conversation.Id? get() = tabs.currentTab?.conversationId

        init {
            val focused = FocusedKeyboardShortcuts(
                KeyboardShortcutSettings(), false, true, UnifiedGestureDetector(NoOpPttEventHandler, scope), {},
            )
            val idle = ConversationActivityPresentation(
                ConversationIndicatorState(ConversationActivity.READY, ConversationPressure.NORMAL, false, false, emptySet()),
                "Ready", false, null,
            )
            val activities = initialTabs.tabs.associate { it.conversationId to idle }
            shortcuts.attach(focused = { focused }, switcher = { event ->
                switcher.handleKey(event.key, event.type, event.keyboardShortcutModifiers(), tabs,
                    enabled = true, reserved = emptySet(), select = ::select)
            }, reportUserInteraction = {})
            scene.setContent {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().onPreviewKeyEvent(shortcuts::onMainPreviewKey)
                        .focusRequester(rootFocus).onFocusChanged { mainHasFocus = it.hasFocus }.focusTarget()) {
                        if (tabs.currentTab == null) {
                            Box(Modifier.size(48.dp).focusRequester(childFocus).focusable())
                        }
                    }
                    LaunchedEffect(Unit) {
                        check((if (tabs.currentTab == null) childFocus else rootFocus).requestFocus())
                    }
                    switcher.selection(tabs)?.let { selection ->
                        ConversationTabSwitcherDialog(selection, emptyMap(), activities,
                            onSelect = { switcher.choose(it, tabs, ::select) }, onCancel = switcher::cancel,
                            onPreviewKey = null)
                    }
                }
            }
        }

        private fun select(id: Conversation.Id, previous: Conversation.Id?) {
            check(current == previous)
            val index = tabs.tabs.indexOfFirst { it.conversationId == id }
            check(index >= 0)
            tabs = tabs.copy(currentTabIndex = index)
        }

        fun draw(frames: Int = 1) = repeat(frames) { scene.render(++frameTime * 16_000_000).close() }

        fun pressTab() {
            val consumed = key(Key.Tab, KeyEventType.KeyDown)
            assertTrue(highlighted != null, "A fresh Ctrl+Tab must open the switcher")
            assertTrue(consumed)
            assertTrue(key(Key.Tab, KeyEventType.KeyUp))
        }

        fun key(key: Key, type: KeyEventType, control: Boolean = true): Boolean {
            val event = KeyEvent(key, type, isCtrlPressed = control)
            val afterDispatch = mutableListOf<() -> Unit>()
            // Model the Window preview, then let the real Compose scene choose the focused layer.
            val consumed = shortcuts.onWindowPreviewKey(event) { afterDispatch += it } || scene.sendKeyEvent(event)
            afterDispatch.forEach { it() }
            return consumed
        }

        override fun close() = scene.close()
    }

    private class Fixture(scope: CoroutineScope) {
        private val records = mutableMapOf<String, Conversation>()
        private val projects = mutableMapOf<Project.Id, MutableStateFlow<List<Conversation>>>()
        private val projectAgents = mutableMapOf<Project.Id, MutableStateFlow<List<AgentDefinition>>>()
        private val agentObserverGates = mutableMapOf<Project.Id, CompletableDeferred<Unit>>()
        private val failingConversationObservers = mutableSetOf<Project.Id>()
        private val failingAgentObservers = mutableSetOf<Project.Id>()
        val activeObservers = mutableMapOf<Project.Id, Int>()
        val startedObservers = mutableMapOf<Project.Id, Int>()
        val activeAgentObservers = mutableMapOf<Project.Id, Int>()
        val startedAgentObservers = mutableMapOf<Project.Id, Int>()
        private val settings = TestSettingsService()
        val copiedSources = mutableListOf<Conversation.Id>()
        val copiedParticipants = mutableListOf<Set<Conversation.Participant>>()
        val closedTabs = mutableListOf<Conversation.Id>()
        val movedTabs = mutableListOf<Pair<Conversation.Id, Int>>()
        var nextMovedLayout: ConversationTabLayout? = null
        var moveResponseGate: CompletableDeferred<ConversationTabLayout>? = null
        val fullMessages = mutableMapOf<String, Conversation.Message>()
        val historyMessages = mutableMapOf<Conversation.Id, List<Conversation.Message>>()
        val historySelectionIds = mutableMapOf<Pair<Conversation.Id, ConversationMessageSelection>, List<Conversation.Message.Id>>()
        val messageLoads = mutableListOf<Pair<String, String>>()
        val compactCalls = mutableListOf<CompactCall>()
        var failCopy = false
        val defaultAgent = AgentDefinition(id = AgentDefinition.Id("current-default"), name = "Default", prompts = emptyList(),
            runtimeSelection = com.gromozeka.domain.model.ai.AiRuntimeSelection(com.gromozeka.domain.model.ai.AiModelConfiguration.Id("test-model")),
            type = AgentDefinition.Type.Global, createdAt = Instant.fromEpochSeconds(0), updatedAt = Instant.fromEpochSeconds(0))
        private val conversationService: ConversationDomainService = stub { name, args ->
            when {
                name.startsWith("findById") -> records[args.first().toString()]
                name.startsWith("createWithCopiedPins") -> {
                    if (failCopy) throw ConversationPinOperationFailedException()
                    val project = Project.Id(args[0].toString())
                    @Suppress("UNCHECKED_CAST") val participants = args[1] as Set<Conversation.Participant>
                    val source = Conversation.Id(args[2].toString())
                    copiedSources += source; copiedParticipants += participants
                    val created = add("restart-${copiedSources.size}", project.value).copy(participants = participants)
                    records[created.id.value] = created
                    projects.getValue(project).value = records.values.filter { it.projectId == project }
                    created
                }
                name.startsWith("observeByProject") -> {
                    val projectId = Project.Id(args.first().toString())
                    flow {
                        activeObservers[projectId] = activeObservers.getOrDefault(projectId, 0) + 1
                        startedObservers[projectId] = startedObservers.getOrDefault(projectId, 0) + 1
                        try {
                            emitAll(projects.getValue(projectId).map { conversations ->
                                if (failingConversationObservers.remove(projectId)) {
                                    error("Synthetic conversation observation failure")
                                }
                                conversations
                            })
                        } finally {
                            activeObservers[projectId] = activeObservers.getValue(projectId) - 1
                        }
                    }
                }
                name.startsWith("updateDisplayName") -> {
                    val id = args.first().toString()
                    records.getValue(id).copy(displayName = args[1] as String).also { records[id] = it }
                }
                else -> error(name)
            }
        }
        val app = AppViewModel(
            currentUserAuthor = Conversation.Message.Author.User(User.Id("user"), "User"),
            agentService = stub { name, args ->
                when {
                    name.startsWith("observeByProject") -> {
                        val projectId = Project.Id(args.first().toString())
                        flow {
                            activeAgentObservers[projectId] = activeAgentObservers.getOrDefault(projectId, 0) + 1
                            startedAgentObservers[projectId] = startedAgentObservers.getOrDefault(projectId, 0) + 1
                            try {
                                agentObserverGates.remove(projectId)?.await()
                                emitAll(projectAgents.getOrPut(projectId) {
                                    MutableStateFlow(listOf(defaultAgent))
                                }.map { agents ->
                                    if (failingAgentObservers.remove(projectId)) {
                                        error("Synthetic agent observation failure")
                                    }
                                    agents
                                })
                            } finally {
                                activeAgentObservers[projectId] = activeAgentObservers.getValue(projectId) - 1
                            }
                        }
                    }
                    name.startsWith("findByProject") -> emptyList<AgentDefinition>()
                    else -> error(name)
                }
            },
            conversationRuntimeService = stub { name, _ ->
                if (name.startsWith("observe")) emptyFlow<Nothing>() else error(name)
            },
            conversationService = conversationService,
            conversationHistoryService = stub { name, args ->
                when {
                    name.startsWith("loadPage") -> {
                        val conversationId = Conversation.Id(args[0].toString())
                        ConversationHistoryPage(records.getValue(conversationId.value).currentThread,
                            historyMessages[conversationId].orEmpty().mapIndexed { index, message ->
                                ConversationHistoryMessage(index, message)
                            })
                    }
                    name.startsWith("selectMessageIds") -> {
                        val conversationId = Conversation.Id(args[0].toString())
                        @Suppress("UNCHECKED_CAST") val selection = args[1] as ConversationMessageSelection
                        historySelectionIds[conversationId to selection].orEmpty()
                    }
                    name.startsWith("loadMessage") -> {
                        messageLoads += args[0].toString() to args[1].toString()
                        fullMessages.getValue(args[1].toString())
                    }
                    name.startsWith("compactMessages") -> {
                        @Suppress("UNCHECKED_CAST")
                        val messageIds = args[1] as List<Conversation.Message.Id>
                        compactCalls += CompactCall(
                            conversationId = Conversation.Id(args[0].toString()),
                            messageIds = messageIds,
                            fullSelection = args[2] as Boolean,
                            strategy = args[3] as SquashType,
                        )
                        records.getValue(args[0].toString())
                    }
                    else -> error("Unexpected history method: $name")
                }
            },
            settingsService = settings,
            scope = scope,
            attachmentAcquisitionController = NoOpAttachmentAcquisitionController,
            artifactTransferService = stub(),
            defaultAgentProvider = stub { name, _ -> if (name.startsWith("getDefault")) defaultAgent else error(name) },
            tokenStatsService = stub { name, _ -> if (name.startsWith("getTokenStats")) null else error(name) },
            conversationTabLayoutService = object : ConversationTabLayoutService {
                override suspend fun snapshot(): ConversationTabLayout = ConversationTabLayout()

                override suspend fun open(conversationId: Conversation.Id): ConversationTabLayout =
                    ConversationTabLayout()

                override suspend fun close(conversationId: Conversation.Id): ConversationTabLayout =
                    ConversationTabLayout().also { closedTabs += conversationId }

                override suspend fun move(
                    conversationId: Conversation.Id,
                    targetIndex: Int,
                ): ConversationTabLayout {
                    movedTabs += conversationId to targetIndex
                    return moveResponseGate?.await() ?: requireNotNull(nextMovedLayout)
                }

                override fun observe(): Flow<ConversationTabLayout> = emptyFlow()
            },
            conversationUnreadStateService = stub { name, _ ->
                if (name.startsWith("observe")) emptyFlow<Nothing>() else error(name)
            },
            messageInputClientPlatform = MessageInputContext.ClientPlatform.DESKTOP,
            turnCompletionNotificationService = TurnCompletionNotificationService(settings, NoOpTurnCompletionNotificationSink),
            currentTranslation = { Translation.builtIn.getValue("en") },
        )

        fun add(id: String, project: String): Conversation = Conversation(
            id = Conversation.Id(id),
            projectId = Project.Id(project),
            displayName = "Original $id",
            participants = setOf(Conversation.Participant.User(User.Id("user"))),
            currentThread = Conversation.Thread.Id("thread-$id"),
            createdAt = Instant.fromEpochSeconds(0),
            updatedAt = Instant.fromEpochSeconds(0),
        ).also {
            records[id] = it
            projects.getOrPut(it.projectId) { MutableStateFlow(emptyList()) }.value =
                records.values.filter { record -> record.projectId == it.projectId }
        }

        suspend fun open(conversation: Conversation) = app.createTab(
            conversation.projectId, null, conversation.id, null, true, ConversationInitiator.User,
        )

        fun message(conversation: Conversation, id: String, epochSeconds: Long) = Conversation.Message(
            id = Conversation.Message.Id(id),
            conversationId = conversation.id,
            role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage(id)),
            createdAt = Instant.fromEpochSeconds(epochSeconds),
        )

        fun renameExternally(conversation: Conversation, name: String) {
            records[conversation.id.value] = conversation.copy(displayName = name)
            projects.getValue(conversation.projectId).value =
                records.values.filter { it.projectId == conversation.projectId }
        }

        fun removeExternally(conversation: Conversation) {
            records.remove(conversation.id.value)
            projects.getValue(conversation.projectId).value =
                records.values.filter { it.projectId == conversation.projectId }
        }

        fun failNextConversationObservation(projectId: Project.Id) {
            failingConversationObservers += projectId
        }

        fun failNextAgentObservation(projectId: Project.Id) {
            failingAgentObservers += projectId
        }

        fun updateAgents(projectId: Project.Id, agents: List<AgentDefinition>) {
            projectAgents.getOrPut(projectId) { MutableStateFlow(listOf(defaultAgent)) }.value = agents
        }

        fun pauseNextAgentObservation(projectId: Project.Id): CompletableDeferred<Unit> =
            CompletableDeferred<Unit>().also { agentObserverGates[projectId] = it }
    }

    private class TestSettingsService : SettingsService {
        private val state = MutableStateFlow(Settings())
        override val settingsFlow: StateFlow<Settings> = state
        override val settings get() = state.value
        override val userProfile get() = settings.userProfile
        override val userDeviceSettings get() = settings.userDeviceSettings
        override val mode = AppMode.PRODUCTION
        override val homeDirectory = "/tmp/gromozeka-conversation-sync-test"
        override fun saveSettings(settings: Settings) { state.value = settings }
        override fun saveSettings(block: Settings.() -> Settings) { saveSettings(settings.block()) }
        override fun reloadSettings() = Unit
    }

    private companion object {
        @Suppress("UNCHECKED_CAST")
        inline fun <reified T : Any> stub(
            noinline handler: (String, Array<out Any?>) -> Any? = { name, _ -> error(name) },
        ): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.singleOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "${T::class.simpleName} stub"
                else -> handler(method.name, args.orEmpty())
            }
        } as T
    }
}
