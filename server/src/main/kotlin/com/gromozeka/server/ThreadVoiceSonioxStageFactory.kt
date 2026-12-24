package com.gromozeka.server

import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.PcmByteOrder
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.RealtimeTranscriptionEvent
import com.gromozeka.domain.service.RealtimeTranscriptionException
import com.gromozeka.domain.service.RealtimeTranscriptionProvider
import com.gromozeka.domain.service.RealtimeTranscriptionSession
import com.gromozeka.domain.service.RealtimeTranscriptionTurnDetection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import org.springframework.stereotype.Service

@Service
internal class ThreadVoiceSonioxStageFactory(
    private val configurations: AiConfigurationProvider,
    private val transcriptionProvider: RealtimeTranscriptionProvider,
) : ThreadVoiceSessionStageFactory {
    override fun availabilityFailure(user: User): SpeechAvailabilityFailure? {
        val selection = try {
            selection()
        } catch (error: Exception) {
            return SpeechAvailabilityFailure(
                SpeechAvailabilityFailure.Code.SPEECH_TO_TEXT_DISABLED,
                diagnostic = error.message,
            )
        }
        return try {
            requireSoniox(selection)
            transcriptionProvider.availabilityFailure(selection)
        } catch (error: Exception) {
            SpeechAvailabilityFailure(
                SpeechAvailabilityFailure.Code.UNAVAILABLE,
                diagnostic = error.message,
            )
        }
    }

    override suspend fun open(
        session: ThreadVoiceSession,
        languages: List<String>,
        sonioxEndpointDetectionEnabled: Boolean,
    ): ThreadVoiceSessionStage {
        val selection = selection()
        requireSoniox(selection)
        val upstream = try {
            transcriptionProvider.open(
                userStableId = session.ownerUserId.value,
                selection = selection,
                languages = languages,
                nativeTranslationLanguage = null,
                sonioxEndpointDetectionEnabled = sonioxEndpointDetectionEnabled,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            throw error.asThreadVoiceStageException("Soniox thread voice session could not be opened")
        }
        if (upstream.turnDetection != RealtimeTranscriptionTurnDetection.PROVIDER || !upstream.speakerDiarizationEnabled) {
            val error = ThreadVoiceSessionStageException(
                "Thread voice requires Soniox provider-owned endpoint detection and speaker diarization",
                retryable = false,
            )
            try {
                upstream.close(AiAdmissionOutcome.FAILED)
            } catch (closeError: Throwable) {
                error.addSuppressed(closeError)
            }
            throw error
        }
        return SonioxStage(session.id, upstream)
    }

    private fun selection(): AiRuntimeSelection =
        configurations.runtimeSelectionFor(AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION)

    private fun requireSoniox(selection: AiRuntimeSelection) {
        val runtime = configurations.resolveAiRuntime(selection)
        require(runtime.connection.kind == AiConnection.Kind.SONIOX_API) {
            "Thread voice requires a Soniox realtime transcription runtime"
        }
    }

    private class SonioxStage(
        private val sessionId: ThreadVoiceSession.Id,
        private val upstream: RealtimeTranscriptionSession,
    ) : ThreadVoiceSessionStage {
        private val closed = AtomicBoolean(false)

        override suspend fun run(
            audio: Flow<PcmAudioChunk>,
            segmentSink: suspend (ThreadVoiceSession.Segment) -> Unit,
        ) {
            var outcome = AiAdmissionOutcome.CANCELLED
            var terminalError: Throwable? = null
            try {
                coroutineScope {
                    val timeline = ThreadVoiceTranscriptTimeline(sessionId)
                    val finishing = AtomicBoolean(false)
                    val collector = launch {
                        upstream.events.collect { event ->
                            timeline.accept(event).forEach { segmentSink(it) }
                        }
                        if (!finishing.get()) {
                            throw RealtimeTranscriptionException(
                                "Soniox thread voice event stream ended unexpectedly",
                                retryable = true,
                            )
                        }
                    }
                    audio.collect { chunk ->
                        require(
                            chunk.sampleRate == 16_000 && chunk.channels == 1 && chunk.bitsPerSample == 16 &&
                                chunk.byteOrder == PcmByteOrder.BIG_ENDIAN,
                        ) {
                            "Soniox thread voice requires mono 16 kHz big-endian PCM16 audio"
                        }
                        upstream.appendAudio(chunk.data)
                    }
                    finishing.set(true)
                    upstream.finishInput()
                    collector.join()
                    timeline.requireDrained()
                }
                outcome = AiAdmissionOutcome.SUCCEEDED
            } catch (error: CancellationException) {
                terminalError = error
                throw error
            } catch (error: Throwable) {
                outcome = AiAdmissionOutcome.FAILED
                val mapped = error.asThreadVoiceStageException("Soniox thread voice transcription failed")
                terminalError = mapped
                throw mapped
            } finally {
                try {
                    close(outcome)
                } catch (closeError: Throwable) {
                    val primary = terminalError
                    if (primary == null) {
                        throw closeError.asThreadVoiceStageException("Soniox thread voice session could not be closed")
                    }
                    primary.addSuppressed(closeError)
                }
            }
        }

        override suspend fun cancel() {
            close(AiAdmissionOutcome.CANCELLED)
        }

        private suspend fun close(outcome: AiAdmissionOutcome) {
            if (closed.compareAndSet(false, true)) upstream.close(outcome)
        }
    }
}

internal class ThreadVoiceTranscriptTimeline(
    private val sessionId: ThreadVoiceSession.Id,
) {
    private val positions = mutableMapOf<String, Int>()
    private val orderedItemIds = mutableListOf<String>()
    private val latest = mutableMapOf<String, RealtimeTranscriptionEvent.Transcript>()
    private val emitted = mutableSetOf<String>()
    private var predecessor: String? = null
    private var nextEmissionPosition = 0
    private var nextSequenceNumber = 0

    fun accept(event: RealtimeTranscriptionEvent): List<ThreadVoiceSession.Segment> = when (event) {
        is RealtimeTranscriptionEvent.Committed -> {
            requireItemId(event.itemId)
            check(event.itemId !in positions) { "Thread voice segment was committed twice" }
            check(event.previousItemId == predecessor) { "Thread voice segment predecessor is inconsistent" }
            positions[event.itemId] = positions.size
            orderedItemIds += event.itemId
            predecessor = event.itemId
            drainReadyPrefix()
        }
        is RealtimeTranscriptionEvent.Transcript -> {
            requireItemId(event.itemId)
            val previous = latest[event.itemId]
            check(previous?.isFinal != true) { "A finalized thread voice segment was modified" }
            latest[event.itemId] = event
            drainReadyPrefix()
        }
        is RealtimeTranscriptionEvent.Translation ->
            error("Thread voice does not request provider-native translation")
    }

    fun requireDrained() {
        check(latest.values.none { !it.isFinal }) { "Thread voice stream ended with an incomplete transcript" }
        check(latest.keys.all { it in positions }) { "Thread voice stream ended with an uncommitted transcript" }
        check(positions.keys.all { it in latest }) {
            "Thread voice stream ended without a final transcript for a committed segment"
        }
        check(positions.keys.all { it in emitted }) { "Thread voice stream ended before committed segments were emitted" }
    }

    private fun drainReadyPrefix(): List<ThreadVoiceSession.Segment> = buildList {
        while (nextEmissionPosition < orderedItemIds.size) {
            val itemId = orderedItemIds[nextEmissionPosition]
            val transcript = latest[itemId]?.takeIf { it.isFinal } ?: break
            nextEmissionPosition += 1
            emitted += itemId
            val text = transcript.text.trim()
            if (text.isEmpty()) continue
            add(ThreadVoiceSession.Segment(
                sessionId = sessionId,
                segmentId = itemId,
                sequenceNumber = nextSequenceNumber++,
                speakerId = transcript.speakerId ?: ThreadVoiceSession.Segment.UNKNOWN_SPEAKER_ID,
                text = text,
                language = transcript.language,
                startMillis = transcript.startMillis,
                endMillis = transcript.endMillis,
            ))
        }
    }

    private fun requireItemId(itemId: String) {
        require(itemId.isNotBlank() && itemId.length <= ThreadVoiceSession.Segment.MAX_SEGMENT_ID_LENGTH) {
            "Thread voice provider segment id is invalid"
        }
    }
}

private fun Throwable.asThreadVoiceStageException(fallback: String): ThreadVoiceSessionStageException =
    when (this) {
        is ThreadVoiceSessionStageException -> this
        is RealtimeTranscriptionException -> ThreadVoiceSessionStageException(
            message = message ?: fallback,
            retryable = retryable,
            cause = this,
        )
        else -> ThreadVoiceSessionStageException(
            message = message ?: fallback,
            retryable = false,
            cause = this,
        )
    }
