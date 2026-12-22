package com.gromozeka.server

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.PcmByteOrder
import com.gromozeka.domain.model.SpeechAvailabilityException
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.repository.ThreadRepository
import com.gromozeka.domain.service.ThreadVoiceSegmentIngressService
import klog.KLoggers
import com.gromozeka.remote.protocol.ServerPayload
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.ThreadVoiceSegmentFinalizedEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionAvailabilityResponse
import com.gromozeka.remote.protocol.ThreadVoiceSessionStartedResponse
import com.gromozeka.remote.protocol.ThreadVoiceSessionStateEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

internal class ThreadVoiceSessionOwner(
    val userId: User.Id,
    val connectionId: String,
) {
    internal val lock = Any()
    internal var closed = false
    internal val canceledStarts = mutableSetOf<ThreadVoiceSession.Id>()

    init {
        require(connectionId.isNotBlank()) { "Thread voice connection id must not be blank" }
    }
}

internal interface ThreadVoiceSessionStageFactory {
    fun availabilityFailure(user: User): SpeechAvailabilityFailure?

    suspend fun open(
        session: ThreadVoiceSession,
        languages: List<String>,
        sonioxEndpointDetectionEnabled: Boolean,
    ): ThreadVoiceSessionStage
}

internal interface ThreadVoiceSessionStage {
    /** Consumes audio until the supplied flow closes and all accepted input has been drained. */
    suspend fun run(
        audio: Flow<PcmAudioChunk>,
        segmentSink: suspend (ThreadVoiceSession.Segment) -> Unit,
    )

    /** Interrupts unfinished provider work. It must not turn cancellation into a successful result. */
    suspend fun cancel()
}

internal class ThreadVoiceSessionStageException(
    message: String,
    val retryable: Boolean,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

@Service
class ThreadVoiceSessionApplicationService internal constructor(
    private val conversations: ConversationRepository,
    private val threads: ThreadRepository,
    private val segmentIngress: ThreadVoiceSegmentIngressService,
    private val stageFactories: ObjectProvider<ThreadVoiceSessionStageFactory>,
    @param:Qualifier("applicationScope") private val scope: CoroutineScope,
) {
    private val log = KLoggers.logger(this)
    private val sessions = ConcurrentHashMap<ThreadVoiceSession.Id, Session>()

    internal fun availability(user: User): ThreadVoiceSessionAvailabilityResponse {
        if (!user.canUseAi) {
            return ThreadVoiceSessionAvailabilityResponse(
                SpeechAvailabilityFailure(
                    SpeechAvailabilityFailure.Code.UNAVAILABLE,
                    diagnostic = "AI access is not allowed for this user",
                ),
            )
        }
        val factory = stageFactories.getIfAvailable()
            ?: return ThreadVoiceSessionAvailabilityResponse(
                SpeechAvailabilityFailure(
                    SpeechAvailabilityFailure.Code.SPEECH_TO_TEXT_DISABLED,
                    diagnostic = "Thread voice transcription is not configured",
                ),
            )
        return ThreadVoiceSessionAvailabilityResponse(factory.availabilityFailure(user))
    }

    internal suspend fun start(
        owner: ThreadVoiceSessionOwner,
        user: User,
        request: StartThreadVoiceSessionRequest,
        eventSink: suspend (ServerPayload) -> Unit,
    ): ThreadVoiceSessionStartedResponse {
        require(owner.userId == user.id) { "Thread voice session owner does not match authenticated user" }
        check(user.canUseAi) { "AI access is not allowed for this user" }
        requireTarget(user, request)
        val factory = stageFactories.getIfAvailable()
            ?: throw SpeechAvailabilityException(
                SpeechAvailabilityFailure(
                    SpeechAvailabilityFailure.Code.SPEECH_TO_TEXT_DISABLED,
                    diagnostic = "Thread voice transcription is not configured",
                ),
            )
        factory.availabilityFailure(user)?.let { throw SpeechAvailabilityException(it) }

        return synchronized(owner.lock) {
            check(!owner.closed) { "Thread voice connection owner is closed" }
            check(!owner.canceledStarts.remove(request.sessionId)) { "Thread voice start was canceled" }
            val session = Session(owner, request, factory, eventSink)
            check(sessions.putIfAbsent(request.sessionId, session) == null) {
                "Thread voice session id is already in use"
            }
            val initial = session.snapshot()
            try {
                check(session.start()) { "Thread voice processing scope is no longer active" }
            } catch (error: Throwable) {
                sessions.remove(request.sessionId, session)
                throw error
            }
            ThreadVoiceSessionStartedResponse(initial)
        }
    }

    internal fun append(
        owner: ThreadVoiceSessionOwner,
        user: User,
        sessionId: ThreadVoiceSession.Id,
        chunk: PcmAudioChunk,
    ): Boolean {
        require(owner.userId == user.id) { "Thread voice session owner does not match authenticated user" }
        return synchronized(owner.lock) {
            if (owner.closed) return@synchronized false
            val session = sessions[sessionId]?.takeIf { it.owner === owner } ?: return@synchronized false
            if (!user.canUseAi) {
                session.fail(ThreadVoiceSessionStageException("AI access is not allowed for this user", retryable = false))
                return@synchronized false
            }
            try {
                session.append(chunk)
            } catch (error: ThreadVoiceSessionStageException) {
                session.fail(error)
                throw error
            }
        }
    }

    internal suspend fun stop(owner: ThreadVoiceSessionOwner, sessionId: ThreadVoiceSession.Id): Boolean {
        val session = synchronized(owner.lock) {
            if (owner.closed) return@synchronized null
            sessions[sessionId]?.takeIf { it.owner === owner }.also {
                if (it == null) recordCanceledStart(owner, sessionId)
            }
        } ?: return false
        return session.stop()
    }

    internal suspend fun cancel(owner: ThreadVoiceSessionOwner, sessionId: ThreadVoiceSession.Id): Boolean {
        val session = synchronized(owner.lock) {
            if (owner.closed) return@synchronized null
            val existing = sessions[sessionId]?.takeIf { it.owner === owner }
            if (existing == null) {
                recordCanceledStart(owner, sessionId)
                null
            } else if (sessions.remove(sessionId, existing)) {
                existing
            } else {
                null
            }
        } ?: return false
        return session.cancel()
    }

    internal suspend fun stopOwnedBy(owner: ThreadVoiceSessionOwner): Int {
        val owned = synchronized(owner.lock) {
            owner.closed = true
            owner.canceledStarts.clear()
            sessions.values.filter { it.owner === owner }.filter { sessions.remove(it.id, it) }
        }
        owned.forEach { it.cancel() }
        return owned.size
    }

    private suspend fun requireTarget(user: User, request: StartThreadVoiceSessionRequest) {
        val conversation = requireNotNull(conversations.findById(request.conversationId)) {
            "Thread voice conversation is unavailable"
        }
        require(Conversation.Participant.User(user.id) in conversation.participants) {
            "Thread voice conversation is unavailable"
        }
        require(Conversation.Participant.Agent(request.agentDefinitionId) in conversation.participants) {
            "Thread voice agent is not connected to the conversation"
        }
        val thread = requireNotNull(threads.findById(request.threadId)) { "Thread voice thread is unavailable" }
        require(thread.conversationId == conversation.id) { "Thread voice thread belongs to another conversation" }
    }

    private fun recordCanceledStart(owner: ThreadVoiceSessionOwner, sessionId: ThreadVoiceSession.Id) {
        // A terminal command may overtake its Start RPC while that RPC is still being authorized.
        if (owner.canceledStarts.size >= MAX_CANCELED_STARTS && sessionId !in owner.canceledStarts) {
            owner.closed = true
            owner.canceledStarts.clear()
            sessions.values.filter { it.owner === owner }.forEach {
                it.fail(IllegalStateException("Thread voice cancellation limit reached; reconnect before starting again"))
            }
            return
        }
        owner.canceledStarts += sessionId
    }

    private inner class Session(
        val owner: ThreadVoiceSessionOwner,
        private val request: StartThreadVoiceSessionRequest,
        private val factory: ThreadVoiceSessionStageFactory,
        private val eventSink: suspend (ServerPayload) -> Unit,
    ) {
        val id: ThreadVoiceSession.Id = request.sessionId
        private val lock = Any()
        private val emitMutex = Mutex()
        private val input = ThreadVoiceAudioInput()
        private val initial = newSnapshot(ThreadVoiceSession.Status.PREPARING)
        private var state = initial
        private lateinit var job: Job

        fun snapshot(): ThreadVoiceSession = synchronized(lock) { state }

        fun start(): Boolean {
            job = scope.launch(start = CoroutineStart.LAZY) { run() }
            return job.start()
        }

        fun append(chunk: PcmAudioChunk): Boolean = synchronized(lock) {
            if (state.status != ThreadVoiceSession.Status.PREPARING && state.status != ThreadVoiceSession.Status.ACTIVE) {
                return@synchronized false
            }
            input.append(chunk)
        }

        suspend fun stop(): Boolean = emitMutex.withLock {
            val changed = synchronized(lock) {
                if (state.status != ThreadVoiceSession.Status.PREPARING && state.status != ThreadVoiceSession.Status.ACTIVE) {
                    return@synchronized null
                }
                state = state.copy(
                    status = ThreadVoiceSession.Status.STOPPING,
                    revision = state.revision + 1,
                    updatedAt = Clock.System.now(),
                )
                input.close()
                state
            } ?: return@withLock false
            emitLocked(changed)
            true
        }

        suspend fun cancel(): Boolean {
            val canceled = synchronized(lock) {
                if (state.isTerminal) return@synchronized null
                state = state.copy(
                    status = ThreadVoiceSession.Status.CANCELED,
                    revision = state.revision + 1,
                    updatedAt = Clock.System.now(),
                )
                input.cancel()
                state
            } ?: return false
            if (::job.isInitialized) job.cancelAndJoin()
            emit(canceled)
            return true
        }

        fun fail(error: Throwable) {
            val failed = synchronized(lock) {
                if (state.isTerminal) return@synchronized null
                state = failedSnapshot(error)
                input.cancel()
                state
            } ?: return
            if (::job.isInitialized) job.cancel(CancellationException(error.message, error))
            scope.launch {
                if (::job.isInitialized) job.join()
                emit(failed)
            }
        }

        private suspend fun run() {
            var stage: ThreadVoiceSessionStage? = null
            try {
                stage = factory.open(
                    initial,
                    request.languages,
                    request.sonioxEndpointDetectionEnabled,
                )
                val active = synchronized(lock) {
                    if (state.status == ThreadVoiceSession.Status.PREPARING) {
                        state = state.copy(
                            status = ThreadVoiceSession.Status.ACTIVE,
                            revision = state.revision + 1,
                            updatedAt = Clock.System.now(),
                        )
                        state
                    } else {
                        null
                    }
                }
                if (active != null) emit(active)

                var nextSegmentSequence = 0
                stage.run(input.flow()) { segment ->
                    require(segment.sessionId == id) { "Thread voice stage emitted a segment for another session" }
                    require(segment.sequenceNumber == nextSegmentSequence) {
                        "Thread voice segment sequence mismatch: expected $nextSegmentSequence, got ${segment.sequenceNumber}"
                    }
                    nextSegmentSequence += 1
                    check(segmentIngress.submit(initial, segment)) {
                        "Thread voice segment was not accepted by Conversation Runtime"
                    }
                    emit(ThreadVoiceSegmentFinalizedEvent(segment))
                }
                val completed = synchronized(lock) {
                    when (state.status) {
                        ThreadVoiceSession.Status.STOPPING -> {
                            state = state.copy(
                                status = ThreadVoiceSession.Status.STOPPED,
                                revision = state.revision + 1,
                                updatedAt = Clock.System.now(),
                            )
                            state
                        }
                        ThreadVoiceSession.Status.CANCELED,
                        ThreadVoiceSession.Status.FAILED,
                        -> null
                        else -> {
                            state = failedSnapshot(IllegalStateException("Thread voice stage ended before stop"))
                            state
                        }
                    }
                }
                if (completed != null) emit(completed)
            } catch (error: CancellationException) {
                runCatching { stage?.cancel() }
                throw error
            } catch (error: Throwable) {
                runCatching { stage?.cancel() }
                val failed = synchronized(lock) {
                    if (state.isTerminal) null else {
                        state = failedSnapshot(error)
                        state
                    }
                }
                input.cancel()
                if (failed != null) emit(failed)
            } finally {
                sessions.remove(id, this)
                input.cancel()
            }
        }

        private fun newSnapshot(status: ThreadVoiceSession.Status): ThreadVoiceSession {
            val now = Clock.System.now()
            return ThreadVoiceSession(
                id = id,
                conversationId = request.conversationId,
                threadId = request.threadId,
                agentDefinitionId = request.agentDefinitionId,
                ownerUserId = owner.userId,
                status = status,
                revision = 0,
                createdAt = now,
                updatedAt = now,
            )
        }

        private fun failedSnapshot(error: Throwable): ThreadVoiceSession {
            val retryable = (error as? ThreadVoiceSessionStageException)?.retryable ?: false
            val message = error.message?.take(ThreadVoiceSession.Failure.MAX_FAILURE_LENGTH)?.takeIf(String::isNotBlank)
                ?: "Thread voice session failed"
            return state.copy(
                status = ThreadVoiceSession.Status.FAILED,
                revision = state.revision + 1,
                updatedAt = Clock.System.now(),
                failure = ThreadVoiceSession.Failure(message, retryable),
            )
        }

        private suspend fun emit(snapshot: ThreadVoiceSession) {
            emit(ThreadVoiceSessionStateEvent(snapshot))
        }

        private suspend fun emit(payload: ServerPayload) {
            emitMutex.withLock { emitLocked(payload) }
        }

        private suspend fun emitLocked(snapshot: ThreadVoiceSession) {
            emitLocked(ThreadVoiceSessionStateEvent(snapshot))
        }

        private suspend fun emitLocked(payload: ServerPayload) {
            try {
                eventSink(payload)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.warn(error) { "Failed to emit thread voice event: session=$id type=${payload::class.simpleName}" }
            }
        }
    }

    private class ThreadVoiceAudioInput {
        private val lock = Any()
        private val channel = Channel<PcmAudioChunk>(Channel.UNLIMITED)
        private var expectedSequenceNumber = 0
        private var format: AudioFormat? = null
        private var bufferedBytes = 0L
        private var closed = false

        fun append(chunk: PcmAudioChunk): Boolean = synchronized(lock) {
            check(!closed) { "Thread voice audio input is closed" }
            require(chunk.sequenceNumber == expectedSequenceNumber) {
                "Thread voice PCM sequence mismatch: expected $expectedSequenceNumber, got ${chunk.sequenceNumber}"
            }
            val observed = AudioFormat(chunk.sampleRate, chunk.channels, chunk.bitsPerSample, chunk.byteOrder)
            val expected = format
            require(expected == null || observed == expected) { "Thread voice PCM format changed during a session" }
            format = observed
            val bytesPerSecond = observed.bytesPerSecond
            require(chunk.data.size.toLong() <= bytesPerSecond) {
                "Thread voice PCM chunks must not exceed one second of audio"
            }
            if (bufferedBytes + chunk.data.size > bytesPerSecond * MAX_BUFFERED_AUDIO_SECONDS) {
                throw ThreadVoiceSessionStageException(
                    "Thread voice audio buffer exceeded $MAX_BUFFERED_AUDIO_SECONDS seconds",
                    retryable = true,
                )
            }
            check(channel.trySend(chunk).isSuccess) { "Thread voice audio input rejected a chunk" }
            expectedSequenceNumber += 1
            bufferedBytes += chunk.data.size
            true
        }

        fun close() = synchronized(lock) {
            if (!closed) {
                closed = true
                channel.close()
            }
        }

        fun cancel() = synchronized(lock) {
            if (!closed) closed = true
            channel.cancel()
        }

        fun flow(): Flow<PcmAudioChunk> = flow {
            for (chunk in channel) {
                try {
                    emit(chunk)
                } finally {
                    synchronized(lock) { bufferedBytes -= chunk.data.size }
                }
            }
        }

        private data class AudioFormat(
            val sampleRate: Int,
            val channels: Int,
            val bitsPerSample: Int,
            val byteOrder: PcmByteOrder,
        ) {
            init {
                require(sampleRate in 8_000..192_000) { "Unsupported thread voice PCM sample rate" }
                require(channels in 1..2) { "Unsupported thread voice PCM channel count" }
                require(bitsPerSample == 16) { "Thread voice PCM must use signed 16-bit samples" }
            }

            val bytesPerSecond: Long = sampleRate.toLong() * channels * (bitsPerSample / 8)
        }
    }

    private companion object {
        const val MAX_CANCELED_STARTS = 1_024
        const val MAX_BUFFERED_AUDIO_SECONDS = 60L
    }
}
