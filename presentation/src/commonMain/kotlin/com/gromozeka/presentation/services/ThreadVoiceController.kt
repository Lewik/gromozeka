package com.gromozeka.presentation.services

import com.gromozeka.client.ThreadVoiceClient
import com.gromozeka.client.ThreadVoiceClientSession
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.LocalizedTextException
import com.gromozeka.presentation.services.translation.localizedText
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.ThreadVoiceSegmentFinalizedEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionStateEvent
import com.gromozeka.shared.uuid.uuid7
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ThreadVoiceTarget(
    val conversationId: Conversation.Id,
    val threadId: Conversation.Thread.Id,
    val agentDefinitionId: AgentDefinition.Id,
    val conversationTitle: String,
    val agentName: String,
)

enum class ThreadVoicePhase { IDLE, STARTING, ACTIVE, STOPPING, STOPPED, CANCELED, FAILED }

data class ThreadVoiceControllerState(
    val phase: ThreadVoicePhase = ThreadVoicePhase.IDLE,
    val target: ThreadVoiceTarget? = null,
    val session: ThreadVoiceSession? = null,
    val audioInputs: List<AudioInput> = emptyList(),
    val unavailableReason: LocalizedText? = localizedText("voice.checkingAvailability"),
    val error: LocalizedText? = null,
    val finalizedSegments: Int = 0,
) {
    val isActive: Boolean get() = phase == ThreadVoicePhase.STARTING || phase == ThreadVoicePhase.ACTIVE || phase == ThreadVoicePhase.STOPPING
}

class ThreadVoiceController(
    private val client: ThreadVoiceClient,
    private val audioStreamer: ClientPcmAudioStreamer,
    private val scope: CoroutineScope,
    availabilityRefreshMillis: Long = FeatureAvailabilityMonitor.DEFAULT_REFRESH_INTERVAL_MILLIS,
    private val isTtsPlaying: () -> Boolean = { false },
) {
    private val lifecycle = Mutex()
    private val mutableState = MutableStateFlow(ThreadVoiceControllerState())
    private val availability = FeatureAvailabilityMonitor(
        initialValue = emptyList<AudioInput>(),
        initialUnavailableReason = localizedText("voice.checkingAvailability"),
        refreshIntervalMillis = availabilityRefreshMillis,
        failureText = { error -> localizedText("voice.availabilityFailed", "error" to error.localizedText()) },
    ) { previousInputs ->
        withTimeoutOrNull(AVAILABILITY_TIMEOUT_MILLIS) {
            val localReason = audioStreamer.unavailableReason
            if (localReason != null) {
                FeatureAvailability(previousInputs, localReason)
            } else {
                FeatureAvailability(
                    value = audioStreamer.availableAudioInputs(),
                    unavailableReason = client.availability().unavailableReason?.localizedText(),
                )
            }
        } ?: error("Thread voice availability check timed out")
    }
    val state: StateFlow<ThreadVoiceControllerState> = mutableState.asStateFlow()
    private var starting: Starting? = null
    private var active: Active? = null

    private suspend fun refreshAvailability(): FeatureAvailability<List<AudioInput>> =
        availability.refreshNow().also(::applyAvailability)

    suspend fun observeAvailability() {
        availability.observe(
            shouldRefresh = { !mutableState.value.isActive },
            onUpdated = ::applyAvailability,
        )
    }

    private fun applyAvailability(observed: FeatureAvailability<List<AudioInput>>) {
        mutableState.update { it.copy(audioInputs = observed.value, unavailableReason = observed.unavailableReason) }
    }

    suspend fun start(target: ThreadVoiceTarget, languages: List<String>) {
        val preparation = lifecycle.withLock {
            check(starting == null && active == null) { "A thread voice session is already active" }
            Starting(ThreadVoiceSession.Id(uuid7()), scope) { attempt ->
                prepare(attempt, target, languages)
            }.also {
                starting = it
                mutableState.value = mutableState.value.copy(
                    phase = ThreadVoicePhase.STARTING,
                    target = target,
                    session = null,
                    error = null,
                    finalizedSegments = 0,
                )
            }
        }
        try {
            preparation.job.start()
            preparation.completion.await()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { cancelCurrentSession(expectedSessionId = preparation.sessionId) }
            throw cancelled
        }
    }

    private suspend fun prepare(
        preparation: Starting,
        target: ThreadVoiceTarget,
        languages: List<String>,
    ) {
        var remote: ThreadVoiceClientSession? = null
        var capture: ClientPcmAudioStreamingSession? = null
        try {
            requireStarting(preparation)
            refreshAvailability().unavailableReason?.let { throw LocalizedTextException(it) }
            requireStarting(preparation)
            check(audioStreamer.requestMicrophonePermission()) { "Microphone permission was denied" }
            requireStarting(preparation)
            val started = withTimeout(START_TIMEOUT_MILLIS) {
                // The timeout can win after Start returns. Keep the handle for cleanup in that case.
                client.start(
                    StartThreadVoiceSessionRequest(
                        sessionId = preparation.sessionId,
                        conversationId = target.conversationId,
                        threadId = target.threadId,
                        agentDefinitionId = target.agentDefinitionId,
                        languages = languages,
                    ),
                ).also { remote = it }
            }
            requireStarting(preparation)
            val startedCapture = audioStreamer.start(scope) { chunk ->
                started.send(if (isTtsPlaying()) chunk.silenced() else chunk)
            }
            capture = startedCapture
            val handle = Active(started, startedCapture)
            val installed = lifecycle.withLock {
                if (starting !== preparation) {
                    false
                } else {
                    starting = null
                    active = handle
                    mutableState.value = mutableState.value.copy(session = started.initialState)
                    observe(handle)
                    true
                }
            }
            if (installed) {
                preparation.completion.complete(Unit)
            } else {
                cleanupPreparedStart(remote, capture)
            }
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                val cancellation = error is CancellationException && error !is TimeoutCancellationException
                val owned = lifecycle.withLock {
                    if (starting !== preparation) {
                        false
                    } else {
                        starting = null
                        mutableState.value = mutableState.value.copy(
                            phase = if (cancellation) ThreadVoicePhase.CANCELED else ThreadVoicePhase.FAILED,
                            error = if (cancellation) null else error.localizedText(),
                        )
                        true
                    }
                }
                cleanupPreparedStart(remote, capture)
                if (owned) {
                    if (cancellation) preparation.completion.complete(Unit)
                    else preparation.completion.completeExceptionally(error)
                }
            }
        }
    }

    private suspend fun requireStarting(preparation: Starting) {
        if (!lifecycle.withLock { starting === preparation }) {
            throw CancellationException("Thread voice start was cancelled")
        }
    }

    private suspend fun cleanupPreparedStart(
        remote: ThreadVoiceClientSession?,
        capture: ClientPcmAudioStreamingSession?,
    ) = withContext(NonCancellable) {
        capture?.let { runCatching { it.cancel() } }
        remote?.let {
            runCatching { withTimeout(CANCEL_TIMEOUT_MILLIS) { it.cancel() } }
            runCatching { it.close() }
        }
    }

    private fun observe(handle: Active) {
        handle.eventJob = scope.launch {
            try {
                handle.remote.events.collect { event ->
                    if (event is ThreadVoiceSessionStateEvent && event.session.isTerminal) {
                        finish(handle, event.session)
                        return@collect
                    }
                    lifecycle.withLock {
                        if (active !== handle) return@withLock
                        mutableState.update { state ->
                            when (event) {
                                is ThreadVoiceSessionStateEvent -> state.copy(
                                    phase = event.session.status.toControllerPhase(),
                                    session = event.session,
                                    error = event.session.failure?.let { LocalizedText.Literal(it.message) },
                                )
                                is ThreadVoiceSegmentFinalizedEvent -> state.copy(
                                    finalizedSegments = state.finalizedSegments + 1,
                                )
                            }
                        }
                    }
                }
                if (!handle.terminal.isCompleted) {
                    fail(handle, IllegalStateException("Thread voice connection ended before a terminal state"))
                }
            } catch (error: Throwable) {
                fail(handle, error)
            }
        }
        handle.failureJob = scope.launch {
            try {
                fail(handle, handle.capture.failure.await())
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Expected when the session reaches a terminal state.
            }
        }
    }

    suspend fun stop() {
        when (val target = lifecycle.withLock {
            starting?.let(::detachStartingLocked) ?: active?.let {
                mutableState.value = mutableState.value.copy(phase = ThreadVoicePhase.STOPPING)
                ControlTarget.Active(it)
            }
        } ?: return) {
            is ControlTarget.Starting -> target.value.cancel()
            is ControlTarget.Active -> stop(target.value)
        }
    }

    private suspend fun stop(handle: Active) {
        try {
            withTimeout(STOP_TIMEOUT_MILLIS) {
                releaseCapture(handle, stop = true)
                handle.remote.stop()
                handle.terminal.await()
            }
        } catch (error: Throwable) {
            fail(handle, error)
            throw error
        }
    }

    fun shutdown() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { cancel() }
    }

    suspend fun cancel() = cancelCurrentSession()

    private suspend fun cancelCurrentSession(expectedSessionId: ThreadVoiceSession.Id? = null) {
        when (val target = lifecycle.withLock {
            val preparation = starting?.takeIf { expectedSessionId == null || it.sessionId == expectedSessionId }
            if (preparation != null) {
                detachStartingLocked(preparation)
            } else {
                active?.takeIf { expectedSessionId == null || it.remote.initialState.id == expectedSessionId }
                    ?.let { ControlTarget.Active(it) }
            }
        } ?: return) {
            is ControlTarget.Starting -> target.value.cancel()
            is ControlTarget.Active -> cancel(target.value)
        }
    }

    private suspend fun cancel(handle: Active) = withContext(NonCancellable) {
        releaseCapture(handle, stop = false)
        val terminal = try {
            withTimeout(CANCEL_TIMEOUT_MILLIS) {
                handle.remote.cancel()
                handle.terminal.await()
            }
        } catch (_: Exception) {
            null
        }
        if (terminal == null) finish(handle, mutableState.value.session?.copy(
            status = ThreadVoiceSession.Status.CANCELED,
            updatedAt = kotlin.time.Clock.System.now(),
        ) ?: handle.remote.initialState.copy(status = ThreadVoiceSession.Status.CANCELED))
    }

    private fun detachStartingLocked(preparation: Starting): ControlTarget.Starting {
        check(starting === preparation) { "Thread voice preparation ownership changed" }
        starting = null
        mutableState.value = mutableState.value.copy(
            phase = ThreadVoicePhase.CANCELED,
            error = null,
        )
        return ControlTarget.Starting(preparation)
    }

    private suspend fun finish(handle: Active, session: ThreadVoiceSession) {
        val owned = lifecycle.withLock {
            if (active !== handle) false else {
                active = null
                mutableState.value = mutableState.value.copy(
                    phase = session.status.toControllerPhase(),
                    session = session,
                    error = session.failure?.let { LocalizedText.Literal(it.message) },
                )
                true
            }
        }
        if (!owned) return
        withContext(NonCancellable) {
            releaseCapture(handle, stop = false)
            runCatching { handle.remote.close() }
            handle.failureJob?.cancel()
            handle.terminal.complete(session)
        }
    }

    private suspend fun fail(handle: Active, error: Throwable) {
        val failed = (mutableState.value.session ?: handle.remote.initialState).copy(
            status = ThreadVoiceSession.Status.FAILED,
            failure = ThreadVoiceSession.Failure(error.message ?: "Voice session failed", retryable = true),
            updatedAt = kotlin.time.Clock.System.now(),
        )
        val owned = lifecycle.withLock {
            if (active !== handle) false else {
                active = null
                mutableState.value = mutableState.value.copy(
                    phase = ThreadVoicePhase.FAILED,
                    session = failed,
                    error = LocalizedText.Literal(error.message ?: "Voice session failed"),
                )
                true
            }
        }
        if (!owned) return
        withContext(NonCancellable) {
            releaseCapture(handle, stop = false)
            runCatching { withTimeout(CANCEL_TIMEOUT_MILLIS) { handle.remote.cancel() } }
            runCatching { handle.remote.close() }
            handle.failureJob?.cancel()
            handle.terminal.complete(failed)
        }
    }

    private suspend fun releaseCapture(handle: Active, stop: Boolean) = handle.cleanup.withLock {
        if (handle.captureReleased) return@withLock
        if (stop) handle.capture.stop() else handle.capture.cancel()
        handle.captureReleased = true
    }

    private companion object {
        const val AVAILABILITY_TIMEOUT_MILLIS = 5_000L
        const val START_TIMEOUT_MILLIS = 30_000L
        const val STOP_TIMEOUT_MILLIS = 15_000L
        const val CANCEL_TIMEOUT_MILLIS = 5_000L
    }

    private class Starting(
        val sessionId: ThreadVoiceSession.Id,
        scope: CoroutineScope,
        prepare: suspend (Starting) -> Unit,
    ) {
        val completion = CompletableDeferred<Unit>()
        val job = scope.launch(start = CoroutineStart.LAZY) { prepare(this@Starting) }.also { preparationJob ->
            preparationJob.invokeOnCompletion { error ->
                if (error != null) completion.completeExceptionally(error)
            }
        }

        fun cancel() {
            completion.complete(Unit)
            job.cancel()
        }
    }

    private sealed interface ControlTarget {
        data class Starting(val value: ThreadVoiceController.Starting) : ControlTarget
        data class Active(val value: ThreadVoiceController.Active) : ControlTarget
    }

    private class Active(
        val remote: ThreadVoiceClientSession,
        val capture: ClientPcmAudioStreamingSession,
        val terminal: CompletableDeferred<ThreadVoiceSession> = CompletableDeferred(),
        val cleanup: Mutex = Mutex(),
        var captureReleased: Boolean = false,
        var eventJob: Job? = null,
        var failureJob: Job? = null,
    )
}

private fun PcmAudioChunk.silenced(): PcmAudioChunk = copy(data = ByteArray(data.size))

private fun ThreadVoiceSession.Status.toControllerPhase(): ThreadVoicePhase = when (this) {
    ThreadVoiceSession.Status.PREPARING -> ThreadVoicePhase.STARTING
    ThreadVoiceSession.Status.ACTIVE -> ThreadVoicePhase.ACTIVE
    ThreadVoiceSession.Status.STOPPING -> ThreadVoicePhase.STOPPING
    ThreadVoiceSession.Status.STOPPED -> ThreadVoicePhase.STOPPED
    ThreadVoiceSession.Status.CANCELED -> ThreadVoicePhase.CANCELED
    ThreadVoiceSession.Status.FAILED -> ThreadVoicePhase.FAILED
}
