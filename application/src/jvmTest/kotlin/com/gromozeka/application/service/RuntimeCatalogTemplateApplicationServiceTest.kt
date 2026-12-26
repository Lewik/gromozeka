package com.gromozeka.application.service

import com.gromozeka.domain.model.AGENT_COLLABORATION_TOOL_NAMES
import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.Prompt
import com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults
import com.gromozeka.domain.model.SecretRef
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelBehavior
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiReasoningConfig
import com.gromozeka.domain.model.ai.AiReasoningDisplay
import com.gromozeka.domain.model.ai.AiReasoningEffort
import com.gromozeka.domain.model.ai.AiReasoningMode
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.tool.ToolAccessPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RuntimeCatalogTemplateApplicationServiceTest {
    @Test
    fun seedsOperatorAsOrdinaryAgentWithPreloadedTools() {
        val seed = RuntimeCatalogTemplateApplicationService().createSeed()
        val operator = seed.agents.single { it.id == RuntimeCatalogTemplateDefaults.operatorAgentId }
        val configuration = seed.aiCatalog.modelConfigurations.single { it.id == operator.runtimeSelection.modelConfigurationId }

        assertEquals("Оператор", operator.name)
        assertEquals(RuntimeCatalogTemplateDefaults.defaultAgentId, seed.aiCatalog.defaultAgentId)
        assertIs<AiConnection.OpenAiSubscription>(seed.aiCatalog.connectionFor(configuration))
        val capabilities = requireNotNull(seed.aiCatalog.modelSpecFor(configuration)).capabilities
        assertTrue(AiModelCapability.IMAGE_INPUT in capabilities)
        assertTrue(AiModelCapability.TOOL_CALLING in capabilities)
        assertEquals(ToolAccessPolicy.DenyListed(), operator.toolAccess)
        assertTrue(AGENT_COLLABORATION_TOOL_NAMES.all(operator.tools.names::contains))
        assertTrue(setOf("grz_computer_targets", "grz_computer_observe", "grz_computer_act", "grz_visual", "grz_message_search")
            .all(operator.tools.names::contains))
        assertTrue(Prompt.Id("global:operator.role.md") in operator.prompts)
    }

    @Test
    fun exposesLiveAsOptionalOpenAiApiAssignmentInsteadOfTranscription() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val live = catalog.modelConfigurations.single { it.providerModelId == "gpt-live-1.2" }
        val purpose = AiRuntimeAssignment.Purpose.LIVE_VOICE
        val spec = requireNotNull(catalog.modelSpecFor(live))
        val connection = assertIs<AiConnection.OpenAiApi>(catalog.connectionFor(live))
        val subscription = catalog.connections.filterIsInstance<AiConnection.OpenAiSubscription>().single()

        assertNull(catalog.runtimeSelectionFor(purpose))
        assertTrue(purpose.accepts(connection, spec))
        assertTrue(!purpose.accepts(subscription, spec))
        assertEquals(setOf(AiModelCapability.LIVE_VOICE), spec.capabilities)
        val configured = catalog.copy(runtimeAssignments =
            catalog.runtimeAssignments + AiRuntimeAssignment(purpose, AiRuntimeSelection(live.id)))
        assertEquals(live.id, configured.runtimeSelectionFor(purpose)?.modelConfigurationId)
        assertFailsWith<IllegalArgumentException> {
            configured.copy(modelConfigurations = configured.modelConfigurations.map {
                if (it.id == live.id) it.copy(connectionId = subscription.id) else it
            })
        }
    }

    @Test
    fun loadsModelSpecsFromDefaultResource() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val spec = catalog.modelSpecs.single {
            it.provider == AiProvider.OPENAI && it.id == "gpt-5.5"
        }

        assertEquals(272_000, spec.contextWindowTokens)
        assertEquals(
            AiModelSpec.ImageInputTokenization.Patches(
                multiplierNumerator = 6,
                multiplierDenominator = 5,
                maxDimensionPixels = 6000,
                resizingPatchBudget = 10_000,
            ),
            spec.imageInputTokenization,
        )
        assertTrue(catalog.modelConfigurations.all { it.compaction == AiModelConfiguration.Compaction() })
    }

    @Test
    fun doesNotAdvertiseStructuredOutputForBedrockBeforeTheAdapterSupportsIt() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val bedrockIds = setOf(
            "anthropic.claude-sonnet-4-20250514-v1:0",
            "anthropic.claude-3-5-sonnet-20241022-v2:0",
        )
        val bedrockSpecs = catalog.modelSpecs.filter {
            it.provider == AiProvider.ANTHROPIC && it.id in bedrockIds
        }

        assertEquals(bedrockIds, bedrockSpecs.mapTo(mutableSetOf()) { it.id })
        assertTrue(bedrockSpecs.all { AiModelCapability.STRUCTURED_OUTPUT !in it.capabilities })
        assertTrue(
            AiModelCapability.STRUCTURED_OUTPUT in catalog.modelSpecs.single {
                it.provider == AiProvider.ANTHROPIC && it.id == "claude-3-5-haiku-20241022"
            }.capabilities,
        )
    }

    @Test
    fun exposesBothStreamingAndCommittedTranscriptionWithoutChangingDictationDefault() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val transcribe = catalog.modelSpecs.single { it.provider == AiProvider.OPENAI && it.id == "gpt-transcribe" }
        val live = catalog.modelSpecs.single { it.provider == AiProvider.OPENAI && it.id == "gpt-live-transcribe" }
        assertEquals(setOf(AiModelCapability.SPEECH_TO_TEXT, AiModelCapability.REALTIME_TRANSCRIPTION), transcribe.capabilities)
        assertEquals(setOf(AiModelCapability.REALTIME_TRANSCRIPTION), live.capabilities)
        assertEquals(
            AiModelConfiguration.Id("openai-api-gpt-transcribe"),
            catalog.runtimeSelectionFor(AiRuntimeAssignment.Purpose.SPEECH_TO_TEXT)?.modelConfigurationId,
        )
    }

    @Test
    fun exposesSeparateSonioxModelsForLiveAndBoundedTranscription() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val realtime = catalog.modelSpecs.single { it.provider == AiProvider.SONIOX && it.id == "stt-rt-v6" }
        assertEquals(
            setOf(AiModelCapability.REALTIME_TRANSCRIPTION, AiModelCapability.SPEAKER_DIARIZATION),
            realtime.capabilities,
        )
        val async = catalog.modelSpecs.single { it.provider == AiProvider.SONIOX && it.id == "stt-async-v6" }
        assertEquals(
            setOf(AiModelCapability.SPEECH_TO_TEXT, AiModelCapability.SPEAKER_DIARIZATION),
            async.capabilities,
        )
        val whisper = catalog.modelSpecs.single { it.provider == AiProvider.OPENAI && it.id == "whisper-1" }
        assertEquals(setOf(AiModelCapability.SPEECH_TO_TEXT), whisper.capabilities)
        val realtimeConfiguration = catalog.modelConfigurations.single {
            it.id == AiModelConfiguration.Id("soniox-api-stt-rt-v6")
        }
        val asyncConfiguration = catalog.modelConfigurations.single {
            it.id == AiModelConfiguration.Id("soniox-api-stt-async-v6")
        }
        assertEquals("soniox-api", realtimeConfiguration.connectionId.value)
        assertEquals(realtimeConfiguration.connectionId, asyncConfiguration.connectionId)
        assertEquals(false, catalog.connections.single { it.id == realtimeConfiguration.connectionId }.enabled)
        assertEquals(
            AiModelConfiguration.Id("openai-api-gpt-transcribe"),
            catalog.runtimeSelectionFor(AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION)?.modelConfigurationId,
        )
    }

    @Test
    fun exposesSeparateOpenAiTextTranslationWithoutChatFallback() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val selection = requireNotNull(catalog.runtimeSelectionFor(AiRuntimeAssignment.Purpose.TEXT_TRANSLATION))
        assertEquals(AiModelConfiguration.Id("openai-api-gpt-5.4-mini"), selection.modelConfigurationId)
        val model = catalog.modelConfigurations.single { it.id == selection.modelConfigurationId }
        assertEquals("gpt-5.4-mini", model.providerModelId)
        assertEquals("openai-api", model.connectionId.value)
        assertEquals(AiReasoningMode.ADAPTIVE, model.defaultParameters.reasoning?.mode)
        assertEquals(AiReasoningEffort.LOW, model.defaultParameters.reasoning?.effort)
        val spec = catalog.modelSpecs.single { it.provider == AiProvider.OPENAI && it.id == model.providerModelId }
        assertEquals(setOf(AiReasoningMode.DISABLED, AiReasoningMode.ADAPTIVE), spec.reasoning?.modes)
        assertEquals(setOf(AiReasoningEffort.LOW, AiReasoningEffort.MEDIUM, AiReasoningEffort.HIGH, AiReasoningEffort.XHIGH),
            spec.reasoning?.efforts)
        assertEquals(setOf(AiModelCapability.TEXT_GENERATION, AiModelCapability.STRUCTURED_OUTPUT),
            AiRuntimeAssignment.Purpose.TEXT_TRANSLATION.requiredCapabilities)
        assertEquals(null, AiRuntimeAssignment.Purpose.TEXT_TRANSLATION.fallbackPurpose)
        assertEquals(false, AiRuntimeAssignment.Purpose.TEXT_TRANSLATION.requiresExplicitAssignment)
    }

    @Test
    fun exposesDedicatedZaiGlm54WithoutUnsupportedStructuredOutput() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val connection = catalog.connections.single { it.kind == AiConnection.Kind.ZAI_API } as AiConnection.ZaiApi
        assertEquals(false, connection.enabled)
        assertEquals(AiConnection.ZaiApi.DEFAULT_BASE_URL, connection.baseUrl)
        assertEquals(SecretRef.EnvironmentVariable("ZAI_API_KEY"), connection.apiKey)

        val spec = catalog.modelSpecs.single { it.provider == AiProvider.ZAI && it.id == "glm-5.4" }
        assertEquals(setOf(AiModelCapability.TEXT_GENERATION, AiModelCapability.TOOL_CALLING), spec.capabilities)
        assertEquals(1_000_000, spec.contextWindowTokens)
        assertEquals(131_072, spec.maxOutputTokens)
        assertEquals(setOf(AiReasoningMode.ADAPTIVE), spec.reasoning?.modes)
        assertEquals(setOf(AiReasoningEffort.LOW, AiReasoningEffort.HIGH, AiReasoningEffort.MAX), spec.reasoning?.efforts)
        assertEquals(AiModelBehavior.ChatCompletionsTokenLimit.MAX_TOKENS, spec.behavior.chatCompletionsTokenLimit)
        assertEquals(false, spec.behavior.supportsForcedToolChoice)

        val configuration = catalog.modelConfigurations.single { it.id == AiModelConfiguration.Id("zai-api-glm-5.4") }
        assertEquals(connection.id, configuration.connectionId)
        assertEquals(AiModelConfiguration.AssistantResponseFormat.XML_INLINE, configuration.assistantResponseFormat)
        assertEquals(AiReasoningConfig(AiReasoningMode.ADAPTIVE, AiReasoningEffort.MAX), configuration.defaultParameters.reasoning)
    }

    @Test
    fun exposesQwen3Embedding4bWithNativeDimensions() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val spec = catalog.modelSpecs.single {
            it.provider == AiProvider.CUSTOM && it.id == "qwen3-embedding-4b"
        }

        assertEquals(setOf(AiModelCapability.EMBEDDINGS), spec.capabilities)
        assertEquals(2_560, spec.limits.embeddings?.dimensions)
        assertEquals(32_768, spec.limits.embeddings?.maxInputTokens)
    }

    @Test
    fun exposesClaudeOpus55WithAlwaysOnThinkingAndMediumEffort() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val spec = catalog.modelSpecs.single { it.provider == AiProvider.ANTHROPIC && it.id == "claude-opus-5-5" }
        assertEquals(1_000_000, spec.contextWindowTokens)
        assertEquals(128_000, spec.maxOutputTokens)
        assertTrue(catalog.modelConfigurations.all { it.compaction == AiModelConfiguration.Compaction() })
        assertEquals(setOf(AiReasoningMode.ADAPTIVE), spec.reasoning?.modes)
        assertEquals(AiReasoningEffort.entries.toSet(), spec.reasoning?.efforts)
        assertEquals(setOf(AiReasoningDisplay.SUMMARIZED, AiReasoningDisplay.OMITTED), spec.reasoning?.displays)
        val configuration = catalog.modelConfigurations.single { it.providerModelId == spec.id }
        assertEquals(AiModelConfiguration.Id("anthropic-opus-5-5"), configuration.id)
        assertEquals(AiReasoningMode.ADAPTIVE, configuration.defaultParameters.reasoning?.mode)
        assertEquals(AiReasoningEffort.MEDIUM, configuration.defaultParameters.reasoning?.effort)
        assertEquals(AiReasoningDisplay.SUMMARIZED, configuration.defaultParameters.reasoning?.display)
    }

    @Test
    fun exposesClaudeOpus5ForConfiguredAnthropicConnections() {
        val catalog = RuntimeCatalogTemplateApplicationService().getTemplates().aiCatalog
        val spec = catalog.modelSpecs.single {
            it.provider == AiProvider.ANTHROPIC && it.id == "claude-opus-5"
        }

        assertEquals(1_000_000, spec.contextWindowTokens)
        assertEquals(128_000, spec.maxOutputTokens)
        assertTrue(catalog.modelConfigurations.all { it.compaction == AiModelConfiguration.Compaction() })
        assertEquals(setOf(AiReasoningMode.DISABLED, AiReasoningMode.ADAPTIVE), spec.reasoning?.modes)
        assertEquals(
            setOf(
                AiReasoningEffort.LOW,
                AiReasoningEffort.MEDIUM,
                AiReasoningEffort.HIGH,
                AiReasoningEffort.XHIGH,
                AiReasoningEffort.MAX,
            ),
            spec.reasoning?.efforts,
        )

        val configurations = catalog.modelConfigurations.filter { it.providerModelId == "claude-opus-5" }
        assertEquals(
            setOf(AiModelConfiguration.Id("anthropic-opus-5")),
            configurations.map { it.id }.toSet(),
        )
        assertTrue(configurations.all {
            it.defaultParameters.reasoning?.mode == AiReasoningMode.ADAPTIVE &&
                it.defaultParameters.reasoning?.effort == AiReasoningEffort.HIGH &&
                it.defaultParameters.reasoning?.display == AiReasoningDisplay.SUMMARIZED
        })
    }
}
