package com.gromozeka.presentation.services

import com.gromozeka.client.AudioTranscriptionService
import com.gromozeka.domain.model.*
import com.gromozeka.domain.service.SettingsService
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.data.Translation
import com.gromozeka.presentation.ui.viewmodel.AppViewModel
import com.gromozeka.remote.protocol.RemoteAudioRecording
import com.gromozeka.shared.audio.SpeechPcmWav
import java.lang.reflect.Proxy
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

internal class VoiceInputTestFixture(scope: CoroutineScope, autoSend: Boolean) {
    val settings = VoiceTestSettings(Settings(
        userProfile = UserProfile().let { it.copy(speechSettings = it.speechSettings.copy(
            speechToText = it.speechSettings.speechToText.copy(enabled = true),
        )) },
        userDeviceSettings = UserDeviceSettings.Desktop(
            voiceInputSettings = UserDeviceSettings.VoiceInputSettings(autoSend = autoSend),
        ),
    ))
    val submitted = mutableListOf<Conversation.Message>()
    val recorder = VoiceTestRecorder()
    val streaming = VoiceTestStreamingDictation()
    val transcription = VoiceTestTranscription()
    val app = AppViewModel(
        currentUserAuthor = Conversation.Message.Author.User(User.Id("user"), "User"),
        agentService = voiceStub { name, _ ->
            when {
                name.startsWith("observeByProject") -> emptyFlow<Nothing>()
                name.startsWith("findByProject") -> emptyList<AgentDefinition>()
                else -> error(name)
            }
        },
        conversationRuntimeService = voiceStub { name, args ->
            when {
                name.startsWith("observe") -> emptyFlow<Nothing>()
                name.startsWith("submitMessage") -> { submitted += args.filterIsInstance<Conversation.Message>().single(); true }
                else -> error(name)
            }
        },
        conversationService = voiceStub { name, args ->
            when {
                name.startsWith("findById") -> conversation(args.first().toString())
                name.startsWith("observeByProject") -> emptyFlow<Nothing>()
                else -> error(name)
            }
        },
        conversationHistoryService = voiceStub(),
        settingsService = settings,
        scope = scope,
        attachmentAcquisitionController = NoOpAttachmentAcquisitionController,
        artifactTransferService = voiceStub(),
        defaultAgentProvider = voiceStub(),
        tokenStatsService = voiceStub { name, _ -> if (name.startsWith("getTokenStats")) null else error(name) },
        conversationTabLayoutService = voiceStub { name, _ ->
            when {
                name.startsWith("open") || name.startsWith("close") -> ConversationTabLayout()
                else -> error(name)
            }
        },
        conversationUnreadStateService = voiceStub { name, _ ->
            if (name.startsWith("observe")) emptyFlow<Nothing>() else error(name)
        },
        messageInputClientPlatform = MessageInputContext.ClientPlatform.DESKTOP,
        turnCompletionNotificationService = TurnCompletionNotificationService(settings, NoOpTurnCompletionNotificationSink),
        currentTranslation = { Translation.builtIn.getValue("en") },
    )

    suspend fun open(id: String) = app.createTab(
        Project.Id("project"), null, Conversation.Id(id), null, true, ConversationInitiator.User,
    )

    private fun conversation(id: String) = Conversation(
        id = Conversation.Id(id), projectId = Project.Id("project"),
        participants = setOf(Conversation.Participant.User(User.Id("user"))),
        currentThread = Conversation.Thread.Id("thread-$id"),
        createdAt = Instant.fromEpochSeconds(0), updatedAt = Instant.fromEpochSeconds(0),
    )
}

internal class VoiceTestSettings(initial: Settings) : SettingsService {
    private val mutableSettings = MutableStateFlow(initial)
    override val settingsFlow: StateFlow<Settings> = mutableSettings
    override val settings get() = mutableSettings.value
    override val userProfile get() = settings.userProfile
    override val userDeviceSettings get() = settings.userDeviceSettings
    override val mode = AppMode.PRODUCTION
    override val homeDirectory = "/tmp/gromozeka-voice-test"
    override fun saveSettings(settings: Settings) { mutableSettings.value = settings }
    override fun saveSettings(block: Settings.() -> Settings) { saveSettings(settings.block()) }
    override fun reloadSettings() = Unit
}

internal class VoiceTestRecorder : ClientAudioRecorder {
    val chunks = MutableSharedFlow<ByteArray>(extraBufferCapacity = 32)
    var retainedStarts = 0
    var streamingStarts = 0
    var cancellations = 0
    var selectedInputId: AudioInput.Id? = null
    override val supportsStreamingAudioChunks = true

    override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession {
        retainedStarts += 1
        selectedInputId = inputId
        return object : ClientAudioRecordingSession {
            override val audioChunks = chunks
            override suspend fun stop(): ClientRecordedAudio = ClientRecordedAudio(
                SpeechPcmWav.encode(ByteArray(640)),
                SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
            )
            override fun cancel() { cancellations++ }
        }
    }

    override suspend fun startStreaming(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioCaptureSession {
        streamingStarts += 1
        selectedInputId = inputId
        return object : ClientAudioCaptureSession {
            override val audioChunks = chunks
            override suspend fun stop() = Unit
            override suspend fun cancel() { cancellations++ }
        }
    }
}

internal class VoiceTestStreamingDictation : StreamingDictationService {
    override val unavailableReason = null
    var serverUnavailableReason: LocalizedText? = null
    var microphonePermissionGranted = true
    var permissionRequestResult = true
    var permissionRequests = 0
    var preparation = CompletableDeferred(Unit)
    var onStartCapture: () -> Unit = {}
    val captures = Channel<VoiceTestStreamingDictationCapture>(Channel.UNLIMITED)
    val sessions = Channel<VoiceTestStreamingDictationSession>(Channel.UNLIMITED)

    override suspend fun remoteUnavailableReason(): LocalizedText? = serverUnavailableReason

    override suspend fun isMicrophonePermissionGranted(): Boolean = microphonePermissionGranted

    override suspend fun requestMicrophonePermission(): Boolean {
        permissionRequests += 1
        microphonePermissionGranted = permissionRequestResult
        return microphonePermissionGranted
    }

    override suspend fun startCapture(scope: CoroutineScope): ClientStreamingDictationCapture {
        onStartCapture()
        return VoiceTestStreamingDictationCapture(this).also { captures.send(it) }
    }
}

internal class VoiceTestStreamingDictationCapture(
    private val owner: VoiceTestStreamingDictation,
) : ClientStreamingDictationCapture {
    override val failure = CompletableDeferred<Throwable>()
    var stopped = false
    var cancellations = 0
    var cancelGate = CompletableDeferred(Unit)
    val cancelStarted = CompletableDeferred<Unit>()
    private val cancelCompleted = CompletableDeferred<Unit>()
    private var cancelled = false

    override suspend fun confirm(
        sessionId: String,
        languages: List<String>,
    ): ClientStreamingDictationSession {
        owner.preparation.await()
        return VoiceTestStreamingDictationSession(sessionId, languages, this).also { owner.sessions.send(it) }
    }

    override suspend fun stop() {
        stopped = true
    }

    override suspend fun cancel() {
        if (cancelled) {
            cancelCompleted.await()
            return
        }
        cancelled = true
        cancelStarted.complete(Unit)
        try {
            cancelGate.await()
            cancellations += 1
        } finally {
            cancelCompleted.complete(Unit)
        }
    }
}

internal class VoiceTestStreamingDictationSession(
    override val sessionId: String,
    val languages: List<String>,
    private val capture: VoiceTestStreamingDictationCapture,
) : ClientStreamingDictationSession {
    override val failure = CompletableDeferred<Throwable>()
    private val transcript = CompletableDeferred<String>()
    var stopAndTranscribeGate = CompletableDeferred(Unit)
    val stopped: Boolean get() = capture.stopped
    val cancellations: Int get() = capture.cancellations

    override suspend fun stopAndTranscribe(): Deferred<String> {
        stopAndTranscribeGate.await()
        capture.stop()
        return transcript
    }

    override suspend fun cancel() {
        capture.cancel()
    }

    fun complete(text: String) = transcript.complete(text)
    fun fail(error: Throwable) = transcript.completeExceptionally(error)
}

internal class VoiceTestTranscription : AudioTranscriptionService {
    val requests = Channel<VoiceRecognitionRequest>(Channel.UNLIMITED)
    var preparation = CompletableDeferred(Unit)
    override suspend fun transcribe(recording: RemoteAudioRecording): String {
        val result = CompletableDeferred<String>()
        requests.send(VoiceRecognitionRequest(recording, result))
        return result.await()
    }
    override suspend fun captureUnavailableReason(): SpeechAvailabilityFailure? = null
    override suspend fun startCapture(sessionId: String) { preparation.await() }
    override suspend fun stopCapture(sessionId: String) = RemoteAudioRecording(
        sessionId = sessionId,
        format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
        chunks = listOf(com.gromozeka.remote.protocol.RemoteAudioChunk(
            sequenceNumber = 0,
            data = SpeechPcmWav.encode(ByteArray(640)),
        )),
    )
    override suspend fun cancelCapture(sessionId: String) = Unit
}

internal class VoiceRecognitionRequest(
    val recording: RemoteAudioRecording,
    private val result: CompletableDeferred<String>,
) {
    fun complete(text: String) = result.complete(text)
    fun fail(error: Throwable) = result.completeExceptionally(error)
}

@Suppress("UNCHECKED_CAST")
internal inline fun <reified T> voiceStub(noinline call: (String, Array<out Any?>) -> Any? = { name, _ -> error(name) }): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
        call(method.name, args.orEmpty())
    } as T
