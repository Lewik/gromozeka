package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.SpeechAvailabilityFailure.Code
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.service.AiAdmittedSession
import com.gromozeka.domain.service.AiCallAdmission
import com.gromozeka.domain.service.RealtimeTranscriptionEvent
import com.gromozeka.domain.service.RealtimeTranscriptionException
import com.gromozeka.domain.service.RealtimeTranscriptionSession
import com.gromozeka.domain.service.RealtimeTranscriptionTurnDetection
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.infrastructure.ai.RealtimeTranscriptionBackend
import com.gromozeka.infrastructure.ai.runtime.SdkHttpSupport
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Component

@Component
class SonioxRealtimeTranscriptionProvider(
    private val settingsProvider: SettingsProvider,
    private val admission: AiCallAdmission,
) : RealtimeTranscriptionBackend {
    override fun supports(runtime: ResolvedAiRuntime): Boolean =
        runtime.connection.kind == AiConnection.Kind.SONIOX_API &&
            AiModelCapability.REALTIME_TRANSCRIPTION in runtime.modelSpec.capabilities &&
            AiModelCapability.SPEAKER_DIARIZATION in runtime.modelSpec.capabilities

    override fun availabilityFailure(runtime: ResolvedAiRuntime): SpeechAvailabilityFailure? = try {
        require(supports(runtime)) { "Unsupported Soniox Live transcription runtime" }
        val connection = runtime.connection as AiConnection.SonioxApi
        SdkHttpSupport.token(connection, settingsProvider, "SONIOX_API_KEY")
        null
    } catch (error: Exception) {
        SpeechAvailabilityFailure(Code.UNAVAILABLE, diagnostic = error.message)
    }

    override suspend fun open(
        userStableId: String,
        runtime: ResolvedAiRuntime,
        languages: List<String>,
        nativeTranslationLanguage: String?,
        sonioxEndpointDetectionEnabled: Boolean,
    ): RealtimeTranscriptionSession {
        val connection = runtime.connection as? AiConnection.SonioxApi
            ?: error("Soniox Live requires a Soniox API connection")
        require(AiModelCapability.REALTIME_TRANSCRIPTION in runtime.modelSpec.capabilities) {
            "Soniox Live requires a realtime transcription model"
        }
        require(AiModelCapability.SPEAKER_DIARIZATION in runtime.modelSpec.capabilities) {
            "Soniox Live 2 requires speaker diarization"
        }
        val configuration = SonioxRealtimeSttConfiguration(
            baseUrl = connection.baseUrl ?: DEFAULT_SONIOX_REALTIME_URL,
            apiKey = SdkHttpSupport.token(connection, settingsProvider, "SONIOX_API_KEY"),
            model = runtime.modelConfiguration.providerModelId,
            languages = languages.map(::normalizeSonioxLanguageCode).distinct(),
            enableLanguageIdentification = true,
            enableSpeakerDiarization = true,
            enableEndpointDetection = sonioxEndpointDetectionEnabled,
            nativeTranslationLanguage = nativeTranslationLanguage?.let(::normalizeSonioxLanguageCode),
            httpSettings = connection.httpSettings,
        )
        val admitted = admission.openSession(runtime.modelConfiguration, "REALTIME_TRANSCRIPTION")
        val session = SonioxRealtimeTranscriptionSession(configuration, admitted)
        try {
            session.start()
            return session
        } catch (error: Throwable) {
            session.close(
                if (error is CancellationException && !currentCoroutineContext().isActive) {
                    AiAdmissionOutcome.CANCELLED
                } else {
                    AiAdmissionOutcome.FAILED
                }
            )
            throw error
        }
    }
}

internal class SonioxTranscriptAssembler(
    private val maximumSegmentMillis: Long = 8_000,
    private val maximumSegmentCharacters: Int = 1_000,
    private val nativeTranslationLanguage: String? = null,
) {
    private class ObservedLanguages {
        private val values = linkedSetOf<String>()

        fun add(language: String?) {
            if (language != null) values += language
        }

        fun singleOrNull(additional: Iterable<String> = emptyList()): String? =
            (values + additional).singleOrNull()
    }

    private class Active(
        val id: String,
        val stable: StringBuilder = StringBuilder(),
        var speakerId: String? = null,
        val languages: ObservedLanguages = ObservedLanguages(),
        var startMillis: Long? = null,
        var endMillis: Long? = null,
        var committed: Boolean = false,
        var flushPending: Boolean = false,
        var lastPartialSignature: String? = null,
    ) {
        val language: String? get() = languages.singleOrNull()
    }

    private class NativeTranslationState(val targetLanguage: String) {
        val sourceLanguages = ObservedLanguages()
        val sourceLanguage: String? get() = sourceLanguages.singleOrNull()
        var speakerId: String? = null
        var sourceClosed: Boolean = false
        var lastPublishedSignature: String? = null
    }

    private sealed interface NativeTranslationChunk {
        val itemId: String
        val speakerId: String?
        val sourceLanguage: String?

        data class Direct(
            override val itemId: String,
            override val speakerId: String?,
            override val sourceLanguage: String?,
            val text: String,
        ) : NativeTranslationChunk

        data class Pending(
            override val itemId: String,
            override val speakerId: String?,
            override val sourceLanguage: String?,
            val stable: StringBuilder = StringBuilder(),
            var draft: String = "",
            var completed: Boolean = false,
        ) : NativeTranslationChunk
    }

    private var active: Active? = null
    private var previousItemId: String? = null
    private var nextItem = 0L
    private var latestDraft: List<SonioxRealtimeToken> = emptyList()
    private val nativeTranslations = mutableMapOf<String, NativeTranslationState>()
    private val nativeTranslationChunks = mutableListOf<NativeTranslationChunk>()

    init {
        require(maximumSegmentMillis > 0 && maximumSegmentCharacters > 0) {
            "Soniox segment limits must be positive"
        }
    }

    fun accept(tokens: List<SonioxRealtimeToken>): List<RealtimeTranscriptionEvent> =
        if (nativeTranslationLanguage == null) acceptTranscriptionOnly(tokens) else acceptWithTranslation(tokens)

    fun finish(): List<RealtimeTranscriptionEvent> {
        check(latestDraft.isEmpty()) { "Soniox stream ended with provisional transcription tokens" }
        check(nativeTranslationChunks.none { it is NativeTranslationChunk.Pending && !it.completed }) {
            "Soniox stream ended before native translations were completed"
        }
        return mutableListOf<RealtimeTranscriptionEvent>().also { events ->
            finalizeActive(events)
            nativeTranslations.forEach { (itemId, translation) ->
                check(translation.sourceClosed) { "Soniox native translation source was not closed: $itemId" }
                publishNativeTranslation(itemId, events)
            }
        }
    }

    private fun acceptTranscriptionOnly(tokens: List<SonioxRealtimeToken>): List<RealtimeTranscriptionEvent> {
        val events = mutableListOf<RealtimeTranscriptionEvent>()
        var sawNonFinal = false
        tokens.forEach { token ->
            require(token.translationStatus in setOf(null, "none")) {
                "Unexpected Soniox translation token in transcription-only session"
            }
            if (token.isFinal) {
                check(!sawNonFinal) { "Soniox final token followed a provisional token in one response" }
                appendFinal(token, events)
            } else {
                sawNonFinal = true
            }
        }
        latestDraft = tokens.filterNot { it.isFinal }
        publishPartial(events)
        return events
    }

    private fun acceptWithTranslation(tokens: List<SonioxRealtimeToken>): List<RealtimeTranscriptionEvent> {
        val events = mutableListOf<RealtimeTranscriptionEvent>()
        val original = tokens.filter { it.translationStatus != "translation" }
        val translated = tokens.filter { it.translationStatus == "translation" }
        require(original.all { it.translationStatus in setOf("original", "none") }) {
            "Soniox native translation stream returned an invalid original token"
        }
        acceptOriginalTokens(original, events)
        acceptTranslatedTokens(translated, events)
        return events
    }

    private fun acceptOriginalTokens(tokens: List<SonioxRealtimeToken>, events: MutableList<RealtimeTranscriptionEvent>) {
        var sawNonFinal = false
        tokens.forEach { token ->
            if (!token.isFinal) sawNonFinal = true
            else check(!sawNonFinal) { "Soniox final original token followed a provisional token" }
        }
        val finalized = tokens.filter { it.isFinal }
        latestDraft = tokens.filterNot { it.isFinal }
        var offset = 0
        while (offset < finalized.size) {
            val first = finalized[offset]
            if (first.text in setOf("<end>", "<fin>")) {
                finalizeActive(events)
                offset += 1
                continue
            }
            var end = offset + 1
            while (end < finalized.size && finalized[end].text !in setOf("<end>", "<fin>") &&
                finalized[end].speaker == first.speaker && finalized[end].language == first.language) {
                end += 1
            }
            appendOriginalGroup(finalized.subList(offset, end), events)
            offset = end
        }
        publishPartial(events)
    }

    private fun appendOriginalGroup(tokens: List<SonioxRealtimeToken>, events: MutableList<RealtimeTranscriptionEvent>) {
        check(tokens.isNotEmpty())
        var offset = 0
        while (offset < tokens.size) {
            val first = tokens[offset]
            var current = active
            if (current != null) stabilizeInitialMetadata(current, first)
            if (current != null && shouldSplitBefore(current, first)) {
                finalizeActive(events)
                current = null
            }
            if (current == null) current = newActive(first)

            val chunkStart = offset
            var finalizeAfterChunk = false
            while (offset < tokens.size) {
                val token = tokens[offset]
                if (offset > chunkStart && shouldSplitBefore(current, token)) {
                    finalizeAfterChunk = true
                    break
                }
                appendToActive(current, token)
                offset += 1
                if (isSentenceBoundary(token.text)) {
                    finalizeAfterChunk = true
                    break
                }
            }

            val sourceTokens = tokens.subList(chunkStart, offset)
            val itemId = current.id
            val sourceText = sourceTokens.joinToString(separator = "") { it.text }
            val sourceLanguage = sourceTokens.mapNotNull { it.language }.distinct().singleOrNull() ?: current.language
            val speakerId = sourceTokens.mapNotNull { it.speaker }.distinct().singleOrNull() ?: current.speakerId
            nativeTranslation(itemId, sourceLanguage, speakerId)
            nativeTranslationChunks += if (sourceLanguage == nativeTranslationLanguage) {
                NativeTranslationChunk.Direct(itemId, speakerId, sourceLanguage, sourceText)
            } else {
                NativeTranslationChunk.Pending(itemId, speakerId, sourceLanguage)
            }
            if (sourceLanguage == nativeTranslationLanguage && !finalizeAfterChunk) {
                publishNativeTranslation(itemId, events)
            }
            if (finalizeAfterChunk) finalizeActive(events)
        }
    }

    private fun shouldSplitBefore(current: Active, token: SonioxRealtimeToken): Boolean =
        (current.speakerId != null && token.speaker != null && current.speakerId != token.speaker) ||
            (current.flushPending && token.text.firstOrNull()?.isWhitespace() == true)

    private fun acceptTranslatedTokens(tokens: List<SonioxRealtimeToken>, events: MutableList<RealtimeTranscriptionEvent>) {
        val contentTokens = tokens.filter { it.text !in setOf("<end>", "<fin>") }
        if (contentTokens.isEmpty()) return
        val pending = nativeTranslationChunks
            .filterIsInstance<NativeTranslationChunk.Pending>()
            .firstOrNull { !it.completed }
            ?: error("Soniox returned native translation without a preceding original chunk")
        val target = requireNotNull(nativeTranslationLanguage)
        require(contentTokens.all { it.language == null || it.language == target }) {
            "Soniox native translation target language is inconsistent"
        }
        require(contentTokens.all { it.sourceLanguage == null || pending.sourceLanguage == null || it.sourceLanguage == pending.sourceLanguage }) {
            "Soniox native translation source language is inconsistent"
        }
        require(contentTokens.all { it.speaker == null || pending.speakerId == null || it.speaker == pending.speakerId }) {
            "Soniox native translation speaker is inconsistent"
        }
        var sawNonFinal = false
        contentTokens.forEach { token ->
            if (!token.isFinal) sawNonFinal = true
            else check(!sawNonFinal) { "Soniox final translation token followed a provisional token" }
        }
        val finalText = contentTokens.filter { it.isFinal && it.text !in setOf("<end>", "<fin>") }
            .joinToString(separator = "") { it.text }
        if (finalText.isNotEmpty()) pending.stable.append(finalText)
        pending.draft = contentTokens.filterNot { it.isFinal }.joinToString(separator = "") { it.text }
        nativeTranslation(pending.itemId,
            contentTokens.mapNotNull { it.sourceLanguage }.distinct().singleOrNull() ?: pending.sourceLanguage,
            contentTokens.mapNotNull { it.speaker }.distinct().singleOrNull() ?: pending.speakerId)
        publishNativeTranslation(pending.itemId, events)
        if (pending.draft.isEmpty() && finalText.isNotEmpty()) {
            pending.completed = true
            publishNativeTranslation(pending.itemId, events)
        }
    }

    private fun appendFinal(token: SonioxRealtimeToken, events: MutableList<RealtimeTranscriptionEvent>) {
        if (token.text in setOf("<end>", "<fin>")) {
            finalizeActive(events)
            return
        }
        var current = active ?: newActive(token)
        if (current.stable.isEmpty()) {
            stabilizeInitialMetadata(current, token)
        } else if (current.speakerId != null && token.speaker != null && current.speakerId != token.speaker) {
            finalizeActive(events)
            current = newActive(token)
        } else if (current.flushPending && token.text.firstOrNull()?.isWhitespace() == true) {
            finalizeActive(events)
            current = newActive(token)
        }
        appendToActive(current, token)
        if (isSentenceBoundary(token.text)) finalizeActive(events)
    }

    private fun stabilizeInitialMetadata(current: Active, token: SonioxRealtimeToken) {
        if (current.stable.isNotEmpty()) return
        current.speakerId = token.speaker ?: current.speakerId
        current.startMillis = token.startMillis ?: current.startMillis
    }

    private fun appendToActive(current: Active, token: SonioxRealtimeToken) {
        if (current.speakerId == null) current.speakerId = token.speaker
        current.languages.add(token.language)
        if (current.startMillis == null) current.startMillis = token.startMillis
        current.endMillis = token.endMillis ?: current.endMillis
        current.stable.append(token.text)
        check(current.stable.length <= 65_536) { "Soniox Live segment exceeds text size limit" }
        if (current.stable.length >= maximumSegmentCharacters || durationMillis(current) >= maximumSegmentMillis) {
            current.flushPending = true
        }
    }

    private fun publishPartial(events: MutableList<RealtimeTranscriptionEvent>) {
        val draftText = latestDraft.joinToString(separator = "") { it.text }
        var current = active
        if (current == null && draftText.isNotEmpty()) current = newActive(latestDraft.first())
        current ?: return
        val text = current.stable.toString() + draftText
        if (text.isEmpty()) return
        val draftSpeaker = latestDraft.mapNotNull { it.speaker }.distinct().singleOrNull()
        val speaker = current.speakerId ?: draftSpeaker
        val language = current.languages.singleOrNull(latestDraft.mapNotNull { it.language })
        val start = current.startMillis ?: latestDraft.firstOrNull()?.startMillis
        val end = latestDraft.lastOrNull()?.endMillis ?: current.endMillis
        val signature = listOf(text, speaker.orEmpty(), language.orEmpty(), start?.toString().orEmpty(), end?.toString().orEmpty())
            .joinToString("\u0000")
        if (signature == current.lastPartialSignature) return
        ensureCommitted(current, events)
        current.lastPartialSignature = signature
        events += RealtimeTranscriptionEvent.Transcript(
            itemId = current.id,
            text = text,
            isFinal = false,
            speakerId = speaker,
            language = language,
            startMillis = start.takeIf { end != null },
            endMillis = end.takeIf { start != null },
        )
    }

    private fun finalizeActive(events: MutableList<RealtimeTranscriptionEvent>) {
        val current = active ?: return
        if (current.stable.isEmpty()) {
            if (current.committed) {
                events += RealtimeTranscriptionEvent.Transcript(current.id, "", isFinal = true)
                previousItemId = current.id
            }
            nativeTranslations.remove(current.id)
            check(nativeTranslationChunks.none { it.itemId == current.id }) {
                "An empty Soniox source item still has native translation chunks"
            }
            active = null
            return
        }
        ensureCommitted(current, events)
        events += RealtimeTranscriptionEvent.Transcript(
            itemId = current.id,
            text = current.stable.toString(),
            isFinal = true,
            speakerId = current.speakerId,
            language = current.language,
            startMillis = current.startMillis.takeIf { current.endMillis != null },
            endMillis = current.endMillis.takeIf { current.startMillis != null },
        )
        previousItemId = current.id
        markNativeSourceClosed(current.id, events)
        active = null
    }

    private fun ensureCommitted(current: Active, events: MutableList<RealtimeTranscriptionEvent>) {
        if (current.committed) return
        current.committed = true
        events += RealtimeTranscriptionEvent.Committed(current.id, previousItemId)
    }

    private fun nativeTranslation(itemId: String, sourceLanguage: String?, speakerId: String?): NativeTranslationState {
        val target = requireNotNull(nativeTranslationLanguage)
        return nativeTranslations.getOrPut(itemId) { NativeTranslationState(target) }.also { state ->
            state.sourceLanguages.add(sourceLanguage)
            if (state.speakerId == null) state.speakerId = speakerId
        }
    }

    private fun markNativeSourceClosed(itemId: String, events: MutableList<RealtimeTranscriptionEvent>) {
        if (nativeTranslationLanguage == null) return
        nativeTranslation(itemId, null, null).sourceClosed = true
        publishNativeTranslation(itemId, events)
    }

    private fun publishNativeTranslation(itemId: String, events: MutableList<RealtimeTranscriptionEvent>) {
        val state = nativeTranslations[itemId] ?: return
        val chunks = nativeTranslationChunks.filter { it.itemId == itemId }
        val text = buildString {
            for (chunk in chunks) {
                when (chunk) {
                    is NativeTranslationChunk.Direct -> append(chunk.text)
                    is NativeTranslationChunk.Pending -> {
                        append(chunk.stable).append(chunk.draft)
                        if (!chunk.completed) break
                    }
                }
            }
        }
        val final = state.sourceClosed && chunks.all { it !is NativeTranslationChunk.Pending || it.completed }
        if (text.isEmpty() && !final) return
        val signature = "$final\u0000$text"
        if (signature == state.lastPublishedSignature) return
        state.lastPublishedSignature = signature
        events += RealtimeTranscriptionEvent.Translation(
            itemId = itemId,
            text = text,
            isFinal = final,
            targetLanguage = state.targetLanguage,
            sourceLanguage = state.sourceLanguage,
            speakerId = state.speakerId,
        )
    }

    private fun newActive(token: SonioxRealtimeToken): Active = Active(
        id = "soniox-${nextItem++}",
        speakerId = token.speaker,
        startMillis = token.startMillis,
        endMillis = token.endMillis,
    ).also { active = it }

    private fun durationMillis(current: Active): Long =
        if (current.startMillis == null || current.endMillis == null) 0 else current.endMillis!! - current.startMillis!!

    private fun isSentenceBoundary(text: String): Boolean =
        text.trimEnd().lastOrNull() in setOf('.', '!', '?', '。', '！', '？', '؟')
}

internal class SonioxRealtimeTranscriptionSession(
    configuration: SonioxRealtimeSttConfiguration,
    private val admission: AiAdmittedSession,
    private val assembler: SonioxTranscriptAssembler = SonioxTranscriptAssembler(
        nativeTranslationLanguage = configuration.nativeTranslationLanguage,
    ),
) : RealtimeTranscriptionSession {
    override val turnDetection: RealtimeTranscriptionTurnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
    override val speakerDiarizationEnabled: Boolean = true
    private val eventChannel = Channel<RealtimeTranscriptionEvent>(128)
    override val events: Flow<RealtimeTranscriptionEvent> = eventChannel.receiveAsFlow()
    private val transport = SonioxRealtimeSttSession(
        configuration = configuration,
        onResponse = ::accept,
        onFailure = { eventChannel.close(it) },
    )
    private val closed = AtomicBoolean(false)

    suspend fun start() = transport.start()

    override suspend fun appendAudio(pcm: ByteArray) = transport.appendAudio(pcm)

    override suspend fun commit() {
        error("Soniox owns Live token finalization")
    }

    override suspend fun finishInput() {
        transport.finishInput()
        eventChannel.close()
    }

    override suspend fun close(outcome: AiAdmissionOutcome): Unit = withContext(NonCancellable) {
        if (!closed.compareAndSet(false, true)) return@withContext
        try {
            transport.close()
        } finally {
            eventChannel.close()
            admission.finish(outcome)
        }
    }

    private fun accept(response: SonioxRealtimeResponse) {
        assembler.accept(response.tokens).forEach(::publish)
        if (response.finished) assembler.finish().forEach(::publish)
    }

    private fun publish(event: RealtimeTranscriptionEvent) {
        if (!eventChannel.trySend(event).isSuccess) {
            throw RealtimeTranscriptionException("Soniox Realtime event buffer overflow", retryable = true)
        }
    }
}
