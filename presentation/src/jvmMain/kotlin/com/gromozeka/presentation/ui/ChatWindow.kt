package com.gromozeka.presentation.ui

import androidx.compose.desktop.ui.tooling.preview.Preview
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.gromozeka.domain.model.AppMode
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.presentation.AppComponents
import com.gromozeka.presentation.services.WindowsWindowAppearance
import com.gromozeka.presentation.services.WindowStateService
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent

@Composable
@Preview
@OptIn(ExperimentalComposeUiApi::class)
fun ApplicationScope.ChatWindow(
    appComponents: AppComponents,
    windowStateService: WindowStateService,
    onExitRequest: () -> Unit = {},
    visible: Boolean = true,
    skipLoadingScreen: Boolean = false,
) {
    val settingsService = appComponents.settingsService
    val currentSettings by settingsService.settingsFlow.collectAsState()
    val currentTheme by appComponents.themeService.currentTheme.collectAsState()
    val windowSettings = (currentSettings.userDeviceSettings as? UserDeviceSettings.Desktop)?.windowSettings
        ?: UserDeviceSettings.DesktopWindowSettings()
    val savedWindowState = remember { windowStateService.loadWindowState() }
    val tabSwitcher = remember(appComponents) { desktopConversationTabModifier?.let(::ConversationTabSwitcher) }

    LaunchedEffect(visible) {
        if (!visible) {
            tabSwitcher?.reset()
            appComponents.turnCompletionNotificationService.reportWindowFocus(false)
        }
    }
    val windowState = rememberWindowState(
        position = if (savedWindowState.x != -1 && savedWindowState.y != -1) {
            WindowPosition(savedWindowState.x.dp, savedWindowState.y.dp)
        } else {
            WindowPosition.PlatformDefault
        },
        size = DpSize(
            savedWindowState.width.dp,
            savedWindowState.height.dp
        )
    )

    Window(
        state = windowState,
        visible = visible,
        // The window also sees the gesture when no child (such as the composer) has focus.
        onPreviewKeyEvent = { event -> visible && tabSwitcher?.windowPreview?.invoke(event) == true },
        alwaysOnTop = windowSettings.alwaysOnTop,
        onCloseRequest = {
            windowStateService.saveWindowState(
                UiWindowState(
                    x = windowState.position.x.value.toInt(),
                    y = windowState.position.y.value.toInt(),
                    width = windowState.size.width.value.toInt(),
                    height = windowState.size.height.value.toInt(),
                    isMaximized = windowState.placement == WindowPlacement.Maximized
                )
            )
            onExitRequest()
        },
        title = buildString {
            append("Gromozeka")
            if (windowSettings.alwaysOnTop) {
                append(" [Always on Top]")
            }
            if (settingsService.mode == AppMode.DEV) {
                append(" [DEV]")
            }
            if (settingsService.mode == AppMode.TEST) {
                append(" [TEST]")
            }
        },
        icon = painterResource("logos/logo-256x256.png")
    ) {
        DisposableEffect(window, tabSwitcher) {
            val focusListener = object : WindowAdapter() {
                override fun windowLostFocus(event: WindowEvent) { tabSwitcher?.reset() }
            }
            window.addWindowFocusListener(focusListener)
            onDispose { window.removeWindowFocusListener(focusListener) }
        }
        LaunchedEffect(window, currentTheme) {
            WindowsWindowAppearance.apply(
                window = window,
                background = currentTheme.background,
                foreground = currentTheme.onBackground,
            )
        }
        LaunchedEffect(visible) {
            if (visible) {
                window.toFront()
                window.requestFocus()
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize(),
        ) {
            CompositionLocalProvider(LocalConversationTabSwitcher provides tabSwitcher) {
                GromozekaApp(appComponents = appComponents, skipLoadingScreen = skipLoadingScreen)
            }
        }
    }
}
