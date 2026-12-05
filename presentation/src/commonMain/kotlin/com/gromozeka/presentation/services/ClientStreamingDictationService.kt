package com.gromozeka.presentation.services

import com.gromozeka.client.RealtimeTranscriptionClient
import com.gromozeka.client.RealtimeTranscriptionRemoteSession
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.service.LiveTranscriptionException
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.LocalizedTextException
import com.gromozeka.presentation.services.translation.localizedText
import com.gromozeka.remote.protocol.LiveInterpreterFailedEvent
import com.gromozeka.remote.protocol.LiveInterpreterNativeTranslationEvent
import com.gromozeka.remote.protocol.LiveInterpreterStatusEvent
import com.gromozeka.remote.protocol.LiveInterpreterStoppedEvent
import com.gromozeka.remote.protocol.LiveInterpreterTranscriptEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionCompletedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

interface StreamingDictationService {
    val unavailableReason: LocalizedText?

    suspend fun remoteUnavailableReason(): LocalizedText? = null
    suspend fun isMicrophonePermissionGranted(): Boolean = true
    suspend fun requestMicrophonePermission(): Boolean = true
    suspend fun startCapture(scope: CoroutineScope): ClientStreamingDictationCapture
}

interface ClientStreamingDictationCapture {
    val failure: Deferred<Throwable>
    suspend fun confirm(sessionId: String, languages: List<String>): ClientStreamingDictationSession
    suspend fun stop()
    suspend fun cancel()
}

interface ClientStreamingDictationSession {
    val sessionId: String
    val failure: Deferred<Throwable>
    suspend fun stopAndTranscribe(): Deferred<String>
    suspend fun cancel()
}

class ClientStreamingDictationService(
    private val client: RealtimeTranscriptionClient,
    private val audioStreamer: ClientPcmAudioStreamer,
) : StreamingDictationService {
    override val unavailableReason: LocalizedText? get() = audioStreamer.unavailableReason

    override suspend fun remoteUnavailableReason(): LocalizedText? =
        client.unavailableReason()?.localizedText()

    override suspend fun isMicrophonePermissionGranted(): Boolean =
        audioStreamer.isMicrophonePermissionGranted()

    override suspend fun requestMicrophonePermission(): Boolean =
        audioStreamer.requestMicrophonePermission()

    override suspend fun startCapture(scope: CoroutineScope): ClientStreamingDictationCapture {
        unavailableReason?.let { throw LocalizedTextException(it) }
        val spool = PcmAudioSpool()
        val failure = CompletableDeferred<Throwable>()
        val audio = audioStreamer.start(scope, spool::append)
        val audioFailureMonitor = scope.launch {
            val error = awaitFailure(audio.failure)
            if (failure.complete(error)) spool.fail(error)
        }
        return Capture(scope, audio, audioFailureMonitor, spool, failure)
    }

    private inner class Capture(
        private val scope: CoroutineScope,
        private val audio: ClientPcmAudioStreamingSession,
        private val audioFailureMonitor: Job,
        private val spool: PcmAudioSpool,
        override val failure: CompletableDeferred<Throwable>,
    ) : ClientStreamingDictationCapture {
        private val lifecycleMutex = Mutex()
        private val cancelCompleted = CompletableDeferred<Unit>()
        private var confirmed = false
        private var stopped = false
        private var cancelled = false
        private var cancelFailure: Throwable? = null

        override suspend fun confirm(
            sessionId: String,
            languages: List<String>,
        ): ClientStreamingDictationSession {
            lifecycleMutex.withLock {
                check(!confirmed) { "Streaming dictation capture is already confirmed" }
                check(!cancelled) { "Streaming dictation capture is cancelled" }
                confirmed = true
            }
            return try {
                if (failure.isCompleted) throw failure.await()
                openRemoteSession(scope, this, spool, sessionId, languages)
            } catch (error: Throwable) {
                cancel()
                throw error
            }
        }

        override suspend fun stop() {
            val shouldStop = lifecycleMutex.withLock {
                if (stopped || cancelled) false else {
                    stopped = true
                    true
                }
            }
            if (!shouldStop) return

            var stopFailure: Throwable? = null
            try {
                withTimeout(CAPTURE_STOP_TIMEOUT_MILLIS) { audio.stop() }
            } catch (error: Throwable) {
                stopFailure = error
                if (error !is CancellationException || error is TimeoutCancellationException) {
                    withContext(NonCancellable) { recordFailure(error) }
                }
            } finally {
                withContext(NonCancellable) { spool.close() }
            }
            stopFailure?.let { throw it }
        }

        override suspend fun cancel() {
            val ownsCancellation = lifecycleMutex.withLock {
                if (cancelled) false else {
                    cancelled = true
                    true
                }
            }
            if (!ownsCancellation) {
                cancelCompleted.await()
                cancelFailure?.let { throw it }
                return
            }

            var terminalFailure: Throwable? = null
            try {
                withContext(NonCancellable) {
                    runCatching { audioFailureMonitor.cancelAndJoin() }
                        .onFailure { if (terminalFailure == null) terminalFailure = it }
                    runCatching { audio.cancel() }
                        .onFailure { if (terminalFailure == null) terminalFailure = it }
                    runCatching { spool.cancel() }
                        .onFailure { if (terminalFailure == null) terminalFailure = it }
                }
            } finally {
                cancelFailure = terminalFailure
                cancelCompleted.complete(Unit)
            }
            terminalFailure?.let { throw it }
        }

        suspend fun recordFailure(error: Throwable) {
            if (failure.complete(error)) spool.fail(error)
        }
    }

    private suspend fun openRemoteSession(
        scope: CoroutineScope,
        capture: Capture,
        spool: PcmAudioSpool,
        sessionId: String,
        languages: List<String>,
    ): ClientStreamingDictationSession {
        val remote = withTimeout(CONNECTION_TIMEOUT_MILLIS) {
            client.start(
                languages = languages,
                resultMode = RealtimeTranscriptionResultMode.COMPLETE_TRANSCRIPT,
                sessionId = sessionId,
            )
        }
        val ready = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val finishRequested = CompletableDeferred<Unit>()
        val cancelRequested = CompletableDeferred<Unit>()
        val completedTranscript = CompletableDeferred<String>()
        val reader = scope.launch {
            try {
                remote.events.collect { event ->
                    when (event) {
                        is LiveInterpreterStatusEvent -> {
                            requireSession(remote, event.sessionId)
                            if (event.messageKey == "interpreter.status.listening") ready.complete(Unit)
                        }

                        is LiveInterpreterTranscriptEvent ->
                            error("Complete realtime transcription returned a segment event")

                        is RealtimeTranscriptionCompletedEvent -> {
                            requireSession(remote, event.sessionId)
                            check(completedTranscript.complete(event.text)) {
                                "Complete realtime transcript was delivered twice"
                            }
                        }

                        is LiveInterpreterFailedEvent -> {
                            requireSession(remote, event.sessionId)
                            throw LiveTranscriptionException(event.message, event.retryable)
                        }

                        is LiveInterpreterStoppedEvent -> {
                            requireSession(remote, event.sessionId)
                            check(finishRequested.isCompleted || cancelRequested.isCompleted) {
                                "Realtime transcription stopped before dictation finished"
                            }
                            check(cancelRequested.isCompleted || completedTranscript.isCompleted) {
                                "Realtime transcription stopped without a complete transcript"
                            }
                            stopped.complete(Unit)
                        }

                        is LiveInterpreterNativeTranslationEvent ->
                            error("Streaming dictation did not request native translation")

                        else -> error("Unexpected realtime transcription event: ${event::class.simpleName}")
                    }
                }
                check(stopped.isCompleted || cancelRequested.isCompleted) {
                    "Realtime transcription connection ended without a stop event"
                }
            } catch (error: CancellationException) {
                if (!cancelRequested.isCompleted) {
                    capture.recordFailure(error)
                    ready.completeExceptionally(error)
                }
            } catch (error: Throwable) {
                capture.recordFailure(error)
                ready.completeExceptionally(error)
            }
        }

        var sender: Job? = null
        try {
            withTimeout(CONNECTION_TIMEOUT_MILLIS) {
                select<Unit> {
                    ready.onAwait { }
                    capture.failure.onAwait { throw it }
                }
            }
            sender = scope.launch {
                try {
                    spool.drain(remote::sendAudioChunk)
                } catch (error: CancellationException) {
                    if (!cancelRequested.isCompleted) capture.recordFailure(error)
                } catch (error: Throwable) {
                    capture.recordFailure(error)
                }
            }
            return StreamingSession(
                scope = scope,
                capture = capture,
                remote = remote,
                reader = reader,
                sender = sender,
                failure = capture.failure,
                stopped = stopped,
                finishRequested = finishRequested,
                cancelRequested = cancelRequested,
                completedTranscript = completedTranscript,
            )
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                cancelRequested.complete(Unit)
                sender?.cancelAndJoin()
                reader.cancelAndJoin()
                withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { remote.close() }
            }
            throw error
        }
    }

    private class StreamingSession(
        private val scope: CoroutineScope,
        private val capture: ClientStreamingDictationCapture,
        private val remote: RealtimeTranscriptionRemoteSession,
        private val reader: Job,
        private val sender: Job,
        override val failure: Deferred<Throwable>,
        private val stopped: Deferred<Unit>,
        private val finishRequested: CompletableDeferred<Unit>,
        private val cancelRequested: CompletableDeferred<Unit>,
        private val completedTranscript: Deferred<String>,
    ) : ClientStreamingDictationSession {
        override val sessionId: String = remote.sessionId
        private val lifecycleMutex = Mutex()
        private val cleanupMutex = Mutex()
        private val cleanupCompleted = CompletableDeferred<Unit>()
        private val captureReleased = CompletableDeferred<Unit>()
        private var state = SessionState.OPEN
        private var finalizer: Job? = null
        private var cleanupStarted = false
        private var cleanupFailure: Throwable? = null

        override suspend fun stopAndTranscribe(): Deferred<String> {
            val result = CompletableDeferred<String>()
            lifecycleMutex.withLock {
                check(state == SessionState.OPEN) { "Streaming dictation session is already closed" }
                state = SessionState.FINISHING
                finishRequested.complete(Unit)
                val job = scope.launch(start = CoroutineStart.LAZY) { finish(result) }
                finalizer = job
                job.start()
            }
            captureReleased.await()
            return result
        }

        override suspend fun cancel() {
            val (job, ownsCancellation) = lifecycleMutex.withLock {
                when (state) {
                    SessionState.OPEN -> {
                        state = SessionState.CLOSED
                        null to true
                    }
                    SessionState.FINISHING -> {
                        state = SessionState.CLOSED
                        finalizer to true
                    }
                    SessionState.CLOSED -> null to false
                }
            }
            if (ownsCancellation) {
                cancelRequested.complete(Unit)
                job?.cancel(CancellationException("Streaming dictation finalization cancelled"))
                job?.join()
            }
            withContext(NonCancellable) { cleanupOnce() }
        }

        private suspend fun finish(result: CompletableDeferred<String>) {
            var text: String? = null
            var terminalFailure: Throwable? = null
            try {
                text = withTimeout(FINISH_TIMEOUT_MILLIS) {
                    capture.stop()
                    captureReleased.complete(Unit)
                    sender.join()
                    if (failure.isCompleted) throw failure.await()
                    remote.stop()
                    select<Unit> {
                        stopped.onAwait { }
                        failure.onAwait { throw it }
                    }
                    reader.join()
                    completedTranscript.await()
                }
            } catch (error: Throwable) {
                terminalFailure = error
            }
            withContext(NonCancellable) {
                runCatching { cleanupOnce() }.onFailure { error ->
                    if (terminalFailure == null) terminalFailure = error
                }
                lifecycleMutex.withLock {
                    state = SessionState.CLOSED
                    finalizer = null
                }
            }
            val finalFailure = terminalFailure
            if (finalFailure == null) result.complete(requireNotNull(text))
            else result.completeExceptionally(finalFailure)
        }

        private suspend fun cleanupOnce() {
            val ownsCleanup = cleanupMutex.withLock {
                if (cleanupStarted) false else {
                    cleanupStarted = true
                    true
                }
            }
            if (!ownsCleanup) {
                cleanupCompleted.await()
                cleanupFailure?.let { throw it }
                return
            }

            var terminalFailure: Throwable? = null
            try {
                withContext(NonCancellable) {
                    val cancelRemote = cancelRequested.isCompleted || !stopped.isCompleted
                    sender.cancel()
                    runCatching { capture.cancel() }
                        .onSuccess { captureReleased.complete(Unit) }
                        .onFailure { error ->
                            captureReleased.completeExceptionally(error)
                            if (terminalFailure == null) terminalFailure = error
                        }
                    runCatching { sender.join() }
                        .onFailure { if (terminalFailure == null) terminalFailure = it }
                    runCatching { reader.cancelAndJoin() }
                        .onFailure { if (terminalFailure == null) terminalFailure = it }
                    if (cancelRemote) {
                        runCatching { withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { remote.cancel() } }
                            .onFailure { if (terminalFailure == null) terminalFailure = it }
                    }
                    runCatching { withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { remote.close() } }
                        .onFailure { if (terminalFailure == null) terminalFailure = it }
                }
            } finally {
                cleanupFailure = terminalFailure
                cleanupCompleted.complete(Unit)
            }
            terminalFailure?.let { throw it }
        }

        private enum class SessionState {
            OPEN,
            FINISHING,
            CLOSED,
        }
    }

    private companion object {
        const val CONNECTION_TIMEOUT_MILLIS = 25_000L
        const val CAPTURE_STOP_TIMEOUT_MILLIS = 10_000L
        const val FINISH_TIMEOUT_MILLIS = 35_000L
        const val CLOSE_TIMEOUT_MILLIS = 3_000L
    }
}

private class PcmAudioSpool(
    private val maximumBufferedBytes: Long = MAXIMUM_BUFFERED_BYTES,
) {
    private val channel = Channel<PcmAudioChunk>(Channel.UNLIMITED)
    private val mutex = Mutex()
    private var bufferedBytes = 0L
    private var closed = false

    suspend fun append(chunk: PcmAudioChunk) = mutex.withLock {
        check(!closed) { "PCM spool is closed" }
        val nextBufferedBytes = bufferedBytes + chunk.data.size
        if (nextBufferedBytes > maximumBufferedBytes) {
            throw LiveTranscriptionException(
                "Streaming dictation audio spool exceeded $MAXIMUM_BUFFERED_SECONDS seconds",
                retryable = true,
            )
        }
        check(channel.trySend(chunk).isSuccess) { "PCM spool rejected audio while open" }
        bufferedBytes = nextBufferedBytes
    }

    suspend fun drain(send: suspend (PcmAudioChunk) -> Unit) {
        for (chunk in channel) {
            mutex.withLock {
                bufferedBytes -= chunk.data.size
                check(bufferedBytes >= 0) { "PCM spool byte accounting became negative" }
            }
            send(chunk)
        }
    }

    suspend fun close() = mutex.withLock {
        if (closed) return@withLock
        closed = true
        channel.close()
    }

    suspend fun fail(error: Throwable) = mutex.withLock {
        if (closed) return@withLock
        closed = true
        channel.close(error)
    }

    suspend fun cancel() = mutex.withLock {
        closed = true
        bufferedBytes = 0
        channel.cancel(CancellationException("Streaming dictation audio spool cancelled"))
    }

    private companion object {
        const val MAXIMUM_BUFFERED_SECONDS = 60
        const val PCM_BYTES_PER_SECOND = 16_000 * 1 * 2
        const val MAXIMUM_BUFFERED_BYTES = MAXIMUM_BUFFERED_SECONDS.toLong() * PCM_BYTES_PER_SECOND
    }
}

private suspend fun awaitFailure(failure: Deferred<Throwable>): Throwable =
    try {
        failure.await()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        error
    }

private fun requireSession(remote: RealtimeTranscriptionRemoteSession, eventSessionId: String) {
    check(eventSessionId == remote.sessionId) { "Realtime transcription session mismatch" }
}
