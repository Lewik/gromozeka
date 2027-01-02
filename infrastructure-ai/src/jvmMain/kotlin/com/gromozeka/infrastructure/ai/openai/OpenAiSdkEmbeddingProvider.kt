package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.ai.AiCallFailure
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.resolveEmbeddingDimensions
import com.gromozeka.domain.service.AiEmbeddingProvider
import com.gromozeka.domain.service.AiEmbeddingCache
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.AiEmbeddingResponse
import com.gromozeka.domain.service.AiEmbeddingVector
import com.gromozeka.domain.service.DirectAiEmbeddingProvider
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.openai.core.JsonObject
import com.openai.core.JsonString
import com.openai.errors.OpenAIServiceException
import com.openai.models.embeddings.EmbeddingCreateParams
import klog.KLoggers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Service

@Service
class OpenAiSdkEmbeddingProvider(
    private val clientFactory: OpenAiSdkClientFactory,
    private val embeddingCache: AiEmbeddingCache,
    private val admission: com.gromozeka.domain.service.AiCallAdmission,
) : DirectAiEmbeddingProvider {
    private val log = KLoggers.logger(this)

    override suspend fun embed(
        runtime: ResolvedAiRuntime,
        request: AiEmbeddingRequest,
    ): AiEmbeddingResponse {
        val modelSpec = runtime.modelSpec
        require(runtime.connection.kind == AiConnection.Kind.OPENAI_API || runtime.connection.kind == AiConnection.Kind.OPENAI_COMPATIBLE) {
            "OpenAI embedding provider supports only OpenAI-compatible connections, got ${runtime.connection.kind}"
        }
        require(AiModelCapability.EMBEDDINGS in modelSpec.capabilities) {
            "AI model ${runtime.modelConfiguration.providerModelId} does not support embeddings"
        }
        require(modelSpec.id == runtime.modelConfiguration.providerModelId) {
            "AI embedding model spec ${modelSpec.id} does not match ${runtime.modelConfiguration.providerModelId}"
        }
        val dimensions = runtime.modelConfiguration.resolveEmbeddingDimensions(modelSpec)
        val requestedDimensions = runtime.modelConfiguration.requestedEmbeddingDimensions

        val vectorsByIndex = mutableMapOf<Int, List<Float>>()
        val missingInputs = mutableListOf<String>()
        val missingIndices = mutableListOf<Int>()
        request.inputs.forEachIndexed { index, text ->
            val cached = if (request.useCache) {
                embeddingCache.find(text, runtime.modelConfiguration.providerModelId, dimensions)
                    ?.toList()
                    ?.takeIf { it.size == dimensions }
            } else null
            if (cached != null) {
                vectorsByIndex[index] = cached
            } else {
                missingInputs += text
                missingIndices += index
            }
        }

        var promptTokens = 0
        if (missingInputs.isNotEmpty()) {
            val executor = com.gromozeka.infrastructure.ai.runtime.SdkHttpCallExecutor(
                runtime.connection,
                runtime.modelConfiguration.defaultParameters.timeoutSeconds,
                admission = admission,
                modelConfiguration = runtime.modelConfiguration,
                failureMapper = { _, failure, cause, _ -> mapEmbeddingFailure(failure, cause) },
            ) { end -> clientFactory.createInferenceClient(runtime.connection, end) }
            val params = embeddingCreateParams(
                modelId = runtime.modelConfiguration.providerModelId,
                inputs = missingInputs,
                requestedDimensions = requestedDimensions,
            )
            log.info {
                "Calling OpenAI embedding runtime: connectionKind=${runtime.connection.kind} " +
                    "model=${runtime.modelConfiguration.providerModelId} inputs=${missingInputs.size} " +
                    "dimensions=$dimensions requestedDimensions=${requestedDimensions ?: "provider-default"}"
            }
            val response = executor.call(com.gromozeka.domain.model.ai.AiRuntimeOptions(usagePurpose = "EMBEDDINGS")) { client, remaining, _ ->
                client.async().embeddings().create(params, com.openai.core.RequestOptions.builder().timeout(remaining).build())
            }
            promptTokens = response.usage().promptTokens().toInt()
            response.data().forEach { embedding ->
                val missingIndex = embedding.index().toInt()
                val originalIndex = missingIndices.getOrNull(missingIndex)
                    ?: error("AI embedding response index $missingIndex is outside request batch size ${missingIndices.size}")
                val vector = embedding.embedding()
                require(vector.size == dimensions) {
                    "AI embedding model ${runtime.modelConfiguration.providerModelId} returned ${vector.size} dimensions, expected $dimensions"
                }
                vectorsByIndex[originalIndex] = vector
                if (request.useCache) {
                    embeddingCache.store(
                        text = request.inputs[originalIndex],
                        modelId = runtime.modelConfiguration.providerModelId,
                        dimensions = dimensions,
                        embedding = vector.toFloatArray(),
                    )
                }
            }
            require(vectorsByIndex.size == request.inputs.size) {
                "AI embedding response did not return vectors for all inputs: ${vectorsByIndex.size}/${request.inputs.size}"
            }
        }

        return AiEmbeddingResponse(
            modelId = runtime.modelConfiguration.providerModelId,
            dimensions = dimensions,
            vectors = request.inputs.indices.map { index ->
                AiEmbeddingVector(
                    index = index,
                    values = vectorsByIndex[index]
                        ?: error("AI embedding vector missing for input index $index"),
                )
            },
            promptTokens = promptTokens,
        )
    }
}

// OpenAI can report an embedding context limit in a documented error message with a null error code.
private val embeddingContextLimitMessage =
    Regex("""^This model's maximum context length is \d+ tokens, however you requested \d+ tokens\b""")

private fun mapEmbeddingFailure(failure: AiCallFailure, cause: Throwable): AiCallFailure {
    if (failure.outcome != AiCallFailure.Outcome.REJECTED || failure.httpStatus !in setOf(400, 422)) return failure
    val error = generateSequence(cause) { it.cause }.take(16).filterIsInstance<OpenAIServiceException>().firstOrNull()
        ?: return failure
    val payload = (error.body() as? JsonObject)?.values ?: return failure
    val code = (payload["code"] as? JsonString)?.value
    val type = (payload["type"] as? JsonString)?.value
    val message = (payload["message"] as? JsonString)?.value
    return if (code == "context_length_exceeded" ||
        (code == null && type == "invalid_request_error" && message != null && embeddingContextLimitMessage.containsMatchIn(message))
    ) failure.copy(kind = AiCallFailure.Kind.INPUT_TOKEN_LIMIT) else failure
}

internal fun embeddingCreateParams(
    modelId: String,
    inputs: List<String>,
    requestedDimensions: Int?,
): EmbeddingCreateParams =
    EmbeddingCreateParams.builder()
        .model(modelId)
        .inputOfArrayOfStrings(inputs)
        .apply {
            requestedDimensions?.let { dimensions(it.toLong()) }
        }
        .encodingFormat(EmbeddingCreateParams.EncodingFormat.FLOAT)
        .build()
