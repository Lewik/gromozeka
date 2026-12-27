package com.gromozeka.presentation.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import com.gromozeka.domain.model.KeyboardShortcutAction
import com.gromozeka.domain.model.KeyboardShortcutKey
import com.gromozeka.domain.model.KeyboardShortcutModifier
import com.gromozeka.domain.model.KeyboardShortcutScope
import com.gromozeka.domain.model.KeyboardShortcutSettings
import com.gromozeka.presentation.services.PTTEvent
import com.gromozeka.presentation.services.PttEventHandler
import com.gromozeka.presentation.services.UnifiedGestureDetector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class DesktopWindowShortcutsTest {
    @Test
    fun firstEscapeActsOnReleaseAndSecondEscapeInterruptsWithoutAMicrophone() = runTest {
        val window = Fixture(this)
        assertTrue(window.escapeDown())
        advanceTimeBy(35)
        assertTrue(window.escapeDown()) // Autorepeat is not another tap.
        runCurrent()
        assertEquals(emptyList(), window.ptt.events)
        assertTrue(window.escapeUp())
        runCurrent()
        assertEquals(listOf(PTTEvent.SINGLE_CLICK), window.ptt.events)

        advanceTimeBy(70)
        assertTrue(window.escapeDown())
        advanceTimeBy(20)
        assertTrue(window.escapeUp())
        runCurrent()
        assertEquals(listOf(PTTEvent.SINGLE_CLICK, PTTEvent.DOUBLE_CLICK), window.ptt.events)
    }

    @Test
    fun holdingTheEscapeThatDismissedADialogDoesNotStartPttAfterItCloses() = runTest {
        val window = Fixture(this)
        assertFalse(window.escapeDown(mainLayer = false))
        advanceTimeBy(160)
        assertFalse(window.escapeDown())
        assertFalse(window.escapeUp())
        runCurrent()
        assertEquals(emptyList(), window.ptt.events)

        assertTrue(window.escapeDown())
        assertTrue(window.escapeUp())
        runCurrent()
        assertEquals(listOf(PTTEvent.SINGLE_CLICK), window.ptt.events)
    }

    @Test
    fun releasesAHoldOnlyInTheMainLayerAndCancelsOnDialogHandoffOrBlur() = runTest {
        val window = Fixture(this, canRecord = true)
        assertTrue(window.escapeDown())
        advanceTimeBy(160)
        assertTrue(window.escapeUp())
        runCurrent()
        assertEquals(1, window.ptt.releases)
        assertEquals(0, window.ptt.cancels)

        assertTrue(window.escapeDown())
        advanceTimeBy(160)
        assertFalse(window.escapeUp(mainLayer = false, flush = false))
        assertTrue(window.escapeDown()) // Can arrive before the deferred cleanup gets an EDT turn.
        runCurrent()
        assertEquals(1, window.ptt.releases)
        assertEquals(1, window.ptt.cancels)
        advanceTimeBy(160)
        window.shortcuts.reset()
        assertFalse(window.escapeUp())
        runCurrent()
        assertEquals(1, window.ptt.releases)
        assertEquals(2, window.ptt.cancels)
        assertEquals(List(3) { PTTEvent.SINGLE_PUSH }, window.ptt.events)

        assertTrue(window.escapeDown())
        assertTrue(window.escapeUp())
        runCurrent()
        assertEquals(PTTEvent.SINGLE_CLICK, window.ptt.events.last())
    }

    @Test
    fun repeatAndReleaseKeepTheOriginalBindingAndConsumePolicy() = runTest {
        val window = Fixture(this)
        assertFalse(window.key(Key.F8, KeyEventType.KeyDown, control = true))
        assertFalse(window.key(Key.F8, KeyEventType.KeyDown)) // Control was released before F8.
        assertFalse(window.key(Key.F8, KeyEventType.KeyUp))
        assertEquals(listOf(KeyboardShortcutAction.NEW_CONVERSATION), window.actions)

        assertTrue(window.key(Key.F8, KeyEventType.KeyDown))
        assertTrue(window.key(Key.F8, KeyEventType.KeyUp))
        assertFalse(window.key(Key.F9, KeyEventType.KeyDown)) // Native GLOBAL, not a window shortcut.
        assertFalse(window.key(Key.F9, KeyEventType.KeyUp))
        assertEquals(listOf(KeyboardShortcutAction.NEW_CONVERSATION, KeyboardShortcutAction.FIX_CLIPBOARD_TEXT), window.actions)
    }

    private class Fixture(scope: TestScope, canRecord: Boolean = false) {
        val ptt = RecordingPtt(canRecord)
        val actions = mutableListOf<KeyboardShortcutAction>()
        private val afterDispatch = mutableListOf<() -> Unit>()
        val shortcuts = DesktopWindowShortcuts(tabModifier = null)
        private val focused = FocusedKeyboardShortcuts(
            settings = KeyboardShortcutSettings(bindings = KeyboardShortcutSettings.defaultBindings().map {
                when (it.action) {
                    KeyboardShortcutAction.PUSH_TO_TALK -> it.copy(enabled = true)
                    KeyboardShortcutAction.NEW_CONVERSATION -> it.copy(
                        key = KeyboardShortcutKey.F8, modifiers = setOf(KeyboardShortcutModifier.CONTROL), consumeEvent = false,
                    )
                    KeyboardShortcutAction.FIX_CLIPBOARD_TEXT -> it.copy(key = KeyboardShortcutKey.F8, modifiers = emptySet())
                    KeyboardShortcutAction.TRANSLATE_CLIPBOARD_TEXT -> it.copy(
                        scope = KeyboardShortcutScope.GLOBAL, key = KeyboardShortcutKey.F9, modifiers = emptySet(),
                    )
                    else -> it
                }
            }),
            globalShortcutsAreLocal = false,
            enabled = true,
            pttGestureDetector = UnifiedGestureDetector(ptt, scope.backgroundScope) { scope.testScheduler.currentTime },
            onActivate = { actions += it },
        )

        init {
            shortcuts.attach(focused = { focused }, switcher = { false }, reportUserInteraction = {})
        }

        fun escapeDown(mainLayer: Boolean = true): Boolean = key(Key.Escape, KeyEventType.KeyDown, mainLayer = mainLayer)

        fun escapeUp(mainLayer: Boolean = true, flush: Boolean = true): Boolean =
            key(Key.Escape, KeyEventType.KeyUp, mainLayer = mainLayer, flush = flush)

        fun key(key: Key, type: KeyEventType, mainLayer: Boolean = true, control: Boolean = false, flush: Boolean = true): Boolean {
            val event = KeyEvent(key, type, isCtrlPressed = control)
            val handled = shortcuts.onWindowPreviewKey(event) { afterDispatch += it } ||
                (mainLayer && shortcuts.onMainPreviewKey(event))
            if (flush) {
                afterDispatch.toList().forEach { it() }
                afterDispatch.clear()
            }
            return handled
        }
    }

    private class RecordingPtt(override val canRecord: Boolean) : PttEventHandler {
        val events = mutableListOf<PTTEvent>()
        var releases = 0
        var cancels = 0
        override fun initialize() = Unit
        override suspend fun handlePTTEvent(event: PTTEvent) { events += event }
        override suspend fun handlePTTRelease() { releases++ }
        override suspend fun handlePTTCancel() { cancels++ }
    }
}
