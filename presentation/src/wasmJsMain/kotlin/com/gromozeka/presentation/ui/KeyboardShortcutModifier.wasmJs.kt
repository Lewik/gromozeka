package com.gromozeka.presentation.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.key.KeyEvent
import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import com.gromozeka.domain.model.KeyboardShortcutKey
import com.gromozeka.domain.model.KeyboardShortcutModifier

internal actual val desktopConversationTabModifier: KeyboardShortcutModifier? get() = null

internal actual fun KeyEvent.platformKeyboardShortcutKey(): KeyboardShortcutKey? = null

@Composable
internal actual fun ObservePlatformShortcutEvents(
    observePresses: Boolean,
    onPress: (KeyboardShortcutKey, Set<KeyboardShortcutModifier>) -> Boolean?,
    onRelease: (KeyboardShortcutKey) -> Unit,
    onFocusLost: () -> Unit,
) {
    val currentPress by rememberUpdatedState(onPress)
    val currentRelease by rememberUpdatedState(onRelease)
    val currentFocusLost by rememberUpdatedState(onFocusLost)
    DisposableEffect(observePresses) {
        val pendingFrames = mutableSetOf<Int>()
        val pressListener: (Event) -> Unit = listener@{ event ->
            val keyboard = event as KeyboardEvent
            val key = keyboard.code.toShortcutKey() ?: return@listener
            val consume = currentPress(key, keyboard.shortcutModifiers()) ?: return@listener
            if (consume) {
                keyboard.preventDefault()
                keyboard.stopImmediatePropagation()
            }
        }
        val releaseListener: (Event) -> Unit = listener@{ event ->
            val key = (event as KeyboardEvent).code.toShortcutKey() ?: return@listener
            var frame = 0
            // Compose Web drops native input key-up events; wait for its queued key-down processing.
            frame = window.requestAnimationFrame {
                pendingFrames.remove(frame)
                currentRelease(key)
            }
            pendingFrames.add(frame)
        }
        val blurListener: (Event) -> Unit = { currentFocusLost() }
        if (observePresses) document.addEventListener("keydown", pressListener, true)
        document.addEventListener("keyup", releaseListener, true)
        window.addEventListener("blur", blurListener)
        onDispose {
            if (observePresses) document.removeEventListener("keydown", pressListener, true)
            document.removeEventListener("keyup", releaseListener, true)
            window.removeEventListener("blur", blurListener)
            pendingFrames.forEach(window::cancelAnimationFrame)
        }
    }
}

private fun KeyboardEvent.shortcutModifiers(): Set<KeyboardShortcutModifier> = buildSet {
    if (ctrlKey) add(KeyboardShortcutModifier.CONTROL)
    if (altKey) add(KeyboardShortcutModifier.ALT)
    if (shiftKey) add(KeyboardShortcutModifier.SHIFT)
    if (metaKey) add(KeyboardShortcutModifier.META)
}

private fun String.toShortcutKey(): KeyboardShortcutKey? {
    val name = when {
        startsWith("Key") -> removePrefix("Key")
        startsWith("Digit") -> "DIGIT_" + removePrefix("Digit")
        startsWith("Arrow") -> "ARROW_" + removePrefix("Arrow").uppercase()
        this == "NumpadEnter" -> "ENTER"
        this == "PageUp" -> "PAGE_UP"
        this == "PageDown" -> "PAGE_DOWN"
        else -> uppercase()
    }
    return KeyboardShortcutKey.entries.firstOrNull { it.name == name }
}
