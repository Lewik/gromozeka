package com.gromozeka.presentation.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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

@Composable
internal fun rememberFocusedKeyboardShortcuts(
    settings: KeyboardShortcutSettings,
    globalShortcutsAreLocal: Boolean,
    enabled: Boolean,
    pttGestureDetector: UnifiedGestureDetector,
    onActivate: (KeyboardShortcutAction) -> Unit,
): FocusedKeyboardShortcuts {
    val normalized = remember(settings) { settings.normalized() }
    val currentActivate = rememberUpdatedState(onActivate)
    val shortcuts = remember(normalized, globalShortcutsAreLocal, enabled, pttGestureDetector) {
        FocusedKeyboardShortcuts(normalized, globalShortcutsAreLocal, enabled, pttGestureDetector) {
            currentActivate.value(it)
        }
    }
    ObservePlatformShortcutEvents(
        observePresses = globalShortcutsAreLocal,
        onPress = shortcuts::press,
        onRelease = { shortcuts.release(it) },
        onFocusLost = shortcuts::cancel,
    )
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused, shortcuts) {
        if (!windowFocused) shortcuts.cancel()
    }
    DisposableEffect(shortcuts) {
        onDispose { shortcuts.cancel() }
    }
    return shortcuts
}

internal class FocusedKeyboardShortcuts(
    settings: KeyboardShortcutSettings,
    globalShortcutsAreLocal: Boolean,
    private val enabled: Boolean,
    private val pttGestureDetector: UnifiedGestureDetector,
    private val onActivate: (KeyboardShortcutAction) -> Unit,
) {
    private val bindings = settings.bindings.filter { candidate ->
        candidate.enabled &&
            (candidate.scope == KeyboardShortcutScope.FOCUSED || globalShortcutsAreLocal) &&
            candidate.action != KeyboardShortcutAction.EDIT_LAST_USER_MESSAGE
    }
    private val invalidActions = KeyboardShortcutValidator.validate(settings)
        .filter { it.severity == KeyboardShortcutValidationSeverity.ERROR }
        .mapTo(mutableSetOf()) { it.action }
    private val pressed = mutableMapOf<KeyboardShortcutKey, KeyboardShortcutBinding>()

    fun press(key: KeyboardShortcutKey, modifiers: Set<KeyboardShortcutModifier>): Boolean? {
        if (!enabled) return null
        val binding = bindings.firstOrNull {
            it.action !in invalidActions && it.key == key && it.modifiers == modifiers
        } ?: return null
        if (pressed.put(key, binding) == null) {
            when (binding.action.activation) {
                KeyboardShortcutActivation.HOLD -> pttGestureDetector.onGestureDown()
                KeyboardShortcutActivation.ACTIVATE -> onActivate(binding.action)
            }
        }
        return binding.consumeEvent
    }

    fun release(key: KeyboardShortcutKey): Boolean? {
        val binding = pressed.remove(key) ?: return null
        if (binding.action.activation == KeyboardShortcutActivation.HOLD) pttGestureDetector.onGestureUp()
        return binding.consumeEvent
    }

    fun cancel(key: KeyboardShortcutKey) {
        if (pressed.remove(key)?.action?.activation == KeyboardShortcutActivation.HOLD) {
            pttGestureDetector.cancelGesture()
        }
    }

    fun cancel() {
        if (pressed.values.any { it.action.activation == KeyboardShortcutActivation.HOLD }) {
            pttGestureDetector.cancelGesture()
        }
        pressed.clear()
    }

    fun isPressed(key: KeyboardShortcutKey): Boolean = key in pressed

    fun onPreviewKey(event: KeyEvent): Boolean {
        val key = event.toKeyboardShortcutKey() ?: return false
        return when (event.type) {
            KeyEventType.KeyUp -> release(key) == true
            KeyEventType.KeyDown -> press(key, event.keyboardShortcutModifiers()) == true
            else -> false
        }
    }

    fun onDesktopPreviewKey(event: KeyEvent, repeat: Boolean): Boolean {
        if (event.type == KeyEventType.KeyDown) {
            val key = event.toKeyboardShortcutKey() ?: return false
            pressed[key]?.let { return it.consumeEvent }
            if (repeat) return false
        }
        return onPreviewKey(event)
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
