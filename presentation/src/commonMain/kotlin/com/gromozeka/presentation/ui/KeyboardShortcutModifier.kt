package com.gromozeka.presentation.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalWindowInfo
import com.gromozeka.domain.model.KeyboardShortcutAction
import com.gromozeka.domain.model.KeyboardShortcutActivation
import com.gromozeka.domain.model.KeyboardShortcutBinding
import com.gromozeka.domain.model.KeyboardShortcutKey
import com.gromozeka.domain.model.KeyboardShortcutModifier
import com.gromozeka.domain.model.KeyboardShortcutScope
import com.gromozeka.domain.model.KeyboardShortcutSettings
import com.gromozeka.domain.model.KeyboardShortcutValidationSeverity
import com.gromozeka.domain.model.KeyboardShortcutValidator
import com.gromozeka.presentation.services.UnifiedGestureDetector

private data class PressedShortcut(val binding: KeyboardShortcutBinding, val captured: Boolean) {
    val consumesEvent: Boolean get() = captured || binding.consumeEvent
}

/** Returns null for an unmatched event, or whether the matched shortcut consumes it. */
@Composable
internal fun rememberFocusedKeyboardShortcutHandler(
    settings: KeyboardShortcutSettings,
    globalShortcutsAreLocal: Boolean,
    enabled: Boolean,
    pttGestureDetector: UnifiedGestureDetector,
    onActivate: (KeyboardShortcutAction) -> Unit,
    capturePress: () -> Boolean = { false },
): (KeyEvent) -> Boolean? {
    val normalized = remember(settings) { settings.normalized() }
    val invalidActions = remember(normalized) {
        KeyboardShortcutValidator.validate(normalized)
            .filter { it.severity == KeyboardShortcutValidationSeverity.ERROR }
            .mapTo(mutableSetOf()) { it.action }
    }
    val pressedActions = remember { mutableMapOf<KeyboardShortcutKey, PressedShortcut>() }
    var capturedTextKey by remember { mutableStateOf<KeyboardShortcutKey?>(null) }

    fun handlePress(key: KeyboardShortcutKey, modifiers: Set<KeyboardShortcutModifier>): Boolean? {
        if (!enabled) return null
        if (pressedActions[key]?.captured == true) return true
        val binding = normalized.bindings.firstOrNull { candidate ->
            candidate.enabled &&
                (candidate.scope == KeyboardShortcutScope.FOCUSED || globalShortcutsAreLocal) &&
                candidate.action != KeyboardShortcutAction.EDIT_LAST_USER_MESSAGE &&
                candidate.action !in invalidActions &&
                candidate.key == key && candidate.modifiers == modifiers
        } ?: return null
        val pressed = PressedShortcut(binding, captured = capturePress())
        if (pressedActions.put(key, pressed) == null) {
            when (binding.action.activation) {
                KeyboardShortcutActivation.HOLD -> pttGestureDetector.onGestureDown()
                KeyboardShortcutActivation.ACTIVATE -> onActivate(binding.action)
            }
        }
        return pressed.consumesEvent
    }

    fun handleRelease(key: KeyboardShortcutKey): Boolean? {
        if (capturedTextKey == key) capturedTextKey = null
        val released = pressedActions.remove(key) ?: return null
        if (released.binding.action.activation == KeyboardShortcutActivation.HOLD) {
            pttGestureDetector.onGestureUp()
        }
        return released.consumesEvent
    }

    fun reset() {
        if (pressedActions.values.any { it.binding.action == KeyboardShortcutAction.PUSH_TO_TALK }) {
            pttGestureDetector.cancelGesture()
        }
        pressedActions.clear()
        capturedTextKey = null
    }

    ObservePlatformShortcutEvents(
        observePresses = globalShortcutsAreLocal,
        onPress = ::handlePress,
        onRelease = { handleRelease(it) },
        onFocusLost = ::reset,
    )
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) { if (!windowFocused) reset() }
    DisposableEffect(normalized, enabled) { onDispose { reset() } }

    return handle@{ event ->
        if (!enabled) return@handle null
        val key = event.toKeyboardShortcutKey()
        when (event.type) {
            KeyEventType.KeyDown -> {
                val handled = key?.let { handlePress(it, event.keyboardShortcutModifiers()) }
                capturedTextKey = key?.takeIf { pressedActions[it]?.captured == true }
                handled
            }
            KeyEventType.KeyUp -> key?.let(::handleRelease)
            // Desktop may send the captured press's text in a separate event.
            KeyEventType.Unknown -> true.takeIf { capturedTextKey != null }
            else -> null
        }
    }
}

fun KeyEvent.matches(binding: KeyboardShortcutBinding): Boolean =
    toKeyboardShortcutKey() == binding.key && keyboardShortcutModifiers() == binding.modifiers

fun KeyEvent.toKeyboardShortcutKey(): KeyboardShortcutKey? =
    key.toKeyboardShortcutKey() ?: platformKeyboardShortcutKey()

internal expect fun KeyEvent.platformKeyboardShortcutKey(): KeyboardShortcutKey?

fun KeyEvent.keyboardShortcutModifiers(): Set<KeyboardShortcutModifier> = buildSet {
    if (isCtrlPressed) add(KeyboardShortcutModifier.CONTROL)
    if (isAltPressed) add(KeyboardShortcutModifier.ALT)
    if (isShiftPressed) add(KeyboardShortcutModifier.SHIFT)
    if (isMetaPressed) add(KeyboardShortcutModifier.META)
}

fun Key.toKeyboardShortcutKey(): KeyboardShortcutKey? = when (this) {
    Key.A -> KeyboardShortcutKey.A
    Key.B -> KeyboardShortcutKey.B
    Key.C -> KeyboardShortcutKey.C
    Key.D -> KeyboardShortcutKey.D
    Key.E -> KeyboardShortcutKey.E
    Key.F -> KeyboardShortcutKey.F
    Key.G -> KeyboardShortcutKey.G
    Key.H -> KeyboardShortcutKey.H
    Key.I -> KeyboardShortcutKey.I
    Key.J -> KeyboardShortcutKey.J
    Key.K -> KeyboardShortcutKey.K
    Key.L -> KeyboardShortcutKey.L
    Key.M -> KeyboardShortcutKey.M
    Key.N -> KeyboardShortcutKey.N
    Key.O -> KeyboardShortcutKey.O
    Key.P -> KeyboardShortcutKey.P
    Key.Q -> KeyboardShortcutKey.Q
    Key.R -> KeyboardShortcutKey.R
    Key.S -> KeyboardShortcutKey.S
    Key.T -> KeyboardShortcutKey.T
    Key.U -> KeyboardShortcutKey.U
    Key.V -> KeyboardShortcutKey.V
    Key.W -> KeyboardShortcutKey.W
    Key.X -> KeyboardShortcutKey.X
    Key.Y -> KeyboardShortcutKey.Y
    Key.Z -> KeyboardShortcutKey.Z
    Key.Zero -> KeyboardShortcutKey.DIGIT_0
    Key.One -> KeyboardShortcutKey.DIGIT_1
    Key.Two -> KeyboardShortcutKey.DIGIT_2
    Key.Three -> KeyboardShortcutKey.DIGIT_3
    Key.Four -> KeyboardShortcutKey.DIGIT_4
    Key.Five -> KeyboardShortcutKey.DIGIT_5
    Key.Six -> KeyboardShortcutKey.DIGIT_6
    Key.Seven -> KeyboardShortcutKey.DIGIT_7
    Key.Eight -> KeyboardShortcutKey.DIGIT_8
    Key.Nine -> KeyboardShortcutKey.DIGIT_9
    Key.F1 -> KeyboardShortcutKey.F1
    Key.F2 -> KeyboardShortcutKey.F2
    Key.F3 -> KeyboardShortcutKey.F3
    Key.F4 -> KeyboardShortcutKey.F4
    Key.F5 -> KeyboardShortcutKey.F5
    Key.F6 -> KeyboardShortcutKey.F6
    Key.F7 -> KeyboardShortcutKey.F7
    Key.F8 -> KeyboardShortcutKey.F8
    Key.F9 -> KeyboardShortcutKey.F9
    Key.F10 -> KeyboardShortcutKey.F10
    Key.F11 -> KeyboardShortcutKey.F11
    Key.F12 -> KeyboardShortcutKey.F12
    Key.Escape -> KeyboardShortcutKey.ESCAPE
    Key.Spacebar -> KeyboardShortcutKey.SPACE
    Key.Enter, Key.NumPadEnter -> KeyboardShortcutKey.ENTER
    Key.Tab -> KeyboardShortcutKey.TAB
    Key.Backspace -> KeyboardShortcutKey.BACKSPACE
    Key.Delete -> KeyboardShortcutKey.DELETE
    Key.DirectionUp -> KeyboardShortcutKey.ARROW_UP
    Key.DirectionDown -> KeyboardShortcutKey.ARROW_DOWN
    Key.DirectionLeft -> KeyboardShortcutKey.ARROW_LEFT
    Key.DirectionRight -> KeyboardShortcutKey.ARROW_RIGHT
    Key.MoveHome -> KeyboardShortcutKey.HOME
    Key.MoveEnd -> KeyboardShortcutKey.END
    Key.PageUp -> KeyboardShortcutKey.PAGE_UP
    Key.PageDown -> KeyboardShortcutKey.PAGE_DOWN
    else -> null
}

@Composable
internal expect fun ObservePlatformShortcutEvents(
    observePresses: Boolean,
    onPress: (KeyboardShortcutKey, Set<KeyboardShortcutModifier>) -> Boolean?,
    onRelease: (KeyboardShortcutKey) -> Unit,
    onFocusLost: () -> Unit,
)
