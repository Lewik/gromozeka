package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.infrastructure.ai.runtime.SdkHttpClientPool
import com.gromozeka.infrastructure.ai.runtime.TestAiAdmission
import com.gromozeka.infrastructure.ai.speech.SpeechTranscriptionService
import kotlin.test.AfterTest

import com.gromozeka.domain.model.AppMode
import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.AiCatalogSnapshot
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaRequest
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaSnapshot
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.AiEmbeddingResponse
import com.gromozeka.domain.service.AiEmbeddingVector
import com.gromozeka.domain.service.AiRequestResponseExecutionClient
import com.gromozeka.domain.service.AiSpeechSynthesisRequest
import com.gromozeka.domain.service.AiSpeechSynthesisResponse
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.AudioController
import com.gromozeka.domain.service.ConversationRuntimeCapability
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.ConversationRuntimeWorkerIdentity
import com.gromozeka.domain.service.ConversationRuntimeWorkerSessionId
import com.gromozeka.domain.service.ConversationRuntimeWorkerTargetResolver
import com.gromozeka.domain.service.DirectAiSpeechToTextProvider
import com.gromozeka.domain.service.DirectLocalSpeechToTextProvider
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.domain.service.SpeechTranscriptionTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SpeechExecutionRoutingTest {
    private val httpClients = SdkHttpClientPool()

    @AfterTest
    fun closeHttpClients() = httpClients.close()

    private val selection = AiRuntimeSelection(AiModelConfiguration.Id("speech-model-config"))
    private val workerIdentity = ConversationRuntimeWorkerIdentity(
        workerId = ConversationRuntimeWorkerId("speech-worker"),
        sessionId = ConversationRuntimeWorkerSessionId("speech-session"),
    )

    @Test
    fun `finite speech transcription and synthesis use the exact configured Worker`() = runBlocking {
        val settings = TestSettingsProvider()
        val configuration = TestAiConfigurationProvider(
            selection = selection,
            target = AiExecutionTarget.Worker(workerIdentity.workerId.value),
        )
        val remoteClient = RecordingRemoteClient()
        val resolver = RecordingWorkerTargetResolver(workerIdentity)
        val clientFactory = OpenAiSdkClientFactory(settings, httpClients)
        val stt = SpeechTranscriptionService(
            settingsProvider = settings,
            aiConfigurationProvider = configuration,
            aiProvider = UnusedAiSpeechToTextProvider,
            localProvider = UnusedLocalSpeechToTextProvider,
            workerTargetResolver = resolver,
            remoteClients = listOf(remoteClient),
        )
        val tts = TtsService(
            settingsProvider = settings,
            aiConfigurationProvider = configuration,
            audioController = NoOpAudioController,
            workerTargetResolver = resolver,
            remoteClients = listOf(remoteClient),
            directProvider = OpenAiSpeechSynthesisExecutor(clientFactory, admission = TestAiAdmission()),
        )

        assertEquals(
            "remote transcript",
            stt.transcribe(
                audioData = byteArrayOf(1),
                format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
            ),
        )
        val audioFile = assertNotNull(tts.generateSpeech("Hello"))
        try {
            assertContentEquals(remoteClient.synthesisResponse.audioData, audioFile.readBytes())
        } finally {
            audioFile.delete()
        }

        assertEquals(workerIdentity, remoteClient.transcriptionTarget)
        assertIs<SpeechTranscriptionTarget.ConfiguredModel>(remoteClient.transcriptionExecutionTarget)
        assertEquals(workerIdentity, remoteClient.synthesisTarget)
        assertEquals(
            listOf(
                workerIdentity.workerId to ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
                workerIdentity.workerId to ConversationRuntimeCapability.AI_REQUEST_RESPONSE,
            ),
            resolver.requests,
        )
    }

    @Test
    fun `finite local Whisper transcription stays outside the configured AI runtime`() = runBlocking {
        val settings = TestSettingsProvider(UserProfile.SpeechSettings.SpeechToText.Backend.LOCAL_WHISPER)
        val configuration = TestAiConfigurationProvider(selection, AiExecutionTarget.Server)
        val localProvider = RecordingLocalSpeechToTextProvider()
        val stt = SpeechTranscriptionService(
            settingsProvider = settings,
            aiConfigurationProvider = configuration,
            aiProvider = UnusedAiSpeechToTextProvider,
            localProvider = localProvider,
            workerTargetResolver = RecordingWorkerTargetResolver(workerIdentity),
            remoteClients = emptyList(),
        )

        assertEquals(
            "local transcript",
            stt.transcribe(
                audioData = byteArrayOf(1),
                format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
            ),
        )
        assertEquals(listOf(settings.userProfile.speechSettings.speechToText.localWhisper), localProvider.settings)
    }

    @Test
    fun `live speech synthesis rejects Worker-targeted connections without fallback`() = runBlocking {
        val settings = TestSettingsProvider()
        val configuration = TestAiConfigurationProvider(
            selection = selection,
            target = AiExecutionTarget.Worker(workerIdentity.workerId.value),
        )
        val remoteClient = RecordingRemoteClient()
        val resolver = RecordingWorkerTargetResolver(workerIdentity)
        val clientFactory = OpenAiSdkClientFactory(settings, httpClients)
        val tts = TtsService(
            settingsProvider = settings,
            aiConfigurationProvider = configuration,
            audioController = NoOpAudioController,
            workerTargetResolver = resolver,
            remoteClients = listOf(remoteClient),
            directProvider = OpenAiSpeechSynthesisExecutor(clientFactory, admission = TestAiAdmission()),
        )

        val error = assertFailsWith<IllegalArgumentException> {
            tts.streamSpeechPcm("Hello").toList()
        }

        assertTrue(error.message.orEmpty().contains("Server-targeted"))
        assertEquals(0, remoteClient.synthesisCalls)
    }

    private class TestSettingsProvider(
        backend: UserProfile.SpeechSettings.SpeechToText.Backend =
            UserProfile.SpeechSettings.SpeechToText.Backend.CONFIGURED_MODEL,
    ) : SettingsProvider {
        override val userProfile = UserProfile(
            speechSettings = UserProfile.SpeechSettings(
                speechToText = UserProfile.SpeechSettings.SpeechToText(
                    enabled = true,
                    backend = backend,
                    mainLanguageCode = "en",
                ),
                textToSpeech = UserProfile.SpeechSettings.TextToSpeech(
                    enabled = true,
                    voice = "marin",
                    speed = 1.0f,
                ),
            )
        )
        override val userDeviceSettings = UserDeviceSettings.Desktop()
        override val mode = AppMode.TEST
        override val homeDirectory = System.getProperty("java.io.tmpdir")
    }

    private class TestAiConfigurationProvider(
        private val selection: AiRuntimeSelection,
        target: AiExecutionTarget,
    ) : AiConfigurationProvider {
        private val connection = AiConnection.OpenAiApi(
            id = AiConnection.Id("speech-connection"),
            displayName = "Speech connection",
            enabled = true,
            executionTarget = target,
        )
        private val modelConfiguration = AiModelConfiguration(
            id = selection.modelConfigurationId,
            connectionId = connection.id,
            providerModelId = "speech-model",
            displayName = "Speech model",
        )
        private val modelSpec = AiModelSpec(
            id = modelConfiguration.providerModelId,
            provider = AiProvider.OPENAI,
            capabilities = setOf(
                AiModelCapability.SPEECH_TO_TEXT,
                AiModelCapability.TEXT_TO_SPEECH,
            ),
        )

        override val snapshotFlow = MutableStateFlow<AiCatalogSnapshot?>(null)
        override val snapshot: AiCatalogSnapshot
            get() = error("Catalog snapshot is outside this test")

        override fun runtimeSelectionFor(purpose: AiRuntimeAssignment.Purpose): AiRuntimeSelection = selection

        override fun resolveAiRuntime(selection: AiRuntimeSelection): ResolvedAiRuntime {
            assertEquals(modelConfiguration.id, selection.modelConfigurationId)
            return ResolvedAiRuntime(connection, modelConfiguration, modelSpec)
        }
    }

    private class RecordingWorkerTargetResolver(
        private val identity: ConversationRuntimeWorkerIdentity,
    ) : ConversationRuntimeWorkerTargetResolver {
        val requests = mutableListOf<Pair<ConversationRuntimeWorkerId, ConversationRuntimeCapability>>()

        override suspend fun requireRegistered(
            workerId: ConversationRuntimeWorkerId,
            capability: ConversationRuntimeCapability,
        ): ConversationRuntimeWorkerIdentity = requireOnline(workerId, capability)

        override suspend fun requireOnline(
            workerId: ConversationRuntimeWorkerId,
            capability: ConversationRuntimeCapability,
        ): ConversationRuntimeWorkerIdentity {
            requests += workerId to capability
            return identity
        }
    }

    private class RecordingRemoteClient : AiRequestResponseExecutionClient {
        override suspend fun inspectContext(target: com.gromozeka.domain.service.ConversationRuntimeWorkerIdentity,
            runtime: com.gromozeka.domain.service.ResolvedAiRuntime, workspaceRootPath: String?,
            request: com.gromozeka.domain.model.ai.AiRuntimeRequest, allowProviderCount: Boolean): com.gromozeka.domain.model.ai.AiContextInspection = error("Unused context inspection")
        override suspend fun compact(target: com.gromozeka.domain.service.ConversationRuntimeWorkerIdentity,
            runtime: com.gromozeka.domain.service.ResolvedAiRuntime, workspaceRootPath: String?,
            request: com.gromozeka.domain.model.ai.AiRuntimeRequest): com.gromozeka.domain.model.ai.AiRuntimeResponse = error("Unused compaction")
        override suspend fun listModels(target: com.gromozeka.domain.service.ConversationRuntimeWorkerIdentity,
            connection: com.gromozeka.domain.model.ai.AiConnection, deadline: kotlin.time.Instant,
            actorUserId: com.gromozeka.domain.model.User.Id): com.gromozeka.domain.model.ai.AiConnectionModels = error("Unused model listing")

        val synthesisResponse = AiSpeechSynthesisResponse(
            audioData = byteArrayOf(1, 2, 3),
            mediaType = "audio/wav",
            fileExtension = "wav",
        )
        var transcriptionTarget: ConversationRuntimeWorkerIdentity? = null
        var transcriptionExecutionTarget: SpeechTranscriptionTarget? = null
        var synthesisTarget: ConversationRuntimeWorkerIdentity? = null
        var transcriptionCalls = 0
        var synthesisCalls = 0

        override suspend fun call(
            target: ConversationRuntimeWorkerIdentity,
            runtime: ResolvedAiRuntime,
            workspaceRootPath: String?,
            request: AiRuntimeRequest,
        ): AiRuntimeResponse = AiRuntimeResponse(emptyList())

        override suspend fun embed(
            target: ConversationRuntimeWorkerIdentity,
            runtime: ResolvedAiRuntime,
            request: AiEmbeddingRequest,
        ): AiEmbeddingResponse =
            AiEmbeddingResponse(
                modelId = "embedding-model",
                dimensions = 1,
                vectors = listOf(AiEmbeddingVector(0, listOf(1.0f))),
            )

        override suspend fun transcribe(
            target: ConversationRuntimeWorkerIdentity,
            transcriptionTarget: SpeechTranscriptionTarget,
            request: AiSpeechTranscriptionRequest,
        ): String {
            transcriptionCalls += 1
            this.transcriptionTarget = target
            transcriptionExecutionTarget = transcriptionTarget
            return "remote transcript"
        }

        override suspend fun synthesize(
            target: ConversationRuntimeWorkerIdentity,
            runtime: ResolvedAiRuntime,
            request: AiSpeechSynthesisRequest,
        ): AiSpeechSynthesisResponse {
            synthesisCalls += 1
            synthesisTarget = target
            return synthesisResponse
        }

        override suspend fun readSubscriptionQuota(
            target: ConversationRuntimeWorkerIdentity,
            request: AiSubscriptionQuotaRequest,
        ): AiSubscriptionQuotaSnapshot = error("Unused subscription quota")
    }

    private data object UnusedAiSpeechToTextProvider : DirectAiSpeechToTextProvider {
        override suspend fun transcribe(
            runtime: ResolvedAiRuntime,
            request: AiSpeechTranscriptionRequest,
        ): String = error("Unexpected direct AI transcription")
    }

    private class RecordingLocalSpeechToTextProvider : DirectLocalSpeechToTextProvider {
        val settings = mutableListOf<UserProfile.SpeechSettings.SpeechToText.LocalWhisper>()

        override suspend fun transcribe(
            settings: UserProfile.SpeechSettings.SpeechToText.LocalWhisper,
            request: AiSpeechTranscriptionRequest,
        ): String {
            this.settings += settings
            return "local transcript"
        }
    }

    private data object UnusedLocalSpeechToTextProvider : DirectLocalSpeechToTextProvider {
        override suspend fun transcribe(
            settings: UserProfile.SpeechSettings.SpeechToText.LocalWhisper,
            request: AiSpeechTranscriptionRequest,
        ): String = error("Unexpected local transcription")
    }

    private data object NoOpAudioController : AudioController {
        override suspend fun playAudioFile(filePath: String) = Unit

        override suspend fun stopPlayback() = Unit
    }
}
