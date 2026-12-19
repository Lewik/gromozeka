package com.gromozeka.presentation.services

import com.gromozeka.client.LiveTranslationClient
import com.gromozeka.client.RealtimeTranscriptionClient
import com.gromozeka.client.RealtimeTranscriptionRemoteSession
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.LiveTranscriptionException
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.remote.protocol.LiveInterpreterNativeTranslationEvent
import com.gromozeka.remote.protocol.LiveInterpreterStatusEvent
import com.gromozeka.remote.protocol.LiveInterpreterStoppedEvent
import com.gromozeka.remote.protocol.LiveInterpreterTranscriptEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.remote.protocol.ServerPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LiveInterpreterControllerTest {
    private val selection = AiRuntimeSelection(AiModelConfiguration.Id("live-test"))

    @Test
    fun `default hints are editable and empty means auto`() = runTest {
        val client = FakeClient()
        val microphone = FakeMicrophone()
        val controller = LiveInterpreterController(client, client, microphone, backgroundScope)
        assertEquals(listOf("he", "en", "ru"), parseLiveLanguageHints(controller.state.value.languageHintsText))
        controller.setLanguages("")
        controller.start(selection)
        runCurrent()
        assertEquals(emptyList(), client.languages.single())
        assertEquals(LiveInterpreterPhase.LISTENING, controller.state.value.phase)
        controller.stop()
        runCurrent()
        assertEquals(LiveInterpreterPhase.STOPPED, controller.state.value.phase)
    }

    @Test
    fun `partial is replaced by final without duplicating or filtering original language`() = runTest {
        val client = FakeClient()
        val controller = LiveInterpreterController(client, client, FakeMicrophone(), backgroundScope)
        controller.setLanguages("he, en")
        controller.start(selection)
        runCurrent()
        val remote = client.sessions.single()
        remote.transcript("a", null, "Прив", false)
        runCurrent()
        assertFalse(controller.state.value.segments.single().isFinal)
        remote.transcript("a", 0, "Привет world", true)
        runCurrent()
        assertEquals("Привет world", controller.state.value.segments.single().text)
        assertTrue(controller.state.value.segments.single().isFinal)
        controller.stop()
        runCurrent()
    }

    @Test
    fun `final turn order follows committed positions rather than arrival`() = runTest {
        val client = FakeClient()
        val controller = LiveInterpreterController(client, client, FakeMicrophone(), backgroundScope)
        controller.start(selection)
        runCurrent()
        client.sessions.single().transcript("second", 1, "second", true)
        client.sessions.single().transcript("first", 0, "first", true)
        runCurrent()
        assertEquals(listOf("first", "second"), controller.state.value.segments.map { it.text })
        controller.stop()
        runCurrent()
    }

    @Test
    fun `network recovery preserves final text and visibly interrupts a partial`() = runTest {
        val client = FakeClient()
        val mic = FakeMicrophone()
        val controller = LiveInterpreterController(client, client, mic, backgroundScope, listOf(100))
        controller.start(selection)
        runCurrent()
        val old = client.sessions.single()
        old.transcript("a", 0, "confirmed", true)
        old.transcript("b", null, "unfinished", false)
        runCurrent()
        old.output.close(LiveTranscriptionException("synthetic network failure", true))
        runCurrent()
        assertEquals(LiveInterpreterPhase.RECONNECTING, controller.state.value.phase)
        assertTrue(controller.state.value.entries.any { it is LiveTranscriptEntry.Gap })
        assertTrue(controller.state.value.segments.last().interrupted)
        assertTrue(mic.captures.single().cancelled)
        assertTrue(old.cancelled)
        assertTrue(old.closed)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(2, client.sessions.size)
        assertEquals(LiveInterpreterPhase.LISTENING, controller.state.value.phase)
        assertEquals("confirmed", controller.state.value.segments.first().text)
        client.sessions.last().transcript("a", 0, "continued", true)
        runCurrent()
        assertEquals(listOf("confirmed", "unfinished", "continued"), controller.state.value.segments.map { it.text })
        controller.stop()
        runCurrent()
    }

    @Test
    fun `non-network capture failure pauses the stage and manual resume keeps text`() = runTest {
        val client = FakeClient()
        val mic = FakeMicrophone()
        val controller = LiveInterpreterController(client, client, mic, backgroundScope)
        controller.useInterfaceNativeTranslationLanguage("en")
        controller.start(selection, "en")
        runCurrent()
        client.sessions.single().transcript("a", 0, "kept original", true)
        runCurrent()
        mic.captures.single().failure.completeExceptionally(IllegalStateException("synthetic capture failure"))
        runCurrent()
        assertEquals(LiveInterpreterPhase.PAUSED, controller.state.value.phase)
        assertEquals(1, client.sessions.size)
        assertEquals("kept original", controller.state.value.segments.single().text)
        val replacement = AiRuntimeSelection(AiModelConfiguration.Id("replacement-model"))
        assertFailsWith<IllegalStateException> { controller.selectModel(replacement.modelConfigurationId) }
        controller.useInterfaceNativeTranslationLanguage("ru")
        assertEquals("ru", controller.state.value.nativeTranslationLanguage)
        assertEquals("en", controller.state.value.activeNativeTranslationLanguage)
        assertFailsWith<IllegalStateException> { controller.start(replacement, "en") }
        controller.setLanguages("")
        controller.start(selection, "en")
        runCurrent()
        assertEquals(LiveInterpreterPhase.LISTENING, controller.state.value.phase)
        assertEquals(emptyList(), client.languages.last())
        assertEquals("en", client.nativeTranslationLanguages.last())
        assertEquals("kept original", controller.state.value.segments.single().text)
        controller.stop()
        runCurrent()
        assertEquals(LiveInterpreterPhase.STOPPED, controller.state.value.phase)
        controller.start(selection, controller.state.value.nativeTranslationLanguage)
        runCurrent()
        assertEquals("ru", client.nativeTranslationLanguages.last())
        assertTrue(controller.state.value.segments.isEmpty())
        controller.stop()
        runCurrent()
    }

    @Test
    fun `contract violation does not overwrite a final and does not auto retry`() = runTest {
        val client = FakeClient()
        val controller = LiveInterpreterController(client, client, FakeMicrophone(), backgroundScope)
        controller.start(selection)
        runCurrent()
        val remote = client.sessions.single()
        remote.transcript("a", 0, "original", true)
        runCurrent()
        remote.transcript("a", 0, "invalid rewrite", false)
        runCurrent()
        assertEquals(LiveInterpreterPhase.PAUSED, controller.state.value.phase)
        assertEquals("original", controller.state.value.segments.single().text)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, client.sessions.size)
    }

    @Test
    fun `stop during reconnect prevents any later automatic restart`() = runTest {
        val client = FakeClient()
        val controller = LiveInterpreterController(client, client, FakeMicrophone(), backgroundScope, listOf(100))
        controller.start(selection)
        runCurrent()
        client.sessions.single().output.close(LiveTranscriptionException("network", true))
        runCurrent()
        controller.stop()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(LiveInterpreterPhase.STOPPED, controller.state.value.phase)
        assertEquals(1, client.sessions.size)
    }

    @Test
    fun `retry attempts are bounded when startup keeps failing`() = runTest {
        val client = FakeClient().apply { startFailure = LiveTranscriptionException("network", true) }
        val microphone = FakeMicrophone()
        val controller = LiveInterpreterController(client, client, microphone, backgroundScope, listOf(10, 20))
        controller.start(selection)
        runCurrent()
        advanceTimeBy(10)
        runCurrent()
        advanceTimeBy(20)
        runCurrent()
        assertEquals(3, client.starts)
        assertEquals(LiveInterpreterPhase.PAUSED, controller.state.value.phase)
        assertTrue(microphone.captures.isEmpty())
    }

    @Test
    fun `owner disposal releases microphone and remote session`() = runTest {
        val client = FakeClient()
        val microphone = FakeMicrophone()
        val controller = LiveInterpreterController(client, client, microphone, backgroundScope)
        controller.start(selection)
        runCurrent()
        controller.cancel()
        runCurrent()
        assertTrue(microphone.captures.single().cancelled)
        assertTrue(client.sessions.single().cancelled)
        assertTrue(client.sessions.single().closed)
        assertEquals(LiveInterpreterPhase.STOPPED, controller.state.value.phase)
    }

    @Test
    fun `empty final removes an unconfirmed hypothesis instead of publishing it`() = runTest {
        val client = FakeClient()
        val controller = LiveInterpreterController(client, client, FakeMicrophone(), backgroundScope)
        controller.start(selection)
        runCurrent()
        val remote = client.sessions.single()
        remote.transcript("a", null, "unconfirmed", false)
        runCurrent()
        remote.transcript("a", 0, "", true)
        runCurrent()
        assertTrue(controller.state.value.segments.isEmpty())
        controller.stop()
        runCurrent()
    }

    @Test
    fun `flush timeout preserves unfinished original and is not reported as successful stop`() = runTest {
        val client = FakeClient()
        val controller = LiveInterpreterController(client, client, FakeMicrophone(), backgroundScope)
        controller.start(selection)
        runCurrent()
        val remote = client.sessions.single()
        remote.suppressStopEvent = true
        remote.transcript("a", null, "unfinished original", false)
        runCurrent()
        controller.stop()
        runCurrent()
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(LiveInterpreterPhase.PAUSED, controller.state.value.phase)
        assertEquals("unfinished original", controller.state.value.segments.single().text)
        assertTrue(controller.state.value.segments.single().interrupted)
        assertTrue(controller.state.value.entries.any { it is LiveTranscriptEntry.Gap })
        assertTrue(remote.cancelled)
        assertTrue(remote.closed)
    }

    @Test
    fun `language hint parsing normalizes user input without implementing a language allowlist`() {
        assertEquals(listOf("he", "en", "ru"), parseLiveLanguageHints(" HE, en; ru HE "))
        assertEquals(emptyList(), parseLiveLanguageHints("  "))
        assertEquals(listOf("zz"), parseLiveLanguageHints("zz"))
        assertFailsWith<IllegalArgumentException> { parseLiveLanguageHints("Hebrew") }
    }

    @Test
    fun `custom interface locale without an ISO 639-1 primary does not require Soniox`() = runTest {
        val controller = LiveInterpreterController(
            FakeClient(), FakeClient(), FakeMicrophone(), backgroundScope,
            initialNativeTranslationLanguage = "fil-PH",
        )
        assertEquals(null, controller.state.value.nativeTranslationLanguage)
        controller.useInterfaceNativeTranslationLanguage("abcdef-Custom")
        assertEquals(null, controller.state.value.nativeTranslationLanguage)
    }

    @Test
    fun `Soniox native targets use the ISO 639-1 primary language`() = runTest {
        val controller = LiveInterpreterController(
            FakeClient(), FakeClient(), FakeMicrophone(), backgroundScope,
            initialNativeTranslationLanguage = "pt-BR",
        )
        assertEquals("pt", controller.state.value.nativeTranslationLanguage)
        controller.useInterfaceNativeTranslationLanguage("zh-Hant")
        assertEquals("zh", controller.state.value.nativeTranslationLanguage)
        controller.setNativeTranslationLanguage("pt-PT")
        controller.useInterfaceNativeTranslationLanguage("en-US")
        assertEquals("pt", controller.state.value.nativeTranslationLanguage)
        assertFailsWith<IllegalArgumentException> { controller.setNativeTranslationLanguage("eng-US") }
    }

    @Test
    fun `Soniox endpoint detection defaults off and is immutable while running`() = runTest {
        val client = FakeClient()
        val controller = LiveInterpreterController(client, client, FakeMicrophone(), backgroundScope)
        assertFalse(controller.state.value.sonioxEndpointDetectionEnabled)

        controller.setSonioxEndpointDetectionEnabled(true)
        controller.start(selection, sonioxEndpointDetectionEnabled = true)
        runCurrent()

        assertEquals(listOf(true), client.sonioxEndpointDetectionValues)
        assertTrue(controller.state.value.activeSonioxEndpointDetectionEnabled)
        assertFailsWith<IllegalStateException> { controller.setSonioxEndpointDetectionEnabled(false) }

        controller.stop()
        runCurrent()
        controller.setSonioxEndpointDetectionEnabled(false)
        assertFalse(controller.state.value.sonioxEndpointDetectionEnabled)
    }

    @Test
    fun `native Soniox translation is displayed and suppresses duplicate text translation`() = runTest {
        val client = FakeClient()
        val controller = LiveInterpreterController(
            client, client, FakeMicrophone(), backgroundScope,
            initialTranslationLanguages = listOf("ru"),
            initialNativeTranslationLanguage = "ru",
        )
        controller.start(selection, "ru")
        runCurrent()
        assertEquals(listOf<String?>("ru"), client.nativeTranslationLanguages)
        val remote = client.sessions.single()
        remote.transcript("one", 0, "שלום.", true)
        remote.nativeTranslation("one", 0, "Привет.", false, "ru", "he", "2")
        remote.nativeTranslation("one", 0, "Здравствуйте.", true, "ru", "he", "2")
        runCurrent()
        val id = "${remote.sessionId}/one"
        assertEquals("Здравствуйте.", controller.state.value.nativeTranslations.getValue(id).text)
        assertTrue(controller.state.value.nativeTranslations.getValue(id).isFinal)
        assertEquals("ru", controller.translations.state.value.nativeLanguage)
        assertTrue(controller.translations.state.value.columns["ru"]?.values.orEmpty().isEmpty())
        controller.stop()
        runCurrent()
        assertEquals(LiveInterpreterPhase.STOPPED, controller.state.value.phase)
    }

    @Test
    fun `translation failures and language changes do not interrupt microphone capture`() = runTest {
        val native = FakeClient()
        var failRussian = true
        val requests = mutableListOf<com.gromozeka.remote.protocol.TranslateLiveTextRequest>()
        val client = object : RealtimeTranscriptionClient by native, LiveTranslationClient {
            override suspend fun translate(request: com.gromozeka.remote.protocol.TranslateLiveTextRequest): com.gromozeka.remote.protocol.LiveTextTranslatedResponse {
                requests += request
                check(request.targetLanguage != "ru" || !failRussian) { "Synthetic translation failure" }
                return com.gromozeka.remote.protocol.LiveTextTranslatedResponse(request.revision, request.targetLanguage,
                    request.blocks.map { com.gromozeka.remote.protocol.TranslatedLiveBlock(it.id, "${request.targetLanguage}:${it.text}") })
            }
        }
        val microphone = FakeMicrophone()
        val controller = LiveInterpreterController(client, client, microphone, backgroundScope, initialTranslationLanguages = listOf("ru"))
        controller.start(AiRuntimeSelection(AiModelConfiguration.Id("asr-test")))
        runCurrent()
        native.sessions.single().transcript("one", 0, "Original stays unchanged.", true)
        runCurrent()
        assertEquals(LiveInterpreterPhase.LISTENING, controller.state.value.phase)
        assertTrue(controller.translations.state.value.columns.getValue("ru").error != null)
        controller.translations.setLanguages(listOf("ru", "he"))
        runCurrent()
        assertTrue(requests.any { it.targetLanguage == "he" && it.blocks.single().text == "Original stays unchanged." })
        failRussian = false
        controller.translations.retry("ru")
        runCurrent()
        assertEquals("Original stays unchanged.", controller.state.value.segments.single().text)
        assertEquals(LiveInterpreterPhase.LISTENING, controller.state.value.phase)
        assertEquals(1, native.starts)
        assertTrue(!microphone.captures.single().cancelled)
        controller.stop()
        runCurrent()
        assertEquals(LiveInterpreterPhase.STOPPED, controller.state.value.phase)
        assertTrue(!native.sessions.single().cancelled)
        assertTrue(controller.translations.state.value.captureFinished)
    }

    @Test
    fun `synchronously completed Stop cannot be overwritten with stopping state`() = runTest {
        val client = FakeClient()
        val immediateScope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val controller = LiveInterpreterController(client, client, FakeMicrophone(), immediateScope)
        controller.start(selection)
        assertEquals(LiveInterpreterPhase.LISTENING, controller.state.value.phase)
        controller.stop()
        assertTrue(client.sessions.single().closed)
        assertEquals(LiveInterpreterPhase.STOPPED, controller.state.value.phase)
    }

    private val LiveInterpreterState.segments: List<LiveTranscriptEntry.Segment>
        get() = entries.filterIsInstance<LiveTranscriptEntry.Segment>()

    private class FakeClient : RealtimeTranscriptionClient, LiveTranslationClient {
        override suspend fun translate(request: com.gromozeka.remote.protocol.TranslateLiveTextRequest): com.gromozeka.remote.protocol.LiveTextTranslatedResponse =
            error("Unexpected translation in an ASR-only test")
        var starts = 0
        var startFailure: Exception? = null
        val sessions = mutableListOf<FakeRemote>()
        val languages = mutableListOf<List<String>>()
        val nativeTranslationLanguages = mutableListOf<String?>()
        val sonioxEndpointDetectionValues = mutableListOf<Boolean>()

        override suspend fun start(
            languages: List<String>,
            selection: AiRuntimeSelection?,
            nativeTranslationLanguage: String?,
            sonioxEndpointDetectionEnabled: Boolean,
            resultMode: RealtimeTranscriptionResultMode,
            sessionId: String,
        ): RealtimeTranscriptionRemoteSession {
            starts += 1
            this.languages += languages.toList()
            nativeTranslationLanguages += nativeTranslationLanguage
            sonioxEndpointDetectionValues += sonioxEndpointDetectionEnabled
            startFailure?.let { throw it }
            return FakeRemote(sessionId).also { sessions += it }
        }
    }

    private class FakeRemote(override val sessionId: String) : RealtimeTranscriptionRemoteSession {
        val output = Channel<ServerPayload>(Channel.UNLIMITED)
        override val events = output.receiveAsFlow()
        var closed = false
        var cancelled = false
        var suppressStopEvent = false
        private var stopped = false
        init { output.trySend(LiveInterpreterStatusEvent(sessionId, "interpreter.status.listening")) }
        suspend fun transcript(id: String, position: Int?, text: String, final: Boolean) {
            output.send(LiveInterpreterTranscriptEvent(sessionId, id, position, text, final))
        }
        suspend fun nativeTranslation(
            id: String,
            position: Int,
            text: String,
            final: Boolean,
            targetLanguage: String,
            sourceLanguage: String?,
            speakerId: String?,
        ) {
            output.send(LiveInterpreterNativeTranslationEvent(
                sessionId, id, position, text, final, targetLanguage, sourceLanguage, speakerId,
            ))
        }
        override suspend fun sendAudioChunk(chunk: PcmAudioChunk) = Unit
        override suspend fun stop() {
            if (stopped) return
            stopped = true
            if (suppressStopEvent) return
            output.send(LiveInterpreterStoppedEvent(sessionId))
            output.close()
        }
        override suspend fun cancel() { cancelled = true; output.close() }
        override suspend fun close() { closed = true; output.close() }
    }

    private class FakeMicrophone : ClientPcmAudioStreamer {
        override val unavailableReason: LocalizedText? = null
        val captures = mutableListOf<FakeCapture>()
        override suspend fun start(scope: CoroutineScope, onChunk: suspend (PcmAudioChunk) -> Unit): ClientPcmAudioStreamingSession =
            FakeCapture(scope).also { captures += it }
    }

    private class FakeCapture(scope: CoroutineScope) : ClientPcmAudioStreamingSession {
        override val failure = CompletableDeferred<Throwable>()
        private val gate = CompletableDeferred<Unit>()
        private val job: Job = scope.launch { gate.await() }
        var cancelled = false
        var stopped = false
        override suspend fun stop() { stopped = true; job.cancelAndJoin() }
        override suspend fun cancel() { cancelled = true; job.cancelAndJoin() }
    }
}
