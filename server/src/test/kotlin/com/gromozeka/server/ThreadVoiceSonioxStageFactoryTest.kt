package com.gromozeka.server

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.PcmByteOrder
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.RealtimeTranscriptionEvent
import com.gromozeka.domain.service.RealtimeTranscriptionException
import com.gromozeka.domain.service.RealtimeTranscriptionProvider
import com.gromozeka.domain.service.RealtimeTranscriptionSession
import com.gromozeka.domain.service.RealtimeTranscriptionTurnDetection
import com.gromozeka.domain.service.ResolvedAiRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ThreadVoiceSonioxStageFactoryTest {
    private val selection = AiRuntimeSelection(AiModelConfiguration.Id("soniox-live"))
    private val configurations = Mockito.mock(AiConfigurationProvider::class.java)
    private val runtime = Mockito.mock(ResolvedAiRuntime::class.java)
    private val provider = FakeProvider()
    private val factory = ThreadVoiceSonioxStageFactory(configurations, provider)

    init {
        Mockito.`when`(configurations.runtimeSelectionFor(AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION))
            .thenReturn(selection)
        Mockito.`when`(configurations.resolveAiRuntime(selection)).thenReturn(runtime)
        Mockito.`when`(runtime.connection).thenReturn(
            AiConnection.SonioxApi(AiConnection.Id("soniox"), "Soniox", enabled = true),
        )
    }

    @Test
    fun `availability requires the Soniox runtime and preserves provider diagnostics`() {
        val expected = SpeechAvailabilityFailure(
            SpeechAvailabilityFailure.Code.UNAVAILABLE,
            diagnostic = "missing Soniox credential",
        )
        provider.failure = expected
        assertEquals(expected, factory.availabilityFailure(user()))

        Mockito.`when`(runtime.connection).thenReturn(
            AiConnection.OpenAiSubscription(AiConnection.Id("openai"), "OpenAI", enabled = true),
        )
        val wrongProvider = factory.availabilityFailure(user())
        assertEquals(SpeechAvailabilityFailure.Code.UNAVAILABLE, wrongProvider?.code)
        assertTrue(wrongProvider?.diagnostic?.contains("requires a Soniox") == true)
    }

    @Test
    fun `missing realtime assignment is reported as disabled`() {
        Mockito.`when`(configurations.runtimeSelectionFor(AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION))
            .thenThrow(IllegalStateException("missing assignment"))

        val failure = factory.availabilityFailure(user())

        assertEquals(SpeechAvailabilityFailure.Code.SPEECH_TO_TEXT_DISABLED, failure?.code)
        assertEquals("missing assignment", failure?.diagnostic)
    }

    @Test
    fun `stage drains PCM and emits only ordered final diarized segments`() = runBlocking<Unit> {
        val upstream = FakeSession()
        provider.session = upstream
        upstream.finishAction = {
            upstream.eventsChannel.send(RealtimeTranscriptionEvent.Transcript(
                itemId = "a",
                text = " draft",
                isFinal = false,
                speakerId = "1",
                language = "he",
                startMillis = 100,
                endMillis = 400,
            ))
            upstream.eventsChannel.send(RealtimeTranscriptionEvent.Committed("a", null))
            upstream.eventsChannel.send(RealtimeTranscriptionEvent.Transcript(
                itemId = "a",
                text = " שלום ",
                isFinal = true,
                speakerId = "1",
                language = "he",
                startMillis = 100,
                endMillis = 900,
            ))
            upstream.eventsChannel.send(RealtimeTranscriptionEvent.Transcript(
                itemId = "b",
                text = "world",
                isFinal = true,
                speakerId = null,
                language = "en",
                startMillis = 910,
                endMillis = 1_200,
            ))
            upstream.eventsChannel.send(RealtimeTranscriptionEvent.Committed("b", "a"))
            upstream.eventsChannel.close()
        }
        val session = snapshot()
        val stage = factory.open(session, listOf("he", "en"), sonioxEndpointDetectionEnabled = true)
        val pcm = byteArrayOf(0, 1, 2, 3)
        val segments = mutableListOf<ThreadVoiceSession.Segment>()

        stage.run(
            flowOf(PcmAudioChunk(0, pcm, byteOrder = PcmByteOrder.BIG_ENDIAN)),
            segments::add,
        )

        assertContentEquals(pcm, upstream.audio.single())
        assertEquals(AiAdmissionOutcome.SUCCEEDED, upstream.closed.await())
        assertEquals(session.ownerUserId.value, provider.userStableId)
        assertEquals(selection, provider.selection)
        assertEquals(listOf("he", "en"), provider.languages)
        assertTrue(provider.endpointDetectionEnabled)
        assertEquals(2, segments.size)
        assertEquals("שלום", segments[0].text)
        assertEquals("1", segments[0].speakerId)
        assertEquals("he", segments[0].language)
        assertEquals(100L, segments[0].startMillis)
        assertEquals(900L, segments[0].endMillis)
        assertEquals(0, segments[0].sequenceNumber)
        assertEquals("world", segments[1].text)
        assertEquals(ThreadVoiceSession.Segment.UNKNOWN_SPEAKER_ID, segments[1].speakerId)
        assertEquals(1, segments[1].sequenceNumber)
    }

    @Test
    fun `opened runtime must actually provide diarization`() = runBlocking<Unit> {
        val upstream = FakeSession().also { it.speakerDiarizationEnabled = false }
        provider.session = upstream

        val error = assertFailsWith<ThreadVoiceSessionStageException> {
            factory.open(snapshot(), emptyList(), sonioxEndpointDetectionEnabled = true)
        }

        assertFalse(error.retryable)
        assertEquals(AiAdmissionOutcome.FAILED, upstream.closed.await())
    }

    @Test
    fun `cancel closes Soniox admission as cancelled exactly once`() = runBlocking<Unit> {
        val upstream = FakeSession()
        provider.session = upstream
        val stage = factory.open(snapshot(), emptyList(), sonioxEndpointDetectionEnabled = true)

        stage.cancel()
        stage.cancel()

        assertEquals(AiAdmissionOutcome.CANCELLED, upstream.closed.await())
        assertEquals(1, upstream.closeCalls)
    }

    @Test
    fun `invalid microphone format fails without silently converting audio`() = runBlocking<Unit> {
        val upstream = FakeSession()
        provider.session = upstream
        val stage = factory.open(snapshot(), emptyList(), sonioxEndpointDetectionEnabled = false)

        val error = assertFailsWith<ThreadVoiceSessionStageException> {
            stage.run(
                flowOf(PcmAudioChunk(0, byteArrayOf(0, 0), byteOrder = PcmByteOrder.LITTLE_ENDIAN)),
            ) {}
        }

        assertFalse(error.retryable)
        assertEquals(AiAdmissionOutcome.FAILED, upstream.closed.await())
        assertTrue(upstream.audio.isEmpty())
    }

    @Test
    fun `retryable provider stream failure remains retryable`() = runBlocking<Unit> {
        val upstream = FakeSession()
        provider.session = upstream
        upstream.finishAction = {
            upstream.eventsChannel.close(RealtimeTranscriptionException("temporary disconnect", retryable = true))
        }
        val stage = factory.open(snapshot(), emptyList(), sonioxEndpointDetectionEnabled = true)

        val error = assertFailsWith<ThreadVoiceSessionStageException> {
            stage.run(flowOf(PcmAudioChunk(0, byteArrayOf(0, 0)))) {}
        }

        assertTrue(error.retryable)
        assertEquals("temporary disconnect", error.message)
        assertEquals(AiAdmissionOutcome.FAILED, upstream.closed.await())
    }

    @Test
    fun `timeline handles final before commit and does not emit partial or blank segments`() {
        val timeline = ThreadVoiceTranscriptTimeline(ThreadVoiceSession.Id("voice-1"))
        assertTrue(timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "draft", false, speakerId = "1")).isEmpty())
        assertTrue(timeline.accept(RealtimeTranscriptionEvent.Committed("a", null)).isEmpty())
        val first = timeline.accept(RealtimeTranscriptionEvent.Transcript("a", " final ", true, speakerId = "1")).single()
        assertEquals("final", first.text)
        assertEquals(0, first.sequenceNumber)

        assertTrue(timeline.accept(RealtimeTranscriptionEvent.Transcript("empty", "", true)).isEmpty())
        assertTrue(timeline.accept(RealtimeTranscriptionEvent.Committed("empty", "a")).isEmpty())
        assertTrue(timeline.accept(RealtimeTranscriptionEvent.Transcript("b", "second", true, language = "en")).isEmpty())
        val second = timeline.accept(RealtimeTranscriptionEvent.Committed("b", "empty")).single()
        assertEquals(1, second.sequenceNumber)
        assertEquals(ThreadVoiceSession.Segment.UNKNOWN_SPEAKER_ID, second.speakerId)
        timeline.requireDrained()
    }

    @Test
    fun `timeline preserves committed order when a later final arrives first`() {
        val timeline = ThreadVoiceTranscriptTimeline(ThreadVoiceSession.Id("voice-ordered"))
        assertTrue(timeline.accept(RealtimeTranscriptionEvent.Committed("a", null)).isEmpty())
        assertTrue(timeline.accept(RealtimeTranscriptionEvent.Committed("b", "a")).isEmpty())
        assertTrue(timeline.accept(RealtimeTranscriptionEvent.Transcript("b", "second", true)).isEmpty())

        val emitted = timeline.accept(RealtimeTranscriptionEvent.Transcript("a", "first", true))

        assertEquals(listOf("first", "second"), emitted.map { it.text })
        assertEquals(listOf(0, 1), emitted.map { it.sequenceNumber })
        timeline.requireDrained()
    }

    @Test
    fun `timeline rejects missing finals duplicate commits and native translation`() {
        val missing = ThreadVoiceTranscriptTimeline(ThreadVoiceSession.Id("voice-1"))
        missing.accept(RealtimeTranscriptionEvent.Committed("a", null))
        assertFailsWith<IllegalStateException> { missing.requireDrained() }

        val duplicate = ThreadVoiceTranscriptTimeline(ThreadVoiceSession.Id("voice-2"))
        duplicate.accept(RealtimeTranscriptionEvent.Committed("a", null))
        assertFailsWith<IllegalStateException> { duplicate.accept(RealtimeTranscriptionEvent.Committed("a", "a")) }

        val translated = ThreadVoiceTranscriptTimeline(ThreadVoiceSession.Id("voice-3"))
        assertFailsWith<IllegalStateException> {
            translated.accept(RealtimeTranscriptionEvent.Translation("a", "שלום", true, "he"))
        }
    }

    private fun snapshot(): ThreadVoiceSession = ThreadVoiceSession(
        id = ThreadVoiceSession.Id("voice-1"),
        conversationId = Conversation.Id("conversation-1"),
        threadId = Conversation.Thread.Id("thread-1"),
        agentDefinitionId = AgentDefinition.Id("agent-1"),
        ownerUserId = User.Id("user-1"),
        status = ThreadVoiceSession.Status.PREPARING,
        revision = 0,
        createdAt = NOW,
        updatedAt = NOW,
    )

    private fun user(): User = User(
        id = User.Id("user-1"),
        displayName = "User",
        status = User.Status.ACTIVE,
        createdAt = NOW,
        updatedAt = NOW,
    )

    private class FakeProvider : RealtimeTranscriptionProvider {
        var failure: SpeechAvailabilityFailure? = null
        lateinit var session: FakeSession
        var userStableId: String? = null
        var selection: AiRuntimeSelection? = null
        var languages: List<String>? = null
        var endpointDetectionEnabled = false

        override fun availabilityFailure(selection: AiRuntimeSelection): SpeechAvailabilityFailure? = failure

        override suspend fun open(
            userStableId: String,
            selection: AiRuntimeSelection,
            languages: List<String>,
            nativeTranslationLanguage: String?,
            sonioxEndpointDetectionEnabled: Boolean,
        ): RealtimeTranscriptionSession {
            this.userStableId = userStableId
            this.selection = selection
            this.languages = languages
            this.endpointDetectionEnabled = sonioxEndpointDetectionEnabled
            assertNull(nativeTranslationLanguage)
            return session
        }
    }

    private class FakeSession : RealtimeTranscriptionSession {
        override val turnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
        override var speakerDiarizationEnabled = true
        val eventsChannel = Channel<RealtimeTranscriptionEvent>(Channel.UNLIMITED)
        override val events: Flow<RealtimeTranscriptionEvent> = eventsChannel.receiveAsFlow()
        val audio = mutableListOf<ByteArray>()
        val closed = CompletableDeferred<AiAdmissionOutcome>()
        var closeCalls = 0
        var finishAction: suspend () -> Unit = { eventsChannel.close() }

        override suspend fun appendAudio(pcm: ByteArray) {
            audio += pcm
        }

        override suspend fun commit() {
            error("Soniox owns finalization")
        }

        override suspend fun finishInput() {
            finishAction()
        }

        override suspend fun close(outcome: AiAdmissionOutcome) {
            closeCalls += 1
            closed.complete(outcome)
            eventsChannel.close()
        }
    }

    private companion object {
        val NOW: Instant = Instant.parse("2026-12-21T11:00:00Z")
    }
}
