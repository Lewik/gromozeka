package com.gromozeka.domain.model

import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiCatalog
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiReasoningConfig
import com.gromozeka.domain.model.ai.AiReasoningDisplay
import com.gromozeka.domain.model.ai.AiReasoningEffort
import com.gromozeka.domain.model.ai.AiReasoningMode
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection

object RuntimeCatalogTemplateDefaults {
    val defaultAgentId = AgentDefinition.Id("global:default-gromozeka")
    val operatorAgentId = AgentDefinition.Id("global:operator")
    val operatorRolePromptId = Prompt.Id("global:operator.role.md")
    val liveVoiceRolePromptId = Prompt.Id("global:live-voice.role.md")

    fun catalog(modelSpecs: List<AiModelSpec>): AiCatalog = AiCatalog(
        connections = connections(),
        modelSpecs = modelSpecs,
        modelConfigurations = modelConfigurations(),
        runtimeAssignments = runtimeAssignments(),
        defaultAgentId = defaultAgentId,
    )

    fun runtimeAssignments(): List<AiRuntimeAssignment> = listOf(
        assignment(AiRuntimeAssignment.Purpose.DEFAULT_CHAT, "openai-subscription-gpt-5.6-luna"),
        assignment(AiRuntimeAssignment.Purpose.QUICK_TEXT_ACTION, "openai-subscription-gpt-5.5"),
        assignment(AiRuntimeAssignment.Purpose.SUGGESTED_REPLIES, "openai-subscription-gpt-5.5"),
        assignment(AiRuntimeAssignment.Purpose.MEMORY_READ, "openai-subscription-gpt-5.5"),
        assignment(AiRuntimeAssignment.Purpose.MEMORY_WRITE, "openai-subscription-gpt-5.5"),
        assignment(AiRuntimeAssignment.Purpose.MEMORY_MAINTENANCE, "openai-subscription-gpt-5.5"),
        assignment(AiRuntimeAssignment.Purpose.MEMORY_EMBEDDINGS, "openai-api-text-embedding-3-large"),
        assignment(AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION, "openai-api-gpt-transcribe"),
        assignment(AiRuntimeAssignment.Purpose.TEXT_TRANSLATION, "openai-api-gpt-5.4-mini"),
        assignment(AiRuntimeAssignment.Purpose.SPEECH_TO_TEXT, "openai-api-gpt-transcribe"),
        assignment(AiRuntimeAssignment.Purpose.TEXT_TO_SPEECH, "openai-api-gpt-4o-mini-tts"),
    )

    fun connections(): List<AiConnection> = listOf(
        AiConnection.OpenAiSubscription(
            id = AiConnection.Id("openai-subscription"),
            displayName = "OpenAI Subscription",
            enabled = false,
        ),
        AiConnection.OpenAiSiwc(
            id = AiConnection.Id("openai-siwc"),
            displayName = "ChatGPT plan (SIWC)",
            enabled = false,
        ),
        AiConnection.GitHubCopilot(
            id = AiConnection.Id("github-copilot"),
            displayName = "GitHub Copilot",
            enabled = false,
        ),
        AiConnection.AnthropicApi(
            id = AiConnection.Id("anthropic-direct"),
            displayName = "Anthropic",
            baseUrl = "https://api.anthropic.com",
            apiKey = SecretRef.EnvironmentVariable("ANTHROPIC_API_KEY"),
        ),
        AiConnection.AnthropicBedrock(
            id = AiConnection.Id("anthropic-bedrock"),
            displayName = "Anthropic via Bedrock",
        ),
        AiConnection.OpenAiApi(
            id = AiConnection.Id("openai-api"),
            displayName = "OpenAI API",
            enabled = false,
            apiKey = SecretRef.EnvironmentVariable("OPENAI_API_KEY"),
        ),
        AiConnection.ZaiApi(
            id = AiConnection.Id("zai-api"),
            displayName = "Z.AI API",
            enabled = false,
            apiKey = SecretRef.EnvironmentVariable("ZAI_API_KEY"),
        ),
        AiConnection.SonioxApi(
            id = AiConnection.Id("soniox-api"),
            displayName = "Soniox API",
            enabled = false,
            apiKey = SecretRef.EnvironmentVariable("SONIOX_API_KEY"),
        ),
    )

    fun modelConfigurations(): List<AiModelConfiguration> = listOf(
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-subscription-gpt-5.5"),
            connectionId = AiConnection.Id("openai-subscription"),
            providerModelId = "gpt-5.5",
            displayName = "GPT-5.5 subscription",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-subscription-gpt-5.6-sol"),
            connectionId = AiConnection.Id("openai-subscription"),
            providerModelId = "gpt-5.6-sol",
            displayName = "GPT-5.6 Sol subscription",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-subscription-gpt-5.6-terra"),
            connectionId = AiConnection.Id("openai-subscription"),
            providerModelId = "gpt-5.6-terra",
            displayName = "GPT-5.6 Terra subscription",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-subscription-gpt-5.6-luna"),
            connectionId = AiConnection.Id("openai-subscription"),
            providerModelId = "gpt-5.6-luna",
            displayName = "GPT-5.6 Luna subscription",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("github-copilot-gpt-5.6-sol"),
            connectionId = AiConnection.Id("github-copilot"),
            providerModelId = "gpt-5.6-sol",
            displayName = "GPT-5.6 Sol via GitHub Copilot",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("github-copilot-gpt-5.6-terra"),
            connectionId = AiConnection.Id("github-copilot"),
            providerModelId = "gpt-5.6-terra",
            displayName = "GPT-5.6 Terra via GitHub Copilot",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("github-copilot-gpt-5.6-luna"),
            connectionId = AiConnection.Id("github-copilot"),
            providerModelId = "gpt-5.6-luna",
            displayName = "GPT-5.6 Luna via GitHub Copilot",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("anthropic-opus-5-5"),
            connectionId = AiConnection.Id("anthropic-direct"),
            providerModelId = "claude-opus-5-5",
            displayName = "Claude Opus 5.5",
            defaultParameters = opusDefaultParameters(AiReasoningEffort.MEDIUM),
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("anthropic-opus-5"),
            connectionId = AiConnection.Id("anthropic-direct"),
            providerModelId = "claude-opus-5",
            displayName = "Claude Opus 5",
            defaultParameters = opusDefaultParameters(AiReasoningEffort.HIGH),
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("anthropic-sonnet-4.7"),
            connectionId = AiConnection.Id("anthropic-direct"),
            providerModelId = "claude-sonnet-4-7",
            displayName = "Claude Sonnet 4.7",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("bedrock-sonnet-4"),
            connectionId = AiConnection.Id("anthropic-bedrock"),
            providerModelId = "anthropic.claude-sonnet-4-20250514-v1:0",
            displayName = "Claude Sonnet 4 via Bedrock",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.XML_INLINE,
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-api-gpt-5.4-mini"),
            connectionId = AiConnection.Id("openai-api"),
            providerModelId = "gpt-5.4-mini",
            displayName = "GPT-5.4 mini API",
            defaultParameters = AiModelConfiguration.DefaultParameters(
                reasoning = AiReasoningConfig(mode = AiReasoningMode.ADAPTIVE, effort = AiReasoningEffort.LOW),
            ),
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-api-gpt-4o-mini"),
            connectionId = AiConnection.Id("openai-api"),
            providerModelId = "gpt-4o-mini",
            displayName = "GPT-4o mini API",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("zai-api-glm-5.4"),
            connectionId = AiConnection.Id("zai-api"),
            providerModelId = "glm-5.4",
            displayName = "GLM-5.4 API",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.XML_INLINE,
            defaultParameters = AiModelConfiguration.DefaultParameters(
                reasoning = AiReasoningConfig(mode = AiReasoningMode.ADAPTIVE, effort = AiReasoningEffort.MAX),
            ),
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-api-text-embedding-3-large"),
            connectionId = AiConnection.Id("openai-api"),
            providerModelId = "text-embedding-3-large",
            displayName = "OpenAI text-embedding-3-large",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-api-text-embedding-3-small"),
            connectionId = AiConnection.Id("openai-api"),
            providerModelId = "text-embedding-3-small",
            displayName = "OpenAI text-embedding-3-small",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("soniox-api-stt-rt-v6"),
            connectionId = AiConnection.Id("soniox-api"),
            providerModelId = "stt-rt-v6",
            displayName = "Soniox Live 2 (STT v6)",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("soniox-api-stt-async-v6"),
            connectionId = AiConnection.Id("soniox-api"),
            providerModelId = "stt-async-v6",
            displayName = "Soniox STT v6 Async",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-api-whisper-1"),
            connectionId = AiConnection.Id("openai-api"),
            providerModelId = "whisper-1",
            displayName = "OpenAI Whisper",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-api-gpt-live-1.2"),
            connectionId = AiConnection.Id("openai-api"),
            providerModelId = "gpt-live-1.2",
            displayName = "GPT-Live-1.2 API",
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-api-gpt-live-transcribe"),
            connectionId = AiConnection.Id("openai-api"),
            providerModelId = "gpt-live-transcribe",
            displayName = "OpenAI GPT Live Transcribe",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-api-gpt-transcribe"),
            connectionId = AiConnection.Id("openai-api"),
            providerModelId = "gpt-transcribe",
            displayName = "OpenAI GPT Transcribe",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
        ),
        AiModelConfiguration(
            id = AiModelConfiguration.Id("openai-api-gpt-4o-mini-tts"),
            connectionId = AiConnection.Id("openai-api"),
            providerModelId = "gpt-4o-mini-tts",
            displayName = "OpenAI GPT-4o mini TTS",
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
        ),
    )

    private fun assignment(
        purpose: AiRuntimeAssignment.Purpose,
        modelConfigurationId: String,
    ): AiRuntimeAssignment =
        AiRuntimeAssignment(
            purpose = purpose,
            selection = AiRuntimeSelection(AiModelConfiguration.Id(modelConfigurationId)),
        )

    private fun opusDefaultParameters(effort: AiReasoningEffort): AiModelConfiguration.DefaultParameters =
        AiModelConfiguration.DefaultParameters(
            reasoning = AiReasoningConfig(
                mode = AiReasoningMode.ADAPTIVE,
                effort = effort,
                display = AiReasoningDisplay.SUMMARIZED,
            )
        )

}
