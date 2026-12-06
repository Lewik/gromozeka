package com.gromozeka.presentation.services

import com.gromozeka.client.AudioTranscriptionService
import com.gromozeka.domain.model.MessageInputContext
import com.gromozeka.domain.model.SpeechAudioSource
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.domain.service.SettingsService
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.LocalizedTextException
import com.gromozeka.presentation.services.translation.localizedText
import com.gromozeka.presentation.ui.viewmodel.AppViewModel
import com.gromozeka.shared.uuid.uuid7
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class RemotePttController(
    private val appViewModel: AppViewModel,
    private val streamingDictationService: StreamingDictationService,
    private val audioTranscriptionService: AudioTranscriptionService,
    private val transcriptionQueue: VoiceTranscriptionQueue,
    private val ttsQueue: TtsQueue,
    private val systemAudioMuteService: SystemAudioMuteService,
    private val settingsService: SettingsService,
    private val uiFeedbackController: UiFeedbackController,
    private val voiceInputDelivery: VoiceInputDelivery,
    private val scope: CoroutineScope,
) : PttEventHandler, PttRecordingService {
    private val log = KLoggers.logger(this)
    private val mutex = Mutex()
    private val microphonePermissionMutex = Mutex()
    private val _target = MutableStateFlow<VoiceInputTarget?>(null)
    override val target: StateFlow<VoiceInputTarget?> = _target
    private val _state = MutableStateFlow(PttState.IDLE)
    private val _statusMessage = MutableStateFlow<LocalizedText?>(null)
    private val _unavailableReason = MutableStateFlow<LocalizedText?>(localizedText("voice.checkingAvailability"))
    private val _microphonePermissionRequired = MutableStateFlow(false)
    private var speculativeCaptureLifecycle: SpeculativeCaptureLifecycle? = null
    private var captureLifecycle: CaptureLifecycle? = null

    override val state: StateFlow<PttState> = _state
    override val statusMessage: StateFlow<LocalizedText?> = _statusMessage
    override val unavailableReason: StateFlow<LocalizedText?> = _unavailableReason

    init {
        scope.launch {
            while (isActive) {
                if (_state.value == PttState.IDLE) {
                    refreshAvailability()
                }
                delay(AVAILABILITY_REFRESH_MILLIS)
            }
        }
    }

    override val canRecord: Boolean
        get() = _state.value == PttState.IDLE && _unavailableReason.value == null &&
            settingsService.userProfile.speechSettings.speechToText.enabled

    override val microphonePermissionRequired: Boolean
        get() = _microphonePermissionRequired.value

    override suspend fun requestMicrophonePermission() {
        microphonePermissionMutex.withLock {
            if (!_microphonePermissionRequired.value ||
                settingsService.userProfile.speechSettings.speechToText.audioSource != SpeechAudioSource.CurrentClient
            ) {
                return
            }
            val granted = try {
                streamingDictationService.requestMicrophonePermission()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                reportError(localizedText("voice.availabilityFailed", "error" to error.localizedText()))
                return
            }
            if (!granted) {
                _unavailableReason.value = localizedText("client.voice.microphoneDenied")
                reportError(localizedText("client.voice.microphoneDenied"))
                return
            }
            refreshAvailability()
        }
    }

    override fun initialize() = Unit

    override suspend fun handlePTTPress(token: PttPressToken) {
        val source = settingsService.userProfile.speechSettings.speechToText.audioSource
        if (source != SpeechAudioSource.CurrentClient) return
        val starting = mutex.withLock {
            if (!canRecord || captureLifecycle != null || speculativeCaptureLifecycle != null) {
                null
            } else {
                SpeculativeCaptureLifecycle.Starting(
                    token = token,
                    target = voiceInputDelivery.captureTarget(MessageInputContext.Source.PUSH_TO_TALK),
                    suppression = PttAudioSuppression(shouldMuteSystemAudioDuringPtt()),
                ).also { speculativeCaptureLifecycle = it }
            }
        } ?: return

        val capture = try {
            withTimeout(SPECULATIVE_SETUP_TIMEOUT_MILLIS) {
                acquirePttAudioSuppression(starting.suppression)
                streamingDictationService.startCapture(scope)
            }
        } catch (error: TimeoutCancellationException) {
            failSpeculativeCaptureStart(starting, error)
            return
        } catch (error: CancellationException) {
            mutex.withLock {
                if (speculativeCaptureLifecycle === starting) speculativeCaptureLifecycle = null
            }
            releasePttAudioSuppression(starting.suppression)
            throw error
        } catch (error: Throwable) {
            failSpeculativeCaptureStart(starting, error)
            return
        }

        val accepted = mutex.withLock {
            if (speculativeCaptureLifecycle === starting) {
                speculativeCaptureLifecycle = SpeculativeCaptureLifecycle.Ready(
                    token,
                    starting.target,
                    starting.suppression,
                    capture,
                )
                true
            } else {
                false
            }
        }
        if (!accepted) {
            try {
                capture.cancel()
            } finally {
                releasePttAudioSuppression(starting.suppression)
            }
        }
    }

    private suspend fun failSpeculativeCaptureStart(
        starting: SpeculativeCaptureLifecycle.Starting,
        error: Throwable,
    ) {
        val ownsLifecycle = mutex.withLock {
            if (speculativeCaptureLifecycle !== starting) {
                false
            } else {
                speculativeCaptureLifecycle = SpeculativeCaptureLifecycle.Failed(
                    starting.token,
                    starting.target,
                    starting.suppression,
                    error,
                )
                true
            }
        }
        if (ownsLifecycle) releasePttAudioSuppression(starting.suppression)
    }

    override suspend fun handlePTTHold(token: PttPressToken): Boolean = handlePttPush(token)

    override suspend fun cancelPTTPress(token: PttPressToken) {
        val cancelling = mutex.withLock {
            val current = speculativeCaptureLifecycle
                ?.takeIf { it.token === token && it !is SpeculativeCaptureLifecycle.Cancelling }
                ?: return
            SpeculativeCaptureLifecycle.Cancelling(
                token = current.token,
                target = current.target,
                suppression = current.suppression,
                capture = (current as? SpeculativeCaptureLifecycle.Ready)?.capture,
            ).also { speculativeCaptureLifecycle = it }
        }
        withContext(NonCancellable) {
            try {
                cancelling.capture?.cancel()
            } finally {
                releasePttAudioSuppression(cancelling.suppression)
                mutex.withLock {
                    if (speculativeCaptureLifecycle === cancelling) speculativeCaptureLifecycle = null
                }
            }
        }
    }

    override suspend fun handlePTTEvent(event: PTTEvent) {
        log.info { "PTT event received: event=$event state=${_state.value}" }
        if (event == PTTEvent.SINGLE_PUSH && microphonePermissionRequired) {
            requestMicrophonePermission()
            return
        }
        when (event) {
            PTTEvent.SINGLE_PUSH -> handlePttPush(token = null)
            PTTEvent.SINGLE_CLICK -> stopCurrentTts("single click")
            PTTEvent.DOUBLE_CLICK -> {
                stopCurrentTts("double click")
                interruptCurrentSession()
            }
        }
    }

    private suspend fun handlePttPush(token: PttPressToken?): Boolean {
        if (!canRecord) {
            if (token != null) cancelPTTPress(token)
            return false
        }
        val source = settingsService.userProfile.speechSettings.speechToText.audioSource
        val (speculative, blockedByAnotherPress) = if (token == null) {
            null to false
        } else {
            mutex.withLock {
                val current = speculativeCaptureLifecycle
                when {
                    current == null -> null to false
                    current.token !== token -> null to true
                    current is SpeculativeCaptureLifecycle.Cancelling -> null to true
                    else -> current.also { speculativeCaptureLifecycle = null } to false
                }
            }
        }
        if (blockedByAnotherPress) return false
        val suppression = speculative
            ?.takeUnless { it is SpeculativeCaptureLifecycle.Failed }
            ?.suppression
        val speculativeCapture = when (speculative) {
            null -> null
            is SpeculativeCaptureLifecycle.Ready -> {
                if (source == SpeechAudioSource.CurrentClient) speculative.capture
                else {
                    try {
                        speculative.capture.cancel()
                    } catch (error: Throwable) {
                        releasePttAudioSuppression(speculative.suppression)
                        throw error
                    }
                    null
                }
            }
            is SpeculativeCaptureLifecycle.Failed -> {
                if (source == SpeechAudioSource.CurrentClient) {
                    releasePttAudioSuppression(speculative.suppression)
                    reportError(localizedText("voice.microphoneFailed", "error" to speculative.error.localizedText()))
                    return false
                }
                null
            }
            is SpeculativeCaptureLifecycle.Starting -> null
            is SpeculativeCaptureLifecycle.Cancelling -> return false
        }
        val target = if (speculative == null) {
            voiceInputDelivery.captureTarget(MessageInputContext.Source.PUSH_TO_TALK)
        } else {
            speculative.target
        }
        return if (target == null) {
            try {
                speculativeCapture?.cancel()
            } finally {
                if (suppression != null) releasePttAudioSuppression(suppression)
            }
            reportError(localizedText("voice.noConversation"))
            false
        } else {
            beginRecording(source, target, speculativeCapture, suppression)
        }
    }

    override suspend fun handlePTTRelease() {
        log.info { "PTT release received: state=${_state.value}" }
        val release = mutex.withLock {
            when (val current = captureLifecycle) {
                null -> ReleaseAction.None
                is CaptureLifecycle.Preparing -> {
                    current.completionRequest = PreparationCompletion.RELEASE
                    _statusMessage.value = localizedText("voice.finishingRecording")
                    ReleaseAction.AwaitPreparation(current.streamingCapture)
                }
                is CaptureLifecycle.Recording -> {
                    val finalizing = current.toFinalizing()
                    captureLifecycle = finalizing
                    _state.value = PttState.FINALIZING
                    _statusMessage.value = localizedText("voice.finishingRecording")
                    ReleaseAction.Transcribe(finalizing)
                }
                is CaptureLifecycle.Finalizing -> ReleaseAction.None
            }
        }

        val finalizing = when (release) {
            ReleaseAction.None -> return
            is ReleaseAction.AwaitPreparation -> {
                release.streamingCapture?.let { capture ->
                    runCatching { capture.stop() }
                        .onFailure { error ->
                            log.warn(error) { "PTT speculative capture stop failed: ${error.message}" }
                        }
                }
                return
            }
            is ReleaseAction.Transcribe -> release.finalizing
        }

        startFinalization(finalizing)
    }

    private suspend fun startFinalization(finalizing: CaptureLifecycle.Finalizing) {
        val job = mutex.withLock {
            if (captureLifecycle !== finalizing || finalizing.finalizationJob != null) {
                null
            } else {
                scope.launch(start = CoroutineStart.LAZY) { finalizeAndQueue(finalizing) }
                    .also { finalizing.finalizationJob = it }
            }
        } ?: return
        job.start()
    }

    private suspend fun finalizeAndQueue(finalizing: CaptureLifecycle.Finalizing) {
        val capture = finalizing.recording
        var ownsLifecycle = false
        var failure: LocalizedText? = null
        try {
            val handoff = withTimeout(FINALIZATION_HANDOFF_TIMEOUT_MILLIS) {
                when (val session = capture.session) {
                    is ActiveRecordingSession.Streaming -> {
                        val transcript = session.value.stopAndTranscribe()
                        FinalizationHandoff {
                            transcriptionQueue.submitStreaming(session.sessionId, transcript, capture.target)
                        }
                    }
                    is ActiveRecordingSession.Worker -> {
                        val recording = audioTranscriptionService.stopCapture(session.sessionId)
                        FinalizationHandoff { transcriptionQueue.submit(recording, capture.target) }
                    }
                }
            }
            ownsLifecycle = claimFinalizing(finalizing)
            if (!ownsLifecycle) return
            withContext(NonCancellable) { handoff.submit() }
        } catch (error: TimeoutCancellationException) {
            if (!ownsLifecycle) ownsLifecycle = claimFinalizing(finalizing)
            if (ownsLifecycle) {
                failure = localizedText("voice.recognitionFailed", "error" to error.localizedText())
                cancelAfterFailedFinalization(capture.session)
                log.warn(error) {
                    "PTT recording finalization timed out: session=${capture.session.sessionId}"
                }
            }
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                if (!ownsLifecycle) ownsLifecycle = claimFinalizing(finalizing)
                if (ownsLifecycle) cancelAfterFailedFinalization(capture.session)
            }
            throw error
        } catch (error: Throwable) {
            if (!ownsLifecycle) ownsLifecycle = claimFinalizing(finalizing)
            if (ownsLifecycle) {
                failure = localizedText("voice.recognitionFailed", "error" to error.localizedText())
                cancelAfterFailedFinalization(capture.session)
                log.warn(error) {
                    "PTT recording finalization failed: session=${capture.session.sessionId} error=${error.message}"
                }
            }
        } finally {
            if (ownsLifecycle) {
                releasePttAudioSuppression(capture.suppression)
                finishPtt()
            }
        }
        failure?.let(::reportError)
    }

    private suspend fun claimFinalizing(finalizing: CaptureLifecycle.Finalizing): Boolean = mutex.withLock {
        if (captureLifecycle !== finalizing) false else {
            captureLifecycle = null
            true
        }
    }

    override suspend fun handlePTTCancel() {
        log.info { "PTT cancel received: state=${_state.value}" }
        val cancellation = mutex.withLock {
            when (val current = captureLifecycle) {
                null -> {
                    _statusMessage.value = null
                    CancelAction.None
                }
                is CaptureLifecycle.Preparing -> {
                    current.completionRequest = PreparationCompletion.CANCEL
                    captureLifecycle = null
                    current.preparationJob?.cancel(CancellationException("PTT preparation cancelled"))
                    _statusMessage.value = null
                    CancelAction.CancelPreparation(current)
                }
                is CaptureLifecycle.Recording -> {
                    captureLifecycle = null
                    CancelAction.CancelRecording(current)
                }
                is CaptureLifecycle.Finalizing -> {
                    captureLifecycle = null
                    CancelAction.CancelFinalizing(current)
                }
            }
        }

        val capture = when (cancellation) {
            CancelAction.None -> return
            is CancelAction.CancelPreparation -> {
                withContext(NonCancellable) {
                    cancelPreparationResources(cancellation.preparation)
                    cancellation.preparation.preparationJob?.join()
                    releasePttAudioSuppression(cancellation.preparation.suppression)
                    finishPtt()
                }
                return
            }
            is CancelAction.CancelFinalizing -> {
                val finalizing = cancellation.finalizing
                finalizing.finalizationJob?.cancel(CancellationException("PTT finalization cancelled"))
                withContext(NonCancellable) {
                    runCatching { cancelSession(finalizing.recording.session) }
                        .onFailure { error ->
                            log.warn(error) { "PTT finalization cancel failed: ${error.message}" }
                        }
                    finalizing.finalizationJob?.join()
                    releasePttAudioSuppression(finalizing.suppression)
                    finishPtt()
                }
                log.info { "PTT finalization cancelled" }
                return
            }
            is CancelAction.CancelRecording -> cancellation.capture
        }
        runCatching { cancelSession(capture.session) }
            .onFailure { error ->
                log.warn(error) { "PTT recording cancel failed: ${error.message}" }
            }
        releasePttAudioSuppression(capture.suppression)
        finishPtt()
        log.info { "PTT recording cancelled" }
    }

    private suspend fun stopCurrentTts(reason: String) {
        _statusMessage.value = null
        log.info { "PTT TTS stop requested: reason=$reason" }
        ttsQueue.stopAndClear()
    }

    private suspend fun interruptCurrentSession() {
        _statusMessage.value = null
        log.info { "PTT double click interrupt requested" }
        appViewModel.sendInterruptToCurrentSession()
    }

    private suspend fun beginRecording(
        source: SpeechAudioSource,
        target: VoiceInputTarget,
        streamingCapture: ClientStreamingDictationCapture?,
        transferredSuppression: PttAudioSuppression?,
    ): Boolean {
        val suppression = transferredSuppression ?: PttAudioSuppression(shouldMuteSystemAudioDuringPtt())
        val preparation = mutex.withLock {
            if (_state.value != PttState.IDLE || captureLifecycle != null || speculativeCaptureLifecycle != null) {
                log.info { "PTT recording start skipped: state=${_state.value}" }
                null
            } else {
                _target.value = target
                _statusMessage.value = null
                log.info { "PTT recording start requested" }
                _state.value = PttState.PREPARING
                CaptureLifecycle.Preparing(
                    sessionId = uuid7(),
                    source = source,
                    target = target,
                    suppression = suppression,
                    streamingCapture = streamingCapture,
                ).also { captureLifecycle = it }
            }
        }
        if (preparation == null) {
            try {
                streamingCapture?.cancel()
            } finally {
                releasePttAudioSuppression(suppression)
            }
            return false
        }
        try {
            acquirePttAudioSuppression(suppression)
        } catch (error: TimeoutCancellationException) {
            cleanupPreparation(preparation, null, error)
            return false
        } catch (error: CancellationException) {
            withContext(NonCancellable) { cleanupPreparation(preparation, null, null) }
            throw error
        } catch (error: Throwable) {
            cleanupPreparation(preparation, null, error)
            return false
        }
        val preparationJob = scope.launch(start = CoroutineStart.LAZY) {
            prepareRecording(preparation, source)
        }
        preparation.preparationJob = preparationJob
        val shouldStart = mutex.withLock {
            captureLifecycle === preparation && preparation.completionRequest != PreparationCompletion.CANCEL
        }
        if (shouldStart) {
            preparationJob.start()
        } else {
            preparationJob.cancel(CancellationException("PTT preparation cancelled before start"))
        }
        return shouldStart
    }

    private suspend fun prepareRecording(
        preparation: CaptureLifecycle.Preparing,
        source: SpeechAudioSource,
    ) {
        var session: ActiveRecordingSession? = null
        try {
            if (source == SpeechAudioSource.CurrentClient) {
                streamingDictationService.unavailableReason?.let { throw LocalizedTextException(it) }
            }
            withTimeout(PREPARATION_TIMEOUT_MILLIS) {
                session = when (source) {
                    SpeechAudioSource.CurrentClient -> {
                        val capture = preparation.streamingCapture ?: streamingDictationService.startCapture(scope)
                        val completionRequest = mutex.withLock {
                            if (preparation.streamingCapture == null) preparation.streamingCapture = capture
                            preparation.completionRequest
                        }
                        when (completionRequest) {
                            PreparationCompletion.CANCEL -> {
                                capture.cancel()
                                throw CancellationException("PTT preparation was cancelled")
                            }
                            PreparationCompletion.RELEASE -> capture.stop()
                            null -> Unit
                        }
                        ActiveRecordingSession.Streaming(
                            sessionId = preparation.sessionId,
                            value = capture.confirm(
                                sessionId = preparation.sessionId,
                                languages = settingsService.userProfile.speechSettings.speechToText.mainLanguageCode
                                    .trim()
                                    .takeUnless { it.equals("auto", ignoreCase = true) }
                                    ?.let(::listOf)
                                    .orEmpty(),
                            ),
                        )
                    }
                    is SpeechAudioSource.WorkerInput -> {
                        audioTranscriptionService.startCapture(preparation.sessionId)
                        ActiveRecordingSession.Worker(preparation.sessionId)
                    }
                }
            }
        } catch (error: TimeoutCancellationException) {
            cleanupPreparation(preparation, session, error)
            return
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                cleanupPreparation(preparation, session, null)
            }
            throw error
        } catch (error: Throwable) {
            cleanupPreparation(preparation, session, error)
            return
        }

        val preparedSession = requireNotNull(session)
        val preparedAction = try {
            mutex.withLock {
                val recording = CaptureLifecycle.Recording(
                    session = preparedSession,
                    target = preparation.target,
                    suppression = preparation.suppression,
                )
                if (captureLifecycle !== preparation) {
                    PreparedAction.Cancel
                } else {
                    when (preparation.completionRequest) {
                        null -> {
                            captureLifecycle = recording
                            _state.value = PttState.RECORDING
                            if (preparedSession is ActiveRecordingSession.Streaming) {
                                preparedSession.failureMonitor = scope.launch {
                                    failStreamingRecording(recording, preparedSession.value.failure.await())
                                }
                            }
                            PreparedAction.Recording
                        }
                        PreparationCompletion.CANCEL -> PreparedAction.Cancel
                        PreparationCompletion.RELEASE -> {
                            val finalizing = recording.toFinalizing()
                            captureLifecycle = finalizing
                            _state.value = PttState.FINALIZING
                            _statusMessage.value = localizedText("voice.finishingRecording")
                            PreparedAction.Transcribe(finalizing)
                        }
                    }
                }
            }
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                cleanupPreparation(preparation, preparedSession, null)
            }
            throw error
        }
        when (preparedAction) {
            PreparedAction.Recording -> log.info { "PTT recording started" }
            PreparedAction.Cancel -> cleanupPreparation(preparation, preparedSession, null)
            is PreparedAction.Transcribe -> startFinalization(preparedAction.finalizing)
        }
    }

    private suspend fun cleanupPreparation(
        preparation: CaptureLifecycle.Preparing,
        session: ActiveRecordingSession?,
        error: Throwable?,
    ) {
        val cleanupResult = mutex.withLock {
            if (captureLifecycle === preparation) {
                captureLifecycle = null
                PreparationCleanupResult(
                    ownsLifecycle = true,
                    reportFailure = preparation.completionRequest != PreparationCompletion.CANCEL &&
                        error != null,
                )
            } else {
                PreparationCleanupResult(ownsLifecycle = false, reportFailure = false)
            }
        }
        if (session != null) {
            runCatching { cancelSession(session) }
                .onFailure { cancelError ->
                    log.warn(cancelError) { "PTT prepared session cancel failed: ${cancelError.message}" }
                }
        } else {
            cancelPreparationResources(preparation)
        }
        if (!cleanupResult.ownsLifecycle) {
            log.info { "PTT recording preparation cancelled by its owner" }
            return
        }

        releasePttAudioSuppression(preparation.suppression)
        finishPtt()
        if (cleanupResult.reportFailure) {
            val failure = requireNotNull(error)
            reportError(localizedText("voice.microphoneFailed", "error" to failure.localizedText()))
            log.warn(failure) { "PTT recording start failed: ${failure.message}" }
        } else {
            _statusMessage.value = null
            log.info { "PTT recording preparation cancelled" }
        }
    }

    private fun CaptureLifecycle.Recording.toFinalizing(): CaptureLifecycle.Finalizing {
        (session as? ActiveRecordingSession.Streaming)?.failureMonitor?.cancel()
        return CaptureLifecycle.Finalizing(this)
    }

    private suspend fun failStreamingRecording(
        capture: CaptureLifecycle.Recording,
        error: Throwable,
    ) {
        val ownsCapture = mutex.withLock {
            if (captureLifecycle !== capture) {
                false
            } else {
                captureLifecycle = null
                true
            }
        }
        if (!ownsCapture) return

        withContext(NonCancellable) {
            runCatching { (capture.session as ActiveRecordingSession.Streaming).value.cancel() }
                .onFailure { cancelError ->
                    log.warn(cancelError) { "Failed streaming dictation cleanup failed: ${cancelError.message}" }
                }
            releasePttAudioSuppression(capture.suppression)
            finishPtt()
        }
        reportError(localizedText("voice.recognitionFailed", "error" to error.localizedText()))
        log.warn(error) {
            "PTT streaming dictation failed: session=${capture.session.sessionId} error=${error.message}"
        }
    }

    private suspend fun cancelSession(session: ActiveRecordingSession) {
        when (session) {
            is ActiveRecordingSession.Streaming -> {
                session.failureMonitor?.cancel()
                session.value.cancel()
            }
            is ActiveRecordingSession.Worker ->
                audioTranscriptionService.cancelCapture(session.sessionId)
        }
    }

    private suspend fun cancelAfterFailedFinalization(session: ActiveRecordingSession) {
        withContext(NonCancellable) {
            runCatching { cancelSession(session) }
                .onFailure { error ->
                    log.warn(error) {
                        "PTT failed recording cleanup failed: " +
                            "session=${session.sessionId} error=${error.message}"
                    }
                }
        }
    }

    private suspend fun cancelPreparationResources(preparation: CaptureLifecycle.Preparing) {
        when (preparation.source) {
            SpeechAudioSource.CurrentClient -> runCatching { preparation.streamingCapture?.cancel() }
                .onFailure { error ->
                    log.warn(error) {
                        "PTT speculative capture cancel failed: " +
                            "session=${preparation.sessionId} error=${error.message}"
                    }
                }
            is SpeechAudioSource.WorkerInput ->
                runCatching { audioTranscriptionService.cancelCapture(preparation.sessionId) }
                    .onFailure { error ->
                        log.warn(error) {
                            "PTT remote preparation cancel failed: " +
                                "session=${preparation.sessionId} error=${error.message}"
                        }
                    }
        }
    }

    private suspend fun acquirePttAudioSuppression(suppression: PttAudioSuppression) {
        withTimeout(SUPPRESSION_OPERATION_TIMEOUT_MILLIS) {
            suppression.mutex.withLock {
                check(!suppression.released) { "PTT audio suppression was already released" }
                if (suppression.ttsBlocked) return@withLock
                suppression.ttsBlocked = true
                ttsQueue.blockAndClear()
                if (suppression.muteSystemAudio) {
                    suppression.systemAudioMuteAttempted = true
                    muteSystemAudioBeforePtt(enabled = true)
                }
            }
        }
    }

    private suspend fun releasePttAudioSuppression(suppression: PttAudioSuppression) {
        withContext(NonCancellable) {
            suppression.mutex.withLock {
                if (suppression.released) return@withLock
                suppression.released = true
                if (suppression.systemAudioMuteAttempted) {
                    runCatching {
                        withTimeout(SUPPRESSION_OPERATION_TIMEOUT_MILLIS) {
                            restoreSystemAudioAfterPtt(enabled = true)
                        }
                    }.onFailure { error ->
                        log.warn(error) { "Failed to restore PTT system audio: ${error.message}" }
                    }
                }
                if (suppression.ttsBlocked) {
                    runCatching {
                        withTimeout(SUPPRESSION_OPERATION_TIMEOUT_MILLIS) { ttsQueue.allowPlayback() }
                    }.onFailure { error ->
                        log.warn(error) { "Failed to allow TTS playback after PTT: ${error.message}" }
                    }
                }
            }
        }
    }

    private suspend fun muteSystemAudioBeforePtt(enabled: Boolean) {
        if (!enabled) return

        log.info { "PTT system audio mute requested" }
        systemAudioMuteService.mute()
    }

    private suspend fun restoreSystemAudioAfterPtt(enabled: Boolean) {
        if (!enabled) return

        log.info { "PTT system audio restore requested" }
        systemAudioMuteService.restore()
    }

    private suspend fun finishPtt() {
        withContext(NonCancellable) {
            _statusMessage.value = null
            _state.value = PttState.IDLE
        }
    }

    private fun shouldMuteSystemAudioDuringPtt(): Boolean =
        (settingsService.settings.userDeviceSettings as? UserDeviceSettings.Desktop)
            ?.inputSettings
            ?.muteSystemAudioDuringPtt
            ?: false

    private fun reportError(message: LocalizedText) {
        _statusMessage.value = message
        uiFeedbackController.notifyError()
    }

    private suspend fun refreshAvailability(source: SpeechAudioSource): LocalizedText? {
        val reason = when (source) {
            SpeechAudioSource.CurrentClient -> currentClientUnavailableReason()
            is SpeechAudioSource.WorkerInput -> {
                _microphonePermissionRequired.value = false
                runCatching {
                    audioTranscriptionService.captureUnavailableReason()?.localizedText()
                }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    localizedText("voice.availabilityFailed", "error" to error.localizedText())
                }
            }
        }
        _unavailableReason.value = reason
        return reason
    }

    private suspend fun currentClientUnavailableReason(): LocalizedText? {
        streamingDictationService.unavailableReason?.let {
            _microphonePermissionRequired.value = false
            return it
        }
        val remoteReason = try {
            streamingDictationService.remoteUnavailableReason()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            _microphonePermissionRequired.value = false
            return localizedText("voice.availabilityFailed", "error" to error.localizedText())
        }
        if (remoteReason != null) {
            _microphonePermissionRequired.value = false
            return remoteReason
        }
        return try {
            val granted = streamingDictationService.isMicrophonePermissionGranted()
            _microphonePermissionRequired.value = !granted
            if (granted) null else localizedText("client.voice.microphonePermissionRequired")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            _microphonePermissionRequired.value = false
            localizedText("voice.availabilityFailed", "error" to error.localizedText())
        }
    }

    private suspend fun refreshAvailability(): LocalizedText? =
        refreshAvailability(settingsService.userProfile.speechSettings.speechToText.audioSource)

    private class PttAudioSuppression(val muteSystemAudio: Boolean) {
        val mutex = Mutex()
        var ttsBlocked = false
        var systemAudioMuteAttempted = false
        var released = false
    }

    private sealed interface SpeculativeCaptureLifecycle {
        val token: PttPressToken
        val target: VoiceInputTarget?
        val suppression: PttAudioSuppression

        data class Starting(
            override val token: PttPressToken,
            override val target: VoiceInputTarget?,
            override val suppression: PttAudioSuppression,
        ) : SpeculativeCaptureLifecycle

        data class Ready(
            override val token: PttPressToken,
            override val target: VoiceInputTarget?,
            override val suppression: PttAudioSuppression,
            val capture: ClientStreamingDictationCapture,
        ) : SpeculativeCaptureLifecycle

        data class Failed(
            override val token: PttPressToken,
            override val target: VoiceInputTarget?,
            override val suppression: PttAudioSuppression,
            val error: Throwable,
        ) : SpeculativeCaptureLifecycle

        data class Cancelling(
            override val token: PttPressToken,
            override val target: VoiceInputTarget?,
            override val suppression: PttAudioSuppression,
            val capture: ClientStreamingDictationCapture?,
        ) : SpeculativeCaptureLifecycle
    }

    private sealed interface CaptureLifecycle {
        val suppression: PttAudioSuppression
        val target: VoiceInputTarget

        data class Preparing(
            val sessionId: String,
            val source: SpeechAudioSource,
            override val target: VoiceInputTarget,
            override val suppression: PttAudioSuppression,
            var streamingCapture: ClientStreamingDictationCapture? = null,
            var completionRequest: PreparationCompletion? = null,
            var preparationJob: Job? = null,
        ) : CaptureLifecycle

        data class Recording(
            val session: ActiveRecordingSession,
            override val target: VoiceInputTarget,
            override val suppression: PttAudioSuppression,
        ) : CaptureLifecycle

        data class Finalizing(
            val recording: Recording,
            var finalizationJob: Job? = null,
        ) : CaptureLifecycle {
            override val target: VoiceInputTarget get() = recording.target
            override val suppression: PttAudioSuppression get() = recording.suppression
        }
    }

    private sealed interface ActiveRecordingSession {
        val sessionId: String

        data class Streaming(
            override val sessionId: String,
            val value: ClientStreamingDictationSession,
            var failureMonitor: Job? = null,
        ) : ActiveRecordingSession

        data class Worker(
            override val sessionId: String,
        ) : ActiveRecordingSession
    }

    private enum class PreparationCompletion {
        CANCEL,
        RELEASE,
    }

    private data class PreparationCleanupResult(
        val ownsLifecycle: Boolean,
        val reportFailure: Boolean,
    )

    private sealed interface PreparedAction {
        data object Recording : PreparedAction

        data object Cancel : PreparedAction

        data class Transcribe(
            val finalizing: CaptureLifecycle.Finalizing,
        ) : PreparedAction
    }

    private sealed interface ReleaseAction {
        data object None : ReleaseAction

        data class AwaitPreparation(
            val streamingCapture: ClientStreamingDictationCapture?,
        ) : ReleaseAction

        data class Transcribe(
            val finalizing: CaptureLifecycle.Finalizing,
        ) : ReleaseAction
    }

    private sealed interface CancelAction {
        data object None : CancelAction

        data class CancelPreparation(
            val preparation: CaptureLifecycle.Preparing,
        ) : CancelAction

        data class CancelRecording(
            val capture: CaptureLifecycle.Recording,
        ) : CancelAction

        data class CancelFinalizing(
            val finalizing: CaptureLifecycle.Finalizing,
        ) : CancelAction
    }

    private class FinalizationHandoff(
        val submit: suspend () -> Unit,
    )

    private companion object {
        const val AVAILABILITY_REFRESH_MILLIS = 5_000L
        const val SUPPRESSION_OPERATION_TIMEOUT_MILLIS = 5_000L
        const val SPECULATIVE_SETUP_TIMEOUT_MILLIS = 15_000L
        const val PREPARATION_TIMEOUT_MILLIS = 15_000L
        const val FINALIZATION_HANDOFF_TIMEOUT_MILLIS = 40_000L
    }
}
