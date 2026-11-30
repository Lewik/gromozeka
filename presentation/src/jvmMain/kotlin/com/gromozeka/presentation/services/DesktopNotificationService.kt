package com.gromozeka.presentation.services

import klog.KLoggers
import com.gromozeka.presentation.services.translation.data.Translation

internal interface DesktopNotificationService {
    fun show(replacementId: String, title: String, message: String)
}

internal class DesktopTurnCompletionNotificationSink(
    private val notifications: DesktopNotificationService,
    private val currentTranslation: () -> Translation,
) : TurnCompletionNotificationSink {
    override fun showTurnCompleted(conversationTitle: String) {
        notifications.show("turn-completed", conversationTitle, currentTranslation().text("native.turnCompleted"))
    }
}

internal fun interface DesktopNotificationPublisher {
    fun publish(notification: DesktopNotification)
}

internal data class DesktopNotification(
    val replacementId: String,
    val title: String,
    val message: String,
)

internal object NoOpDesktopNotificationService : DesktopNotificationService {
    override fun show(replacementId: String, title: String, message: String) = Unit
}

internal class MacOsDesktopNotificationService(
    private val publisher: DesktopNotificationPublisher,
) : DesktopNotificationService {
    private val log = KLoggers.logger(this)

    override fun show(replacementId: String, title: String, message: String) {
        runCatching {
            publisher.publish(DesktopNotification(replacementId, title, message))
        }.onFailure { error ->
            log.warn(error) { "Failed to show desktop notification: ${error.message}" }
        }
    }
}

internal object MacOsAppleScriptNotificationPublisher : DesktopNotificationPublisher {
    private val log = KLoggers.logger(this)

    override fun publish(notification: DesktopNotification) {
        runCatching {
            ProcessBuilder(
                "osascript",
                "-e",
                """display notification "${notification.message.appleScriptEscaped()}" with title "${notification.title.appleScriptEscaped()}"""",
            ).start()
        }.onFailure { error ->
            log.warn(error) { "Failed to show AppleScript notification: ${error.message}" }
        }
    }

    private fun String.appleScriptEscaped(): String =
        replace("\\", "\\\\").replace("\"", "\\\"")
}

internal class WindowsDesktopNotificationService(
    private val publisher: DesktopNotificationPublisher,
) : DesktopNotificationService {
    private val log = KLoggers.logger(this)

    override fun show(replacementId: String, title: String, message: String) {
        runCatching {
            publisher.publish(DesktopNotification(replacementId, title, message))
        }.onFailure { error ->
            log.warn(error) { "Failed to show desktop notification: ${error.message}" }
        }
    }
}

internal fun defaultDesktopNotificationService(
    windowsFallbackPublisher: DesktopNotificationPublisher,
    osName: String = System.getProperty("os.name"),
): DesktopNotificationService = when {
    osName.contains("mac", ignoreCase = true) -> MacOsDesktopNotificationService(
        MacOsNativeNotificationPublisher(MacOsAppleScriptNotificationPublisher),
    )
    osName.contains("windows", ignoreCase = true) -> WindowsDesktopNotificationService(
        WindowsNativeNotificationPublisher(windowsFallbackPublisher),
    )
    else -> NoOpDesktopNotificationService
}
