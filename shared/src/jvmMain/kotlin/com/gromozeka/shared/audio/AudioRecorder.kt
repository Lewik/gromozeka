package com.gromozeka.shared.audio

import kotlinx.coroutines.CoroutineScope

actual class AudioRecorder {
    actual fun launchRecording(scope: CoroutineScope, config: AudioConfig, inputId: String?): RecordingSession {
        return DesktopRecordingSession(config, scope, inputId).apply {
            start()
        }
    }
}