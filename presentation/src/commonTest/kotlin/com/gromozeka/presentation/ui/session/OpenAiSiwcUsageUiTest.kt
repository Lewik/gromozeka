package com.gromozeka.presentation.ui.session

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiCatalog
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.presentation.ui.AgentMentionCandidate
import com.gromozeka.remote.protocol.OpenAiSiwcConnectionStatus
import com.gromozeka.remote.protocol.OpenAiSiwcSessionResponse
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class OpenAiSiwcUsageUiTest {
    @Test
    fun `only the SIWC usage limit code selects the managed usage message`() {
        assertTrue(message(OPENAI_SIWC_USAGE_LIMIT_ERROR_CODE).isChatGptUsageLimitError())
        assertFalse(message("rate_limit_exceeded").isChatGptUsageLimitError())
        assertFalse(message(null).isChatGptUsageLimitError())
    }

    @Test
    fun `plan indicator requires a connected session that is not paused`() {
        assertTrue(OpenAiSiwcSessionResponse(OpenAiSiwcConnectionStatus.CONNECTED).canUseChatGptPlan())
        assertFalse(
            OpenAiSiwcSessionResponse(
                status = OpenAiSiwcConnectionStatus.CONNECTED,
                usageLimitPaused = true,
            ).canUseChatGptPlan(),
        )
        assertFalse(OpenAiSiwcSessionResponse(OpenAiSiwcConnectionStatus.DISCONNECTED).canUseChatGptPlan())
        assertFalse(OpenAiSiwcSessionResponse(OpenAiSiwcConnectionStatus.REAUTH_REQUIRED).canUseChatGptPlan())
        assertFalse(null.canUseChatGptPlan())
    }

    @Test
    fun `composer plan indicator follows the agent that will receive the draft`() {
        val siwcConnection = AiConnection.OpenAiSiwc(
            id = AiConnection.Id("siwc"),
            displayName = "ChatGPT",
            enabled = true,
        )
        val otherConnection = AiConnection.OpenAiSubscription(
            id = AiConnection.Id("other"),
            displayName = "Other",
            enabled = true,
        )
        val siwcConfiguration = configuration("siwc-model", siwcConnection.id)
        val otherConfiguration = configuration("other-model", otherConnection.id)
        val siwcAgent = agent("siwc-agent", "Plan", siwcConfiguration.id)
        val otherAgent = agent("other-agent", "Other", otherConfiguration.id)
        val catalog = AiCatalog(
            connections = listOf(siwcConnection, otherConnection),
            modelSpecs = listOf(
                modelSpec(siwcConfiguration.providerModelId),
                modelSpec(otherConfiguration.providerModelId),
            ),
            modelConfigurations = listOf(siwcConfiguration, otherConfiguration),
            runtimeAssignments = AiRuntimeAssignment.Purpose.entries
                .filter { it.requiresExplicitAssignment }
                .map { AiRuntimeAssignment(it, AiRuntimeSelection(siwcConfiguration.id)) },
            defaultAgentId = siwcAgent.id,
        )
        val candidates = listOf(
            candidate(siwcAgent, autoRespond = true),
            candidate(otherAgent, autoRespond = false),
        )

        assertTrue(isChatGptPlanConfiguredForComposer("", candidates, listOf(siwcAgent, otherAgent), catalog))
        assertFalse(
            isChatGptPlanConfiguredForComposer(
                "@Other answer this",
                candidates,
                listOf(siwcAgent, otherAgent),
                catalog,
            ),
        )
        assertFalse(
            isChatGptPlanConfiguredForComposer(
                "@Plan @Other ambiguous",
                candidates,
                listOf(siwcAgent, otherAgent),
                catalog,
            ),
        )
    }

    private fun message(type: String?) = Conversation.Message(
        id = Conversation.Message.Id("message"),
        conversationId = Conversation.Id("conversation"),
        role = Conversation.Message.Role.SYSTEM,
        content = emptyList(),
        createdAt = Clock.System.now(),
        error = Conversation.Message.GenerationError("failure", type),
    )

    private fun configuration(id: String, connectionId: AiConnection.Id) = AiModelConfiguration(
        id = AiModelConfiguration.Id(id),
        connectionId = connectionId,
        providerModelId = id,
        displayName = id,
    )

    private fun modelSpec(id: String) = AiModelSpec(
        id = id,
        provider = com.gromozeka.domain.model.AiProvider.OPENAI,
        capabilities = setOf(
            AiModelCapability.TEXT_GENERATION,
            AiModelCapability.EMBEDDINGS,
            AiModelCapability.SPEECH_TO_TEXT,
            AiModelCapability.TEXT_TO_SPEECH,
        ),
        limits = AiModelSpec.Limits(
            textGeneration = AiModelSpec.Limits.TextGeneration(contextWindowTokens = 100_000),
            embeddings = AiModelSpec.Limits.Embeddings(dimensions = 16),
        ),
    )

    private fun agent(id: String, name: String, modelId: AiModelConfiguration.Id) = AgentDefinition(
        id = AgentDefinition.Id(id),
        name = name,
        prompts = emptyList(),
        runtimeSelection = AiRuntimeSelection(modelId),
        type = AgentDefinition.Type.Global,
        createdAt = Instant.fromEpochMilliseconds(0),
        updatedAt = Instant.fromEpochMilliseconds(0),
    )

    private fun candidate(agent: AgentDefinition, autoRespond: Boolean) = AgentMentionCandidate(
        agentDefinitionId = agent.id,
        name = agent.name,
        mentionText = "@${agent.name}",
        connected = true,
        autoRespond = autoRespond,
    )
}
