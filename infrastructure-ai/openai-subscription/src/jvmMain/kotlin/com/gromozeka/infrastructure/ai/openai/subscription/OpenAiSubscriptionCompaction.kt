package com.gromozeka.infrastructure.ai.openai.subscription

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Conversation.Message.ContentItem.ContextCompactionResult
import com.gromozeka.domain.model.isFullContextCompaction
import com.gromozeka.domain.model.ai.AiContextInspection
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiRequestTokenEstimate
import com.gromozeka.domain.model.ai.AiRequestTokenEstimator
import com.gromozeka.domain.model.ai.AiRequestTokenEstimationUnavailableException
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.infrastructure.ai.openai.OpenAiProviderStateTokenEstimate
import klog.KLoggers
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.springframework.stereotype.Component

@Component
class OpenAiSubscriptionCompaction(
    private val client: OpenAiSubscriptionResponsesClient,
    private val requestMapper: OpenAiSubscriptionRequestMapper,
    private val responseMapper: OpenAiSubscriptionResponseMapper,
) {
    private val log = KLoggers.logger(this)

    suspend fun execute(
        request: AiRuntimeRequest,
        requestBody: OpenAiSubscriptionResponsesRequest,
        modelProfile: OpenAiSubscriptionModelProfile,
        session: OpenAiSubscriptionSession,
        conversationKey: String,
        connectionId: String,
        configuration: AiModelConfiguration,
        tokenEstimator: AiRequestTokenEstimator,
    ): AiRuntimeResponse {
        require(modelProfile.useResponsesLite && requestBody.input.isNotEmpty()) {
            "Explicit native compaction requires Responses Lite and nonempty input"
        }
        log.info("OpenAI subscription compaction started: conversationKey=$conversationKey, model=${modelProfile.slug}")
        val parsed = client.create(
            configuration = configuration,
            session = session,
            conversationKey = conversationKey,
            requestBody = requestBody.copy(
                input = requestBody.input + buildJsonObject { put("type", "compaction_trigger") },
                text = null,
            ),
            modelProfile = modelProfile,
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
        )
        check(parsed.completed?.status == "completed") { "OpenAI subscription compaction did not complete" }
        val compacted = parsed.outputItems.singleOrNull { it["type"] == JsonPrimitive("compaction") }
        check(compacted != null && !compacted["encrypted_content"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) {
            "OpenAI subscription compaction returned no unique replayable checkpoint"
        }
        check(parsed.outputItems.none { it["type"] == JsonPrimitive("function_call") }) {
            "OpenAI subscription compaction unexpectedly returned tool calls"
        }
        val retainedInput = retainUserInput(requestBody.input, 16_000L)
        val response = responseMapper.toRuntimeResponse(
            outputItems = listOf(compacted), completed = parsed.completed,
            conversationKey = conversationKey, connectionId = connectionId,
            modelConfigurationId = configuration.id.value, modelName = modelProfile.slug,
            assistantResponseFormat = AiModelConfiguration.AssistantResponseFormat.TEXT,
            measureCompactionOutput = false,
        )
        val message = response.messages.single()
        val checkpoint = message.content.single() as ContextCompactionResult
        val payload = checkpoint.payload as ContextCompactionResult.Payload.OpaqueProviderState
        var state = JsonObject(payload.state + ("retained_input" to JsonArray(retainedInput)))
        parsed.completed.usage?.let { usage ->
            val retainedTokens = retainedInput.sumOf { item ->
                OpenAiProviderStateTokenEstimate.itemTokens(
                    item,
                    opaqueCiphertextPolicy = OpenAiProviderStateTokenEstimate.OpaqueCiphertextPolicy.EXCLUDE,
                ).toLong()
            }
            state = OpenAiProviderStateTokenEstimate.attachInputTokenMeasurement(
                state,
                Math.toIntExact(Math.addExact(retainedTokens, usage.outputTokens)),
                OpenAiProviderStateTokenEstimate.MeasurementPrecision.USAGE_UPPER_BOUND,
            )
        }
        val nextTokens = OpenAiProviderStateTokenEstimate.state(state, tokenEstimator::imageTokens)
        log.info("OpenAI subscription compaction completed: conversationKey=$conversationKey, " +
            "retainedUserItems=${retainedInput.size}, estimatedTokens=$nextTokens")
        return response.copy(
            messages = listOf(message.copy(content = listOf(checkpoint.copy(
                payload = payload.copy(state = state),
                sourceMessageIds = emptyList(),
                sourceBoundaryMessageId = request.messages.last().id,
                origin = ContextCompactionResult.Origin.GROMOZEKA_POLICY,
            )))),
            contextUsage = null,
            outcome = AiStepOutcome.CONTINUE,
            finishReason = "compaction",
        )
    }

    fun recordContextUsage(
        request: AiRuntimeRequest,
        requestBody: OpenAiSubscriptionResponsesRequest,
        parsed: OpenAiSubscriptionParsedResponse,
        response: AiRuntimeResponse,
        assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat,
        modelProfile: OpenAiSubscriptionModelProfile,
        tokenEstimator: AiRequestTokenEstimator,
    ): AiRuntimeResponse {
        if (response.outcome == AiStepOutcome.SILENT) return response
        val usage = response.usage ?: return response
        if (parsed.outputItems.any { it["type"] in listOf(JsonPrimitive("compaction"), JsonPrimitive("compaction_summary")) }) {
            return response
        }
        val output = requestMapper.toReplayItems(parsed.outputItems, assistantResponseFormat, modelProfile)
        val estimate = try {
            estimateRequestTokens(
                requestBody.copy(input = requestBody.input + output),
                request,
                tokenEstimator::imageTokens,
                OpenAiProviderStateTokenEstimate.OpaqueCiphertextPolicy.EXCLUDE,
            )
        } catch (error: AiRequestTokenEstimationUnavailableException) {
            log.debug { "Skipping OpenAI Subscription context calibration: ${error.message}" }
            return response
        }
        return response.copy(providerMetadata = response.providerMetadata + mapOf(
            CONTEXT_TOKENS_KEY to usage.totalTokens.toLong(),
            CONTEXT_ESTIMATE_KEY to estimate,
            CONTEXT_ESTIMATOR_KEY to contextEstimatorId(tokenEstimator),
        ))
    }

    internal fun inspectContext(
        messages: List<Conversation.Message>,
        request: AiRuntimeRequest,
        requestBody: OpenAiSubscriptionResponsesRequest,
        connectionId: String,
        modelConfigurationId: String,
        threadId: String?,
        tokenEstimator: AiRequestTokenEstimator,
    ): AiContextInspection {
        val measured = messages.lastOrNull { message ->
            val metadata = message.providerMetadata
            metadata["provider"] == JsonPrimitive(AiConnection.Kind.OPENAI_SUBSCRIPTION.name) &&
                metadata["connectionId"] == JsonPrimitive(connectionId) &&
                metadata["modelConfigurationId"] == JsonPrimitive(modelConfigurationId) &&
                metadata["model"] == JsonPrimitive(requestBody.model) &&
                threadId != null && metadata[com.gromozeka.domain.model.ai.AI_REPLAY_THREAD_METADATA_KEY] == JsonPrimitive(threadId) &&
                metadata[CONTEXT_ESTIMATOR_KEY] == JsonPrimitive(contextEstimatorId(tokenEstimator)) &&
                metadata[CONTEXT_TOKENS_KEY]?.jsonPrimitive?.longOrNull != null &&
                metadata[CONTEXT_ESTIMATE_KEY]?.jsonPrimitive?.longOrNull != null
        }?.providerMetadata
        val estimate = estimateRequestTokens(
            requestBody,
            request,
            tokenEstimator::imageTokens,
            if (measured == null) OpenAiProviderStateTokenEstimate.OpaqueCiphertextPolicy.LEGACY_HEURISTIC
            else OpenAiProviderStateTokenEstimate.OpaqueCiphertextPolicy.EXCLUDE,
        )
        if (measured == null) return AiContextInspection(Math.toIntExact(estimate), AiContextInspection.Precision.ESTIMATE)
        val measuredTokens = requireNotNull(measured.getValue(CONTEXT_TOKENS_KEY).jsonPrimitive.longOrNull)
        val measuredEstimate = requireNotNull(measured.getValue(CONTEXT_ESTIMATE_KEY).jsonPrimitive.longOrNull)
        require(measuredTokens >= 0 && measuredEstimate >= 0) { "Invalid stored subscription context measurement" }
        val tokens = measuredTokens + estimate - measuredEstimate
        if (tokens < 0) return AiContextInspection(Math.toIntExact(estimate), AiContextInspection.Precision.ESTIMATE)
        return AiContextInspection(Math.toIntExact(tokens), AiContextInspection.Precision.USAGE_CALIBRATED_ESTIMATE)
    }

    internal fun retainUserInput(input: List<JsonObject>, tokenBudget: Long): List<JsonObject> {
        var remaining = tokenBudget
        return input.asReversed().asSequence()
            .filter { it["type"] == JsonPrimitive("message") && it["role"] == JsonPrimitive("user") }
            .mapNotNull { item ->
                when (val content = item["content"]) {
                    is JsonPrimitive -> item
                    is JsonArray -> content.filter { (it as? JsonObject)?.get("type") == JsonPrimitive("input_text") }
                        .takeIf { it.isNotEmpty() }?.let { JsonObject(item + ("content" to JsonArray(it))) }
                    else -> null
                }
            }
            .takeWhile { item ->
                remaining -= estimateItemTokens(item)
                remaining >= 0
            }.toList().asReversed()
    }

    internal fun estimateRequestTokens(
        requestBody: OpenAiSubscriptionResponsesRequest,
        request: AiRuntimeRequest? = null,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int = AiRequestTokenEstimate::imageTokens,
        opaqueCiphertextPolicy: OpenAiProviderStateTokenEstimate.OpaqueCiphertextPolicy =
            OpenAiProviderStateTokenEstimate.OpaqueCiphertextPolicy.LEGACY_HEURISTIC,
    ): Long {
        val dimensionsBySource = request?.let(OpenAiProviderStateTokenEstimate::requestImageDimensions).orEmpty()
        return requestBody.input.sumOf { item ->
            OpenAiProviderStateTokenEstimate.itemTokens(
                item,
                imageTokens,
                dimensionsBySource,
                opaqueCiphertextPolicy,
            ).toLong()
        } + textTokens(requestBody.instructions.orEmpty()) +
            textTokens(requestBody.tools.orEmpty().joinToString("\n")) +
            textTokens(requestBody.text?.toString().orEmpty())
    }

    private fun estimateItemTokens(item: JsonObject): Long =
        OpenAiProviderStateTokenEstimate.itemTokens(item).toLong()

    private fun textTokens(text: String): Long = (text.toByteArray(Charsets.UTF_8).size.toLong() + 3) / 4

    companion object {
        internal const val CONTEXT_TOKENS_KEY = "openaiSubscriptionContextTokens"
        internal const val CONTEXT_ESTIMATE_KEY = "openaiSubscriptionContextEstimate"
        internal const val CONTEXT_ESTIMATOR_KEY = "openaiSubscriptionContextEstimator"
        internal fun contextEstimatorId(tokenEstimator: AiRequestTokenEstimator): String =
            "openai-subscription-context-v4+${tokenEstimator.id}"
    }
}
