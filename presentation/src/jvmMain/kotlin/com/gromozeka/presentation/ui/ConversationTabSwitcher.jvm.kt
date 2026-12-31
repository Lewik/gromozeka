package com.gromozeka.presentation.ui

import androidx.compose.ui.window.DialogProperties

internal actual val conversationTabSwitcherDialogProperties: DialogProperties = DialogProperties(
    dismissOnBackPress = false,
    usePlatformDefaultWidth = false,
    animateTransition = false,
)
