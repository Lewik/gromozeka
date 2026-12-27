package com.gromozeka.presentation.ui

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import com.gromozeka.domain.model.KeyboardShortcutModifier

internal val LocalDesktopWindowShortcuts = staticCompositionLocalOf<DesktopWindowShortcuts?> { null }

internal class DesktopWindowShortcuts(tabModifier: KeyboardShortcutModifier?) {
    val tabSwitcher = tabModifier?.let(::ConversationTabSwitcher)

    private class Routes(
        val focused: () -> FocusedKeyboardShortcuts,
        val switcher: (KeyEvent) -> Boolean,
        val reportUserInteraction: () -> Unit,
    )

    private var routes: Routes? = null
    private val keysDown = mutableSetOf<Key>()
    private var repeatedKeyDown: KeyEvent? = null
    private var pendingRelease: (() -> Unit)? = null

    fun attach(
        focused: () -> FocusedKeyboardShortcuts,
        switcher: (KeyEvent) -> Boolean,
        reportUserInteraction: () -> Unit,
    ) {
        check(routes == null) { "Desktop window shortcuts are already attached" }
        routes = Routes(focused, switcher, reportUserInteraction)
    }

    fun detach() {
        reset()
        routes = null
    }

    fun reset() {
        pendingRelease = null
        repeatedKeyDown = null
        keysDown.clear()
        routes?.focused?.invoke()?.cancel()
        tabSwitcher?.reset()
    }

    fun onMainPreviewKey(event: KeyEvent): Boolean {
        val routes = routes ?: return false
        if (event.type == KeyEventType.KeyDown) routes.reportUserInteraction()
        return tabSwitcher?.isOpen != true && routes.focused().onDesktopPreviewKey(event, repeatedKeyDown == event)
    }

    fun onTabSwitcherPreviewKey(event: KeyEvent): Boolean {
        val routes = routes ?: return false
        val wasOpen = tabSwitcher?.isOpen == true
        if (!routes.switcher(event)) return false
        if (!wasOpen && tabSwitcher?.isOpen == true) routes.focused().cancel()
        if (event.type == KeyEventType.KeyDown) routes.reportUserInteraction()
        return true
    }

    fun onWindowPreviewKey(event: KeyEvent, afterDispatch: (() -> Unit) -> Unit): Boolean {
        // End the previous release before a new Down can acquire the same key.
        finishPendingRelease()
        repeatedKeyDown = null
        when (event.type) {
            KeyEventType.KeyDown -> if (!keysDown.add(event.key)) repeatedKeyDown = event
            KeyEventType.KeyUp -> {
                keysDown.remove(event.key)
                val focused = routes?.focused?.invoke()
                val key = event.toKeyboardShortcutKey()
                if (focused != null && key != null && focused.isPressed(key)) {
                    // A same-canvas Dialog can receive this Up instead of the root without blurring the window.
                    val cancel = { focused.cancel(key) }
                    pendingRelease = cancel
                    afterDispatch { if (pendingRelease === cancel) finishPendingRelease() }
                }
            }
        }
        // Switching must work even when the main focus path is gone or the old dialog is still closing.
        return onTabSwitcherPreviewKey(event)
    }

    private fun finishPendingRelease() {
        val release = pendingRelease
        pendingRelease = null
        release?.invoke()
    }
}
