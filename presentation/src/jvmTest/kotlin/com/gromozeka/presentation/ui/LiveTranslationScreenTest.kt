package com.gromozeka.presentation.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.gromozeka.client.LiveTranslationClient
import com.gromozeka.client.RealtimeTranscriptionClient
import com.gromozeka.client.RealtimeTranscriptionRemoteSession
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.SecretRef
import com.gromozeka.domain.model.ai.AiCatalog
import com.gromozeka.domain.model.ai.AiCatalogSnapshot
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.presentation.services.ClientPcmAudioStreamer
import com.gromozeka.presentation.services.ClientPcmAudioStreamingSession
import com.gromozeka.presentation.services.LiveInterpreterController
import com.gromozeka.presentation.services.LiveInterpreterPhase
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.services.translation.data.Translation
import com.gromozeka.remote.protocol.LiveInterpreterFailedEvent
import com.gromozeka.remote.protocol.LiveInterpreterStatusEvent
import com.gromozeka.remote.protocol.LiveInterpreterStoppedEvent
import com.gromozeka.remote.protocol.LiveInterpreterTranscriptEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import com.gromozeka.remote.protocol.LiveTextTranslatedResponse
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.remote.protocol.ServerPayload
import com.gromozeka.remote.protocol.TranslateLiveTextRequest
import com.gromozeka.remote.protocol.TranslatedLiveBlock
import com.gromozeka.shared.localization.BundledTranslations
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveTranslationScreenTest {
    @Test
    fun `language multiselect stays usable during capture and added column receives the existing original`() = runComposeUiTest {
        val client = FakeClient()
        val configuration = configuration()
        lateinit var controller: LiveInterpreterController
        setContent {
            val scope = rememberCoroutineScope()
            controller = remember { LiveInterpreterController(client, client, FakeMicrophone(), scope,
                initialTranslationLanguages = listOf("en")) }
            DisposableEffect(controller) { onDispose { controller.cancel() } }
            TranslationProvider(Translation(BundledTranslations.english)) {
                MaterialTheme { Box(Modifier.size(1_200.dp, 800.dp)) { LiveInterpreterScreen(controller, configuration) } }
            }
        }
        onNodeWithText("Semantic endpoints").assertDoesNotExist()
        runOnIdle { controller.start(AiRuntimeSelection(AiModelConfiguration.Id("ui-model"))) }
        waitUntil(timeoutMillis = 5_000) { controller.state.value.phase == LiveInterpreterPhase.LISTENING }
        val original = "Original paragraph. Another sentence in the same block."
        runOnIdle { client.output.trySend(LiveInterpreterTranscriptEvent(
            "ui-session", "turn", 0, original, true,
            speakerId = "2", language = "en", startMillis = 100, endMillis = 1_500,
        )) }
        waitUntil(timeoutMillis = 5_000) { controller.translations.state.value.columns["en"]?.values?.isNotEmpty() == true }
        onNodeWithText("Translate into: en").performClick()
        onNodeWithText("(he)", substring = true).performClick()
        waitUntil(timeoutMillis = 5_000) { controller.translations.state.value.columns["he"]?.values?.isNotEmpty() == true }
        runOnIdle {
            assertEquals(LiveInterpreterPhase.LISTENING, controller.state.value.phase)
            assertEquals(listOf("en", "he"), controller.translations.state.value.languages)
            assertTrue(client.requests.any { it.targetLanguage == "he" && it.blocks.single().text == original })
        }
        // Close the popup before asserting content in the main semantics tree.
        onNodeWithText("Translate into: en, he").performClick()
        onNodeWithText("he:$original").assertExists()
        onNodeWithText("en:$original").assertExists()
        onNodeWithText(original).assertExists()
        onNodeWithText("Speaker 2").assertExists()
    }

    @Test
    fun `paused session keeps its active target and applies a pending interface default after Stop`() = runComposeUiTest {
        val client = FakeClient()
        val configuration = configuration(soniox = true)
        lateinit var controller: LiveInterpreterController
        setContent {
            val scope = rememberCoroutineScope()
            controller = remember {
                LiveInterpreterController(client, client, FakeMicrophone(), scope, initialNativeTranslationLanguage = "en")
            }
            DisposableEffect(controller) { onDispose { controller.cancel() } }
            TranslationProvider(Translation(BundledTranslations.english)) {
                MaterialTheme { Box(Modifier.size(1_200.dp, 800.dp)) { LiveInterpreterScreen(controller, configuration) } }
            }
        }

        onNodeWithText("Start").assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 5_000) { controller.state.value.phase == LiveInterpreterPhase.LISTENING }
        runOnIdle {
            client.output.trySend(LiveInterpreterFailedEvent("ui-session", "Synthetic failure", retryable = false))
        }
        waitUntil(timeoutMillis = 5_000) { controller.state.value.phase == LiveInterpreterPhase.PAUSED }
        runOnIdle { controller.useInterfaceNativeTranslationLanguage("ru") }
        runOnIdle {
            assertEquals("ru", controller.state.value.nativeTranslationLanguage)
            assertEquals("en", controller.state.value.activeNativeTranslationLanguage)
        }

        onNodeWithText("Transcription model: Soniox model").assertIsNotEnabled()
        onNodeWithText("Resume").assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 5_000) {
            controller.state.value.phase == LiveInterpreterPhase.LISTENING && client.nativeTranslationLanguages.size == 2
        }
        runOnIdle { assertEquals(listOf<String?>("en", "en"), client.nativeTranslationLanguages) }

        onNodeWithText("Stop").assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 5_000) { controller.state.value.phase == LiveInterpreterPhase.STOPPED }
        onNodeWithText("Transcription model: Soniox model").assertIsEnabled()
        onNodeWithText("Start").assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 5_000) {
            controller.state.value.phase == LiveInterpreterPhase.LISTENING && client.nativeTranslationLanguages.size == 3
        }
        runOnIdle { assertEquals(listOf<String?>("en", "en", "ru"), client.nativeTranslationLanguages) }
        onNodeWithText("Stop").performClick()
    }

    @Test
    fun `custom interface locale does not require a Soniox target`() = runComposeUiTest {
        val configuration = configuration()
        lateinit var controller: LiveInterpreterController
        setContent {
            val scope = rememberCoroutineScope()
            controller = remember {
                LiveInterpreterController(
                    FakeClient(), FakeClient(), FakeMicrophone(), scope,
                    initialTranslationLanguages = listOf("fil-PH"),
                    initialNativeTranslationLanguage = "fil-PH",
                )
            }
            DisposableEffect(controller) { onDispose { controller.cancel() } }
            TranslationProvider(Translation(BundledTranslations.english)) {
                MaterialTheme { Box(Modifier.size(1_200.dp, 800.dp)) { LiveInterpreterScreen(controller, configuration) } }
            }
        }

        onNodeWithText("Start").assertIsEnabled()
        runOnIdle { assertEquals(null, controller.state.value.nativeTranslationLanguage) }
    }

    @Test
    fun `Soniox Live 2 is selectable`() = runComposeUiTest {
        val configuration = configuration(soniox = true)
        val client = FakeClient()
        lateinit var controller: LiveInterpreterController
        setContent {
            val scope = rememberCoroutineScope()
            controller = remember { LiveInterpreterController(client, client, FakeMicrophone(), scope) }
            DisposableEffect(controller) { onDispose { controller.cancel() } }
            TranslationProvider(Translation(BundledTranslations.english)) {
                MaterialTheme { Box(Modifier.size(1_200.dp, 800.dp)) { LiveInterpreterScreen(controller, configuration) } }
            }
        }

        onNodeWithText("Transcription model: Soniox model").assertIsEnabled()
        onNodeWithText("Semantic endpoints").assertExists()
        runOnIdle { controller.setSonioxEndpointDetectionEnabled(true) }
        onNodeWithText("More natural utterance boundaries", substring = true).assertExists()
        onNodeWithText("Start").assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 5_000) {
            controller.state.value.phase == LiveInterpreterPhase.LISTENING &&
                client.sonioxEndpointDetectionValues == listOf(true)
        }
        onNodeWithText("Stop").performClick()
    }

    @Test
    fun `non OpenAI Worker model is selectable for text translation`() = runComposeUiTest {
        val configuration = configuration(anthropicTranslation = true)
        lateinit var controller: LiveInterpreterController
        setContent {
            val scope = rememberCoroutineScope()
            controller = remember { LiveInterpreterController(FakeClient(), FakeClient(), FakeMicrophone(), scope) }
            DisposableEffect(controller) { onDispose { controller.cancel() } }
            TranslationProvider(Translation(BundledTranslations.english)) {
                MaterialTheme { Box(Modifier.size(1_200.dp, 800.dp)) { LiveInterpreterScreen(controller, configuration) } }
            }
        }

        onNodeWithText("Translation model: Claude translation").assertIsEnabled()
        onNodeWithText("Start").assertIsEnabled()
    }

    private fun configuration(
        providerModelId: String = "gpt-transcribe",
        soniox: Boolean = false,
        anthropicTranslation: Boolean = false,
    ): AiConfigurationProvider {
        val connection = AiConnection.OpenAiApi(AiConnection.Id("ui-openai"), "OpenAI", enabled = true,
            apiKey = SecretRef.EnvironmentVariable("OPENAI_API_KEY"))
        val model = AiModelConfiguration(AiModelConfiguration.Id("ui-model"), connection.id, providerModelId, "UI model")
        val required = AiRuntimeAssignment.Purpose.entries.filter { it.requiresExplicitAssignment }
        val spec = AiModelSpec(providerModelId, AiProvider.OPENAI,
            required.flatMap { it.requiredCapabilities }.toSet() + AiModelCapability.STRUCTURED_OUTPUT,
            limits = AiModelSpec.Limits(
                textGeneration = AiModelSpec.Limits.TextGeneration(128_000),
                embeddings = AiModelSpec.Limits.Embeddings(dimensions = 2),
            ))
        val sonioxConnection = AiConnection.SonioxApi(AiConnection.Id("ui-soniox"), "Soniox", enabled = true,
            apiKey = SecretRef.EnvironmentVariable("SONIOX_API_KEY"))
        val sonioxModel = AiModelConfiguration(AiModelConfiguration.Id("ui-soniox-model"), sonioxConnection.id,
            "stt-rt-v6", "Soniox model")
        val sonioxSpec = AiModelSpec("stt-rt-v6", AiProvider.SONIOX,
            setOf(AiModelCapability.REALTIME_TRANSCRIPTION, AiModelCapability.SPEAKER_DIARIZATION))
        val anthropicConnection = AiConnection.AnthropicApi(
            AiConnection.Id("ui-anthropic"),
            "Anthropic",
            apiKey = SecretRef.EnvironmentVariable("ANTHROPIC_API_KEY"),
            executionTarget = AiExecutionTarget.Worker("translation-worker"),
        )
        val anthropicModel = AiModelConfiguration(
            AiModelConfiguration.Id("ui-anthropic-model"),
            anthropicConnection.id,
            "claude-opus-5-5",
            "Claude translation",
        )
        val anthropicSpec = AiModelSpec(
            "claude-opus-5-5",
            AiProvider.ANTHROPIC,
            setOf(AiModelCapability.TEXT_GENERATION, AiModelCapability.STRUCTURED_OUTPUT),
            limits = AiModelSpec.Limits(textGeneration = AiModelSpec.Limits.TextGeneration(128_000)),
        )
        val assignments = (required + AiRuntimeAssignment.Purpose.LIVE_TRANSLATION).map { purpose ->
            val selected = when {
                soniox && purpose == AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION -> sonioxModel.id
                anthropicTranslation && purpose == AiRuntimeAssignment.Purpose.LIVE_TRANSLATION -> anthropicModel.id
                else -> model.id
            }
            AiRuntimeAssignment(purpose, AiRuntimeSelection(selected))
        }
        val value = AiCatalogSnapshot(AiCatalog(
            connections = buildList {
                add(connection)
                if (soniox) add(sonioxConnection)
                if (anthropicTranslation) add(anthropicConnection)
            },
            modelSpecs = buildList {
                add(spec)
                if (soniox) add(sonioxSpec)
                if (anthropicTranslation) add(anthropicSpec)
            },
            modelConfigurations = buildList {
                add(model)
                if (soniox) add(sonioxModel)
                if (anthropicTranslation) add(anthropicModel)
            },
            runtimeAssignments = assignments,
            defaultAgentId = AgentDefinition.Id("ui-agent"),
        ), 0)
        return object : AiConfigurationProvider {
            override val snapshotFlow = MutableStateFlow<AiCatalogSnapshot?>(value)
            override val snapshot: AiCatalogSnapshot get() = value
            override fun resolveAiRuntime(selection: AiRuntimeSelection): ResolvedAiRuntime =
                requireNotNull(value.resolveRuntimeIfAvailable(selection))
        }
    }

    private class FakeClient : RealtimeTranscriptionClient, LiveTranslationClient {
        var output = Channel<ServerPayload>(Channel.UNLIMITED)
            private set
        val requests = mutableListOf<TranslateLiveTextRequest>()
        val nativeTranslationLanguages = mutableListOf<String?>()
        val sonioxEndpointDetectionValues = mutableListOf<Boolean>()
        var stops = 0
        var closes = 0
        override suspend fun start(
            languages: List<String>,
            selection: AiRuntimeSelection?,
            nativeTranslationLanguage: String?,
            sonioxEndpointDetectionEnabled: Boolean,
            resultMode: RealtimeTranscriptionResultMode,
            sessionId: String,
        ): RealtimeTranscriptionRemoteSession {
            nativeTranslationLanguages += nativeTranslationLanguage
            sonioxEndpointDetectionValues += sonioxEndpointDetectionEnabled
            val sessionOutput = Channel<ServerPayload>(Channel.UNLIMITED)
            output = sessionOutput
            sessionOutput.trySend(LiveInterpreterStatusEvent("ui-session", "interpreter.status.listening"))
            return object : RealtimeTranscriptionRemoteSession {
                override val sessionId = "ui-session"
                override val events = sessionOutput.receiveAsFlow()
                override suspend fun sendAudioChunk(chunk: PcmAudioChunk) = Unit
                override suspend fun stop() {
                    stops += 1
                    sessionOutput.send(LiveInterpreterStoppedEvent(this.sessionId))
                    sessionOutput.close()
                }
                override suspend fun cancel() { sessionOutput.close() }
                override suspend fun close() { closes += 1; sessionOutput.close() }
            }
        }
        override suspend fun translate(request: TranslateLiveTextRequest): LiveTextTranslatedResponse {
            requests += request
            return LiveTextTranslatedResponse(request.revision, request.targetLanguage,
                request.blocks.map { TranslatedLiveBlock(it.id, "${request.targetLanguage}:${it.text}") })
        }
    }
    private class FakeMicrophone : ClientPcmAudioStreamer {
        var stops = 0
        var cancels = 0
        override val unavailableReason: LocalizedText? = null
        override suspend fun start(scope: CoroutineScope, onChunk: suspend (PcmAudioChunk) -> Unit) =
            object : ClientPcmAudioStreamingSession {
                override val failure = CompletableDeferred<Throwable>()
                override suspend fun stop() { stops += 1 }
                override suspend fun cancel() { cancels += 1 }
            }
    }
}
