package com.gromozeka.presentation.services

import com.sun.jna.Library
import com.sun.jna.Native
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import klog.KLoggers

internal interface MacOsNotificationNativeLibrary : Library {
    fun gromozeka_macos_notifications_show(
        title: String,
        message: String,
    ): Int
}

internal class MacOsNativeNotificationPublisher(
    private val fallbackPublisher: DesktopNotificationPublisher,
    private val nativeLibraryLoader: () -> MacOsNotificationNativeLibrary = {
        Native.load("gromozeka-macos-notifications", MacOsNotificationNativeLibrary::class.java)
    },
    private val executor: Executor = Executors.newSingleThreadExecutor(NotificationThreadFactory),
) : DesktopNotificationPublisher {
    private val log = KLoggers.logger(this)
    private var loadedNativeLibrary: MacOsNotificationNativeLibrary? = null
    private var nativeUnavailable = false

    override fun publish(notification: DesktopNotification) {
        executor.execute {
            runCatching {
                val library = loadNativeLibrary() ?: return@runCatching false
                library.gromozeka_macos_notifications_show(
                    notification.title,
                    notification.message,
                ) == 1
            }.onFailure(::markNativeUnavailable)
                .getOrDefault(false)
                .takeIf { it }
                ?: fallbackPublisher.publish(notification)
        }
    }

    private fun loadNativeLibrary(): MacOsNotificationNativeLibrary? {
        loadedNativeLibrary?.let { return it }
        if (nativeUnavailable) return null

        return runCatching(nativeLibraryLoader)
            .onSuccess { loadedNativeLibrary = it }
            .onFailure(::markNativeUnavailable)
            .getOrNull()
    }

    private fun markNativeUnavailable(error: Throwable) {
        if (!nativeUnavailable) {
            log.warn(error) { "Native macOS notifications unavailable; using AppleScript: ${error.message}" }
        }
        nativeUnavailable = true
        loadedNativeLibrary = null
    }

    private object NotificationThreadFactory : ThreadFactory {
        override fun newThread(task: Runnable): Thread = Thread(task, "gromozeka-macos-notifications").apply {
            isDaemon = true
        }
    }
}
