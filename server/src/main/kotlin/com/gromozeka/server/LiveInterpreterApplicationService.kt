package com.gromozeka.server

import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.SpeechAvailabilityFailure.Code
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.LiveTranscriptionEvent
import com.gromozeka.domain.service.LiveTranscriptionException
import com.gromozeka.domain.service.LiveTranscriptionProvider
import com.gromozeka.domain.service.LiveTranscriptionSession
import com.gromozeka.domain.service.LiveTranscriptionTurnDetection
import com.gromozeka.remote.protocol.CancelLiveInterpreterCommand
import com.gromozeka.remote.protocol.LiveInterpreterAudioChunkCommand
import com.gromozeka.remote.protocol.LiveInterpreterFailedEvent
import com.gromozeka.remote.protocol.LiveInterpreterNativeTranslationEvent
import com.gromozeka.remote.protocol.LiveInterpreterStartedResponse
import com.gromozeka.remote.protocol.LiveInterpreterStatusEvent
import com.gromozeka.remote.protocol.LiveInterpreterStoppedEvent
import com.gromozeka.remote.protocol.LiveInterpreterTranscriptEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionAvailabilityResponse
import com.gromozeka.remote.protocol.RealtimeTranscriptionCompletedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.PcmByteOrder
import com.gromozeka.remote.protocol.ServerPayload
import com.gromozeka.remote.protocol.StartLiveInterpreterRequest
import com.gromozeka.remote.protocol.StopLiveInterpreterCommand
import com.gromozeka.shared.audio.SpeechPcmWav
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

internal class LiveInterpreterSessionOwner(val userId: User.Id, val connectionId: String) {
    internal val lock = Any()
    internal var closed = false
    internal val canceledStarts = mutableSetOf<String>()

    init {
        require(connectionId.isNotBlank()) { "Live connection id must not be blank" }
    }
}

@Service
class LiveInterpreterApplicationService(
    private val transcriptionProvider: LiveTranscriptionProvider,
    private val aiConfigurationProvider: AiConfigurationProvider,
    @param:Qualifier("applicationScope") private val scope: CoroutineScope,
) {
    private val log = KLoggers.logger(this)
    private val sessions = ConcurrentHashMap<String, Session>()

    internal fun availability(user: User): RealtimeTranscriptionAvailabilityResponse {
        if (!user.canUseAi) {
            return RealtimeTranscriptionAvailabilityResponse(
                SpeechAvailabilityFailure(Code.UNAVAILABLE, diagnostic = "AI access is not allowed for this user"),
            )
        }
        val selection = try {
            aiConfigurationProvider.runtimeSelectionFor(AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION)
        } catch (error: Exception) {
            return RealtimeTranscriptionAvailabilityResponse(
                SpeechAvailabilityFailure(Code.SPEECH_TO_TEXT_DISABLED, diagnostic = error.message),
            )
        }
        return RealtimeTranscriptionAvailabilityResponse(transcriptionProvider.availabilityFailure(selection))
    }

    internal fun start(
        owner: LiveInterpreterSessionOwner,
        user: User,
        request: StartLiveInterpreterRequest,
        eventSink: suspend (ServerPayload) -> Unit,
    ): LiveInterpreterStartedResponse {
        require(owner.userId == user.id) { "Live session owner does not match authenticated user" }
        check(user.canUseAi) { "AI access is not allowed for this user" }
        return synchronized(owner.lock) {
            check(!owner.closed) { "Live connection owner is closed" }
            check(!owner.canceledStarts.remove(request.sessionId)) { "Live start was canceled" }
            val session = Session(owner, request, eventSink)
            check(sessions.putIfAbsent(request.sessionId, session) == null) { "Live session id is already in use" }
            try {
                check(session.start()) { "Live processing scope is no longer active" }
            } catch (error: Throwable) {
                sessions.remove(request.sessionId, session)
                throw error
            }
            LiveInterpreterStartedResponse(request.sessionId)
        }
    }

    internal fun append(
        owner: LiveInterpreterSessionOwner,
        user: User,
        command: LiveInterpreterAudioChunkCommand,
    ): Boolean {
        require(owner.userId == user.id) { "Live session owner does not match authenticated user" }
        return synchronized(owner.lock) {
            if (owner.closed) return@synchronized false
            val session = sessions[command.sessionId]?.takeIf { it.owner === owner } ?: return@synchronized false
            if (!user.canUseAi) {
                session.abort(LiveTranscriptionException("AI access is not allowed for this user", retryable = false))
                return@synchronized false
            }
            session.append(command.chunk)
        }
    }

    internal fun stop(owner: LiveInterpreterSessionOwner, command: StopLiveInterpreterCommand): Boolean = synchronized(owner.lock) {
        if (owner.closed) return@synchronized false
        val session = sessions[command.sessionId]?.takeIf { it.owner === owner }
        if (session != null) return@synchronized session.stop()

        recordCanceledStart(owner, command.sessionId)
        false
    }

    internal suspend fun cancel(owner: LiveInterpreterSessionOwner, command: CancelLiveInterpreterCommand): Boolean {
        val session = synchronized(owner.lock) {
            if (owner.closed) return@synchronized null
            val existing = sessions[command.sessionId]?.takeIf { it.owner === owner }
            if (existing == null) {
                recordCanceledStart(owner, command.sessionId)
                null
            } else if (sessions.remove(command.sessionId, existing)) {
                existing
            } else {
                null
            }
        } ?: return false
        session.cancel()
        return true
    }

    private fun recordCanceledStart(owner: LiveInterpreterSessionOwner, sessionId: String) {
        // A terminal command may overtake its Start RPC while that RPC is still being authorized.
        if (owner.canceledStarts.size >= 1_024 && sessionId !in owner.canceledStarts) {
            owner.closed = true
            owner.canceledStarts.clear()
            sessions.values.filter { it.owner === owner }.forEach {
                it.abort(LiveTranscriptionException("Live cancellation limit reached; reconnect the client to start again", retryable = false))
            }
            return
        }
        owner.canceledStarts += sessionId
    }

    internal suspend fun stopOwnedBy(owner: LiveInterpreterSessionOwner): Int {
        val owned = synchronized(owner.lock) {
            owner.closed = true
            owner.canceledStarts.clear()
            sessions.values.filter { it.owner === owner }.filter { sessions.remove(it.id, it) }
        }
        owned.forEach { it.cancel() }
        return owned.size
    }

    private inner class Session(
        val owner: LiveInterpreterSessionOwner,
        val request: StartLiveInterpreterRequest,
        private val eventSink: suspend (ServerPayload) -> Unit,
    ) {
        val id = request.sessionId
        private val input = LivePcmAudioSpool()
        private val accepting = AtomicBoolean(true)
        private val listening = AtomicBoolean(false)
        private val inputFailure = AtomicReference<Exception?>(null)
        private val emitMutex = Mutex()
        private lateinit var job: Job

        fun start(): Boolean {
            job = scope.launch(start = CoroutineStart.LAZY) { run() }
            return job.start()
        }

        fun abort(error: Exception) {
            if (inputFailure.compareAndSet(null, error)) {
                accepting.set(false)
                job.cancel()
            }
        }

        fun append(chunk: PcmAudioChunk): Boolean {
            if (!accepting.get()) return false
            if (chunk.data.size > 32_000) {
                abort(IllegalArgumentException("Live microphone chunks must not exceed one second of PCM audio"))
                return false
            }
            return enqueue(chunk)
        }

        private fun enqueue(value: PcmAudioChunk): Boolean {
            if (!accepting.get()) return false
            return when (input.tryAppend(value)) {
                LivePcmAudioSpool.AppendResult.ACCEPTED -> true
                LivePcmAudioSpool.AppendResult.CLOSED -> false
                LivePcmAudioSpool.AppendResult.OVERFLOW -> {
                    abort(LiveTranscriptionException(
                        "Live audio buffer exceeded $LIVE_AUDIO_BUFFER_SECONDS seconds; some audio was lost",
                        retryable = true,
                    ))
                    false
                }
            }
        }

        fun stop(): Boolean {
            if (!accepting.compareAndSet(true, false)) return false
            input.close()
            if (!listening.get()) {
                sessions.remove(id, this)
                job.cancel()
            }
            return true
        }

        suspend fun cancel() {
            accepting.set(false)
            input.cancel()
            job.cancelAndJoin()
        }

        private suspend fun emit(payload: ServerPayload) = emitMutex.withLock { eventSink(payload) }

        private suspend fun run() {
            var upstream: LiveTranscriptionSession? = null
            var outcome = AiAdmissionOutcome.CANCELLED
            var failure: Exception? = null
            try {
                val selection = request.transcriptionRuntimeSelection
                    ?: aiConfigurationProvider.runtimeSelectionFor(AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION)
                val connection = transcriptionProvider.open(
                    owner.userId.value,
                    selection,
                    request.languages,
                    request.nativeTranslationLanguage,
                    request.sonioxEndpointDetectionEnabled,
                )
                upstream = connection
                listening.set(true)
                if (!accepting.get()) return
                emit(LiveInterpreterStatusEvent(id, "interpreter.status.listening"))
                coroutineScope {
                    val timeline = LiveTranscriptTimeline(id)
                    val emitSegments = request.resultMode == RealtimeTranscriptionResultMode.SEGMENTS
                    val collector = launch {
                        connection.events.collect { event ->
                            val projected = timeline.accept(event)
                            if (emitSegments) projected.forEach { emit(it) }
                        }
                        if (accepting.get()) throw LiveTranscriptionException("Live transcription stream ended unexpectedly", retryable = true)
                    }
                    val detector = if (connection.turnDetection == LiveTranscriptionTurnDetection.CLIENT)
                        LiveAudioTurnDetector() else null
                    var nextSequence = 0
                    input.drain { chunk ->
                        require(chunk.sequenceNumber == nextSequence) { "Live audio chunk sequence is not contiguous" }
                        require(chunk.sampleRate == 16_000 && chunk.channels == 1 && chunk.byteOrder == PcmByteOrder.BIG_ENDIAN) {
                            "Live requires mono 16 kHz big-endian PCM16 microphone audio"
                        }
                        nextSequence += 1
                        connection.appendAudio(chunk.data)
                        if (detector?.accept(chunk.data) == true) connection.commit()
                    }
                    connection.finishInput()
                    collector.join()
                    timeline.requireDrained()
                    if (!emitSegments) {
                        emit(RealtimeTranscriptionCompletedEvent(id, timeline.completeTranscript()))
                    }
                }
                outcome = AiAdmissionOutcome.SUCCEEDED
            } catch (error: CancellationException) {
                failure = inputFailure.get()
                if (failure != null) {
                    outcome = AiAdmissionOutcome.FAILED
                    throw error
                }
                if (!currentCoroutineContext().isActive) throw error
                failure = LiveTranscriptionException("Live transcription timed out", retryable = true, cause = error)
                outcome = AiAdmissionOutcome.FAILED
            } catch (error: Exception) {
                failure = error
                outcome = AiAdmissionOutcome.FAILED
            } finally {
                accepting.set(false)
                input.cancel()
                withContext(NonCancellable) {
                    var terminalFailure = failure
                    try {
                        upstream?.close(outcome)
                    } catch (error: Exception) {
                        terminalFailure = terminalFailure ?: error
                    } finally {
                        sessions.remove(id, this@Session)
                    }
                    terminalFailure?.let { error ->
                        log.warn { "Live transcription stage failed: session=$id type=${error::class.simpleName}" }
                        emitTerminalSafely(LiveInterpreterFailedEvent(
                            sessionId = id,
                            message = error.message ?: "Live transcription failed",
                            retryable = (error as? LiveTranscriptionException)?.retryable == true,
                        ))
                    }
                    emitTerminalSafely(LiveInterpreterStoppedEvent(id))
                }
            }
        }

        private suspend fun emitTerminalSafely(payload: ServerPayload) {
            try {
                withTimeout(2_000) { emit(payload) }
            } catch (error: Exception) {
                log.warn { "Live terminal event could not be delivered: session=$id type=${error::class.simpleName}" }
            }
        }
    }
}

private const val LIVE_AUDIO_BUFFER_SECONDS = 60
private val LIVE_AUDIO_BUFFER_BYTES = LIVE_AUDIO_BUFFER_SECONDS.toLong() *
    SpeechPcmWav.SAMPLE_RATE * SpeechPcmWav.CHANNELS * (SpeechPcmWav.BITS_PER_SAMPLE / 8)

private class LivePcmAudioSpool(
    private val maximumBufferedBytes: Long = LIVE_AUDIO_BUFFER_BYTES,
) {
    private val lock = Any()
    private val channel = Channel<PcmAudioChunk>(Channel.UNLIMITED)
    private var bufferedBytes = 0L
    private var closed = false
    private var discarded = false

    fun tryAppend(chunk: PcmAudioChunk): AppendResult = synchronized(lock) {
        if (closed) return@synchronized AppendResult.CLOSED
        val nextBufferedBytes = bufferedBytes + chunk.data.size
        if (nextBufferedBytes > maximumBufferedBytes) return@synchronized AppendResult.OVERFLOW
        check(channel.trySend(chunk).isSuccess) { "Live PCM spool rejected audio while open" }
        bufferedBytes = nextBufferedBytes
        AppendResult.ACCEPTED
    }

    suspend fun drain(send: suspend (PcmAudioChunk) -> Unit) {
        for (chunk in channel) {
            send(chunk)
            synchronized(lock) {
                if (!discarded) {
                    bufferedBytes -= chunk.data.size
                    check(bufferedBytes >= 0) { "Live PCM spool byte accounting became negative" }
                }
            }
        }
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            channel.close()
        }
    }

    fun cancel() {
        synchronized(lock) {
            closed = true
            discarded = true
            bufferedBytes = 0
            channel.cancel()
        }
    }

    enum class AppendResult {
        ACCEPTED,
        CLOSED,
        OVERFLOW,
    }
}

internal class LiveTranscriptTimeline(private val sessionId: String) {
    private val positions = mutableMapOf<String, Int>()
    private val latest = mutableMapOf<String, LiveTranscriptionEvent.Transcript>()
    private val latestTranslations = mutableMapOf<String, LiveTranscriptionEvent.Translation>()
    private var predecessor: String? = null

    fun accept(event: LiveTranscriptionEvent): List<ServerPayload> = when (event) {
        is LiveTranscriptionEvent.Committed -> {
            check(event.itemId !in positions) { "Live turn was committed twice" }
            check(event.previousItemId == predecessor) { "Live committed turn predecessor is inconsistent" }
            positions[event.itemId] = positions.size
            predecessor = event.itemId
            buildList {
                latest[event.itemId]?.let { add(project(it)) }
                latestTranslations[event.itemId]?.let { add(project(it)) }
            }
        }
        is LiveTranscriptionEvent.Transcript -> {
            val previous = latest[event.itemId]
            check(previous?.isFinal != true) { "A completed Live transcript was modified" }
            latest[event.itemId] = event
            if (event.isFinal && event.itemId !in positions) emptyList() else listOf(project(event))
        }
        is LiveTranscriptionEvent.Translation -> {
            val previous = latestTranslations[event.itemId]
            check(previous?.isFinal != true) { "A completed Live native translation was modified" }
            latestTranslations[event.itemId] = event
            if (event.itemId !in positions) emptyList() else listOf(project(event))
        }
    }

    private fun project(event: LiveTranscriptionEvent.Transcript) = LiveInterpreterTranscriptEvent(
        sessionId = sessionId,
        segmentId = event.itemId,
        sequenceNumber = positions[event.itemId],
        text = event.text,
        isFinal = event.isFinal,
        speakerId = event.speakerId,
        language = event.language,
        startMillis = event.startMillis,
        endMillis = event.endMillis,
    )

    private fun project(event: LiveTranscriptionEvent.Translation) = LiveInterpreterNativeTranslationEvent(
        sessionId = sessionId,
        segmentId = event.itemId,
        sequenceNumber = checkNotNull(positions[event.itemId]) { "Live native translation has no committed source" },
        text = event.text,
        isFinal = event.isFinal,
        targetLanguage = event.targetLanguage,
        sourceLanguage = event.sourceLanguage,
        speakerId = event.speakerId,
    )

    fun requireDrained() {
        check(latest.values.none { !it.isFinal }) { "Live stream ended with an incomplete transcript" }
        check(latest.keys.all { it in positions }) { "Live stream ended with an uncommitted transcript" }
        check(positions.keys.all { it in latest }) { "Live stream ended without a final transcript for a committed item" }
        check(latestTranslations.values.none { !it.isFinal }) { "Live stream ended with an incomplete native translation" }
        check(latestTranslations.keys.all { it in positions }) { "Live stream ended with an uncommitted native translation" }
    }

    fun completeTranscript(): String {
        requireDrained()
        val ordered = positions.entries.sortedBy { it.value }.map { latest.getValue(it.key).text }
        return combineRealtimeTranscriptSegments(ordered)
    }
}

internal fun combineRealtimeTranscriptSegments(segments: List<String>): String {
    val combined = buildString {
        segments.forEach { segment ->
            if (segment.isEmpty()) return@forEach
            val needsSpace = isNotEmpty() && !last().isWhitespace() && !segment.first().isWhitespace() &&
                !last().isCjkCharacter() && !segment.first().isCjkCharacter()
            if (needsSpace) append(' ')
            append(segment)
            check(length <= 65_536) { "Complete realtime transcript is too long" }
        }
    }
    return combined.trim()
}

private fun Char.isCjkCharacter(): Boolean = code in 0x3400..0x9FFF || code in 0xF900..0xFAFF

internal class LiveAudioTurnDetector(
    private val silenceMillis: Long = 1_500,
    private val maximumTurnMillis: Long = 20_000,
    private val speechThreshold: Double = 0.008,
) {
    private var samples = 0L
    private var quietSamples = 0L
    private var heardSpeech = false

    fun accept(pcm: ByteArray): Boolean {
        require(pcm.size % 2 == 0) { "Live PCM16 frames must be complete" }
        if (pcm.isEmpty()) return false
        val count = pcm.size / 2
        var sum = 0.0
        for (index in pcm.indices step 2) {
            val sample = (((pcm[index].toInt() and 0xff) shl 8) or (pcm[index + 1].toInt() and 0xff)).toShort()
            val normalized = sample.toDouble() / 32768.0
            sum += normalized * normalized
        }
        val speech = sqrt(sum / count) >= speechThreshold
        samples += count
        if (speech) {
            heardSpeech = true
            quietSamples = 0
        } else {
            quietSamples += count
        }
        val boundary = samples * 1000 / 16_000 >= maximumTurnMillis ||
            (heardSpeech && quietSamples * 1000 / 16_000 >= silenceMillis)
        if (boundary) {
            samples = 0
            quietSamples = 0
            heardSpeech = false
        }
        return boundary
    }
}
