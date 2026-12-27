package com.gromozeka.presentation.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.KeyEvent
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
) = Unit
