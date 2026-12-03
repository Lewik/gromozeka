package com.gromozeka.presentation.services

import com.gromozeka.client.RealtimeTranscriptionClient
import com.gromozeka.client.RealtimeTranscriptionRemoteSession
import com.gromozeka.domain.service.LiveTranscriptionException
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.LocalizedTextException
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
import kotlinx.coroutines.cancelAndJoin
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

    suspend fun start(
        scope: CoroutineScope,
        sessionId: String,
        languages: List<String>,
    ): ClientStreamingDictationSession
}

class ClientStreamingDictationService(
    private val client: RealtimeTranscriptionClient,
    private val audioStreamer: ClientPcmAudioStreamer,
) : StreamingDictationService {
    override val unavailableReason: LocalizedText? get() = audioStreamer.unavailableReason

    override suspend fun start(
        scope: CoroutineScope,
        sessionId: String,
        languages: List<String>,
    ): ClientStreamingDictationSession {
        unavailableReason?.let { throw LocalizedTextException(it) }
        val remote = withTimeout(CONNECTION_TIMEOUT_MILLIS) {
            client.start(
                languages = languages,
                resultMode = RealtimeTranscriptionResultMode.COMPLETE_TRANSCRIPT,
                sessionId = sessionId,
            )
        }
        val ready = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val failure = CompletableDeferred<Throwable>()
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
                if (!cancelRequested.isCompleted) recordFailure(error, failure, ready)
            } catch (error: Throwable) {
                recordFailure(error, failure, ready)
            }
        }

        var audio: ClientPcmAudioStreamingSession? = null
        try {
            withTimeout(CONNECTION_TIMEOUT_MILLIS) {
                select<Unit> {
                    ready.onAwait { }
                    failure.onAwait { throw it }
                }
            }
            audio = audioStreamer.start(scope) { remote.sendAudioChunk(it) }
            val audioSession = audio
            val audioFailureMonitor = scope.launch {
                failure.complete(audioSession.failure.await())
            }
            return StreamingSession(
                scope = scope,
                remote = remote,
                audio = audioSession,
                reader = reader,
                audioFailureMonitor = audioFailureMonitor,
                failure = failure,
                stopped = stopped,
                finishRequested = finishRequested,
                cancelRequested = cancelRequested,
                completedTranscript = completedTranscript,
            )
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                cancelRequested.complete(Unit)
                audio?.cancel()
                reader.cancelAndJoin()
                withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { remote.close() }
            }
            throw error
        }
    }

    private class StreamingSession(
        private val scope: CoroutineScope,
        private val remote: RealtimeTranscriptionRemoteSession,
        private val audio: ClientPcmAudioStreamingSession,
        private val reader: Job,
        private val audioFailureMonitor: Job,
        override val failure: Deferred<Throwable>,
        private val stopped: Deferred<Unit>,
        private val finishRequested: CompletableDeferred<Unit>,
        private val cancelRequested: CompletableDeferred<Unit>,
        private val completedTranscript: Deferred<String>,
    ) : ClientStreamingDictationSession {
        override val sessionId: String = remote.sessionId
        private val lifecycleMutex = Mutex()
        private var closed = false

        override suspend fun stopAndTranscribe(): Deferred<String> = lifecycleMutex.withLock {
            check(!closed) { "Streaming dictation session is already closed" }
            closed = true
            finishRequested.complete(Unit)
            val result = CompletableDeferred<String>()
            try {
                audio.stop()
                if (failure.isCompleted) throw failure.await()
                remote.stop()
            } catch (error: Throwable) {
                runCatching { cleanup() }
                result.completeExceptionally(error)
                return@withLock result
            }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var text: String? = null
                var terminalFailure: Throwable? = null
                try {
                    text = withTimeout(FINISH_TIMEOUT_MILLIS) {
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
                runCatching { cleanup() }.onFailure { cleanupFailure ->
                    if (terminalFailure == null) terminalFailure = cleanupFailure
                }
                val finalFailure = terminalFailure
                if (finalFailure == null) result.complete(requireNotNull(text))
                else result.completeExceptionally(finalFailure)
            }
            result
        }

        override suspend fun cancel() = lifecycleMutex.withLock {
            if (closed) return@withLock
            closed = true
            cleanup()
        }

        private suspend fun cleanup() = withContext(NonCancellable) {
            cancelRequested.complete(Unit)
            audioFailureMonitor.cancelAndJoin()
            audio.cancel()
            reader.cancelAndJoin()
            withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { remote.close() }
        }
    }

    private companion object {
        const val CONNECTION_TIMEOUT_MILLIS = 25_000L
        const val FINISH_TIMEOUT_MILLIS = 20_000L
        const val CLOSE_TIMEOUT_MILLIS = 3_000L
    }
}

interface ClientStreamingDictationSession {
    val sessionId: String
    val failure: Deferred<Throwable>
    suspend fun stopAndTranscribe(): Deferred<String>
    suspend fun cancel()
}

private fun requireSession(remote: RealtimeTranscriptionRemoteSession, eventSessionId: String) {
    check(eventSessionId == remote.sessionId) { "Realtime transcription session mismatch" }
}

private fun recordFailure(
    error: Throwable,
    failure: CompletableDeferred<Throwable>,
    ready: CompletableDeferred<Unit>,
) {
    failure.complete(error)
    ready.completeExceptionally(error)
}
