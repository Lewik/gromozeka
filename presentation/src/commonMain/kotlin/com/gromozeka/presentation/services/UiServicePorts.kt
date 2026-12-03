package com.gromozeka.presentation.services

import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.localizedText

import com.gromozeka.domain.model.ArtifactUpload
import com.gromozeka.domain.model.KeyboardShortcutAction
import com.gromozeka.domain.model.KeyboardShortcutSettings
import com.gromozeka.domain.model.QuickTextAction
import com.gromozeka.domain.model.TtsTask
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow

data class AttachmentAcquisitionCapabilities(
    val filePicker: Boolean,
    val screenshot: Boolean,
    val clipboardPaste: Boolean = false,
)

typealias AttachmentAcquisition = suspend () -> List<ArtifactUpload>

interface AttachmentAcquisitionController {
    val capabilities: AttachmentAcquisitionCapabilities

    suspend fun pickAttachments(): List<ArtifactUpload>

    suspend fun captureScreenshot(): ArtifactUpload?

    /** Capture the offered items during the paste gesture; null leaves ordinary text paste untouched. */
    fun prepareClipboardAttachments(): AttachmentAcquisition? = null

    fun close() = Unit
}

object NoOpAttachmentAcquisitionController : AttachmentAcquisitionController {
    override val capabilities = AttachmentAcquisitionCapabilities(
        filePicker = false,
        screenshot = false,
    )

    override suspend fun pickAttachments(): List<ArtifactUpload> = emptyList()

    override suspend fun captureScreenshot(): ArtifactUpload? = null
}

interface GlobalHotkeyController {
    val state: StateFlow<GlobalHotkeyState>
    fun initializeService()
    fun applySettings(
        settings: KeyboardShortcutSettings,
        handler: (GlobalHotkeyEvent) -> Unit,
    )
    fun cleanup()
    fun setRecordingShortcut(recording: Boolean) = Unit
    fun isSupported(): Boolean = false
    fun getImplementationType(): String = "none"
}

object NoOpGlobalHotkeyController : GlobalHotkeyController {
    override val state: StateFlow<GlobalHotkeyState> = MutableStateFlow(
        GlobalHotkeyState(
            available = false,
            implementationType = "none",
            message = localizedText("shortcuts.unavailable"),
        )
    )
    override fun initializeService() = Unit
    override fun applySettings(
        settings: KeyboardShortcutSettings,
        handler: (GlobalHotkeyEvent) -> Unit,
    ) = Unit
    override fun cleanup() = Unit
}

fun interface QuickTextActionRunner {
    suspend fun run(actionId: QuickTextAction.Id)
}

object NoOpQuickTextActionRunner : QuickTextActionRunner {
    override suspend fun run(actionId: QuickTextAction.Id) = Unit
}

data class GlobalHotkeyState(
    val available: Boolean,
    val implementationType: String,
    val message: LocalizedText? = null,
    val bindingErrors: Map<KeyboardShortcutAction, LocalizedText> = emptyMap(),
)

data class GlobalHotkeyEvent(
    val action: KeyboardShortcutAction,
    val phase: GlobalHotkeyEventPhase,
)

enum class GlobalHotkeyEventPhase {
    TRIGGERED,
    PRESSED,
    RELEASED,
    CANCELLED,
}

interface SoundNotificationPlayer {
    suspend fun playAttentionSound()
    suspend fun playActivitySound()
    suspend fun playErrorSound()
}

object NoOpSoundNotificationPlayer : SoundNotificationPlayer {
    override suspend fun playAttentionSound() = Unit
    override suspend fun playActivitySound() = Unit
    override suspend fun playErrorSound() = Unit
}

enum class UiFeedbackEvent {
    ERROR,
}

class UiFeedbackController {
    private val _events = MutableSharedFlow<UiFeedbackEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<UiFeedbackEvent> = _events.asSharedFlow()

    fun notifyError() {
        _events.tryEmit(UiFeedbackEvent.ERROR)
    }
}

interface TtsQueue {
    val isPlaying: StateFlow<Boolean>
    fun start()
    suspend fun enqueue(task: TtsTask)
    suspend fun stopAndClear()
    suspend fun blockAndClear()
    suspend fun allowPlayback()
    fun shutdown()
}

class NoOpTtsQueue : TtsQueue {
    override val isPlaying: StateFlow<Boolean> = MutableStateFlow(false)
    override fun start() = Unit
    override suspend fun enqueue(task: TtsTask) = Unit
    override suspend fun stopAndClear() = Unit
    override suspend fun blockAndClear() = Unit
    override suspend fun allowPlayback() = Unit
    override fun shutdown() = Unit
}

interface ClientAudioPlayer {
    suspend fun playAudio(data: ByteArray, mediaType: String, fileExtension: String, volume: Float = 1.0f)
    suspend fun playPcmStream(chunks: Flow<ByteArray>, sampleRate: Int, channels: Int, bitsPerSample: Int)
    fun stop()
}

object NoOpClientAudioPlayer : ClientAudioPlayer {
    override suspend fun playAudio(data: ByteArray, mediaType: String, fileExtension: String, volume: Float) = Unit
    override suspend fun playPcmStream(chunks: Flow<ByteArray>, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        chunks.collect {}
    }
    override fun stop() = Unit
}

interface SystemAudioMuteService {
    suspend fun mute()
    suspend fun restore()
}

object NoOpSystemAudioMuteService : SystemAudioMuteService {
    override suspend fun mute() = Unit
    override suspend fun restore() = Unit
}

interface PttRecordingService {
    val target: StateFlow<VoiceInputTarget?>
    val state: StateFlow<PttState>
    val statusMessage: StateFlow<LocalizedText?>
    val unavailableReason: StateFlow<LocalizedText?>
}

class NoOpPttRecordingService : PttRecordingService {
    override val target: StateFlow<VoiceInputTarget?> = MutableStateFlow(null)
    override val state: StateFlow<PttState> = MutableStateFlow(PttState.IDLE)
    override val statusMessage: StateFlow<LocalizedText?> = MutableStateFlow(null)
    override val unavailableReason: StateFlow<LocalizedText?> = MutableStateFlow(localizedText("voice.unavailable"))
}

enum class PttState {
    IDLE,
    PREPARING,
    RECORDING,
    FINALIZING,
}

enum class PTTEvent {
    SINGLE_CLICK,
    DOUBLE_CLICK,
    SINGLE_PUSH,
}

class PttPressToken internal constructor()

interface PttEventHandler {
    val canRecord: Boolean get() = true
    val microphonePermissionRequired: Boolean get() = false
    suspend fun requestMicrophonePermission() = Unit
    fun initialize()
    suspend fun handlePTTPress(token: PttPressToken) = Unit
    suspend fun handlePTTHold(token: PttPressToken): Boolean {
        handlePTTEvent(PTTEvent.SINGLE_PUSH)
        return true
    }
    suspend fun cancelPTTPress(token: PttPressToken) = Unit
    suspend fun handlePTTEvent(event: PTTEvent)
    suspend fun handlePTTRelease()
    suspend fun handlePTTCancel() = Unit
}

object NoOpPttEventHandler : PttEventHandler {
    override val canRecord: Boolean = false
    override fun initialize() = Unit
    override suspend fun handlePTTEvent(event: PTTEvent) = Unit
    override suspend fun handlePTTRelease() = Unit
}
