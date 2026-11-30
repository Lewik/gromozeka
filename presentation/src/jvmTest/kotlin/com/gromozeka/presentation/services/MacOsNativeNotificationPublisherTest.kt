package com.gromozeka.presentation.services

import com.sun.jna.NativeLibrary
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals

class MacOsNativeNotificationPublisherTest {
    @Test
    fun `publishes through native macOS notifications`() {
        val native = RecordingNativeLibrary()
        val fallback = mutableListOf<DesktopNotification>()
        val publisher = MacOsNativeNotificationPublisher(
            fallbackPublisher = DesktopNotificationPublisher(fallback::add),
            nativeLibraryLoader = { native },
            executor = DirectExecutor,
        )

        publisher.publish(DesktopNotification("turn-completed", "Conversation", "Turn completed"))

        assertEquals(
            listOf("Conversation" to "Turn completed"),
            native.shownNotifications,
        )
        assertEquals(emptyList(), fallback)
    }

    @Test
    fun `uses AppleScript fallback after native macOS notification failure`() {
        val native = RecordingNativeLibrary(result = -1)
        val fallback = mutableListOf<DesktopNotification>()
        val publisher = MacOsNativeNotificationPublisher(
            fallbackPublisher = DesktopNotificationPublisher(fallback::add),
            nativeLibraryLoader = { native },
            executor = DirectExecutor,
        )
        val notification = DesktopNotification("turn-completed", "Conversation", "Turn completed")

        publisher.publish(notification)
        publisher.publish(notification.copy(message = "Another turn completed"))

        assertEquals(2, native.shownNotifications.size)
        assertEquals(
            listOf(notification, notification.copy(message = "Another turn completed")),
            fallback,
        )
    }

    @Test
    fun `uses AppleScript fallback after native macOS library loading failure`() {
        val fallback = mutableListOf<DesktopNotification>()
        var loadAttempts = 0
        val publisher = MacOsNativeNotificationPublisher(
            fallbackPublisher = DesktopNotificationPublisher(fallback::add),
            nativeLibraryLoader = {
                loadAttempts += 1
                error("native library unavailable")
            },
            executor = DirectExecutor,
        )
        val notification = DesktopNotification("turn-completed", "Conversation", "Turn completed")

        publisher.publish(notification)
        publisher.publish(notification.copy(message = "Another turn completed"))

        assertEquals(1, loadAttempts)
        assertEquals(
            listOf(notification, notification.copy(message = "Another turn completed")),
            fallback,
        )
    }

    @Test
    fun `loads native macOS notification library from JVM resources`() {
        if (!System.getProperty("os.name").contains("mac", ignoreCase = true)) return

        val library = NativeLibrary.getInstance("gromozeka-macos-notifications")
        try {
            library.getFunction("gromozeka_macos_notifications_show")
        } finally {
            library.close()
        }
    }

    private class RecordingNativeLibrary(
        private val result: Int = 1,
    ) : MacOsNotificationNativeLibrary {
        val shownNotifications = mutableListOf<Pair<String, String>>()

        override fun gromozeka_macos_notifications_show(
            title: String,
            message: String,
        ): Int {
            shownNotifications += title to message
            return result
        }
    }

    private object DirectExecutor : Executor {
        override fun execute(command: Runnable) = command.run()
    }
}
