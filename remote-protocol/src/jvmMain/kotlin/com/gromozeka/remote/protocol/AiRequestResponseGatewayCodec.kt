package com.gromozeka.remote.protocol

import com.gromozeka.domain.model.ai.AiContextInspection
import com.gromozeka.domain.model.ai.AiConnectionModels
import com.gromozeka.domain.model.ai.requireGatewayModelListing
import com.gromozeka.domain.model.ai.AiCallException
import com.gromozeka.domain.model.ai.AiCallFailure
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.AI_ISOLATED_CALL_PURPOSE
import com.gromozeka.domain.model.ai.AI_CONTEXT_QUERY_PURPOSE

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiAssistantMessage
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiReasoningConfig
import com.gromozeka.domain.model.ai.AiResponseFormat
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaRequest
import com.gromozeka.domain.model.ai.AiSubscriptionQuotaSnapshot
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.model.ai.AiUsage
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.AiAdmissionOrigin
import com.gromozeka.domain.service.AI_ADMISSION_CONVERSATION_CONTEXT_KEY
import com.gromozeka.domain.service.AI_ADMISSION_TASK_CONTEXT_KEY
import com.gromozeka.domain.service.AiEmbeddingResponse
import com.gromozeka.domain.service.AiEmbeddingVector
import com.gromozeka.domain.service.AiRequestResponseExecutionHandler
import com.gromozeka.domain.service.AiSpeechSynthesisRequest
import com.gromozeka.domain.service.AiSpeechSynthesisResponse
import com.gromozeka.domain.service.AiSpeechTranscriptionRequest
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SpeechTranscriptionTarget
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.domain.tool.AiToolDefinition
import com.gromozeka.domain.tool.AiToolDescriptor
import com.gromozeka.domain.tool.AiToolMetadata
import com.gromozeka.domain.tool.ToolExecutionContext
import java.util.Base64
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

object AiRequestResponseGatewayCodec {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    /** Read only the original Server-owned request, never an origin claimed by an admission callback. */
    fun admissionOrigin(payload: ByteArray): AiAdmissionOrigin? {
        val context = when (val operation = decodeOperation(payload)) {
            is AiRequestResponseOperation.Call -> operation.request.options.toolContext
            is AiRequestResponseOperation.ContextQuery -> operation.request.options.toolContext
            is AiRequestResponseOperation.Compact -> operation.request.options.toolContext
            is AiRequestResponseOperation.InspectContext -> operation.request.options.toolContext
            else -> return null
        }
        val originFields = context.filterKeys {
            it == AI_ADMISSION_CONVERSATION_CONTEXT_KEY || it == AI_ADMISSION_TASK_CONTEXT_KEY
        }.mapValues { (_, value) ->
            require(value is JsonPrimitive && value.isString) { "AI admission origin must contain string identifiers" }
            value.content
        }
        return AiAdmissionOrigin.fromContext(originFields)
    }

    fun encodeModelsRequest(connection: AiConnection, deadline: kotlin.time.Instant): ByteArray {
        connection.requireGatewayModelListing()
        require(connection.executionTarget is com.gromozeka.domain.model.ai.AiExecutionTarget.Worker) { "Model-list RPC requires a Worker-targeted connection" }
        return encodeOperation(AiRequestResponseOperation.Models(connection, deadline))
    }

    fun decodeModelsResponse(payload: ByteArray): AiConnectionModels =
        when (val decoded = json.decodeFromString(AiRequestResponsePayload.serializer(), payload.decodeToString())) {
            is AiRequestResponsePayload.Models -> decoded.result
            is AiRequestResponsePayload.CallFailure -> throw AiCallException(decoded.failure)
            else -> error("Worker Gateway AI response payload type mismatch: expected model list")
        }

    fun encodeContextInspectionRequest(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest, allowProviderCount: Boolean = true): ByteArray =
        encodeOperation(AiRequestResponseOperation.InspectContext(runtime, workspaceRootPath, request.toWire(), allowProviderCount))

    fun encodeCompactionRequest(runtime: ResolvedAiRuntime, workspaceRootPath: String?, request: AiRuntimeRequest): ByteArray =
        encodeOperation(AiRequestResponseOperation.Compact(runtime, workspaceRootPath, request.toWire()))

    fun decodeContextInspectionResponse(payload: ByteArray): AiContextInspection =
        when (val decoded = json.decodeFromString(AiRequestResponsePayload.serializer(), payload.decodeToString())) {
            is AiRequestResponsePayload.ContextInspection -> decoded.inspection
            is AiRequestResponsePayload.CallFailure -> throw AiCallException(decoded.failure)
            else -> error("Worker Gateway AI response payload type mismatch: expected context inspection")
        }

    fun encodeCallRequest(
        runtime: ResolvedAiRuntime,
        workspaceRootPath: String?,
        request: AiRuntimeRequest,
    ): ByteArray {
        if (request.options.usagePurpose == AI_ISOLATED_CALL_PURPOSE) {
            requireIsolatedCallContract(workspaceRootPath, request)
            return encodeOperation(AiRequestResponseOperation.IsolatedCall(runtime, workspaceRootPath, request.toWire()))
        }
        if (request.options.usagePurpose == AI_CONTEXT_QUERY_PURPOSE) {
            requireContextQueryContract(workspaceRootPath, request)
            // A Worker can reconnect after capability resolution. An old decoder must reject
            // this discriminator even if it would silently accept an unfamiliar usagePurpose.
            return encodeOperation(AiRequestResponseOperation.ContextQuery(runtime, workspaceRootPath, request.toWire()))
        }
        return encodeOperation(AiRequestResponseOperation.Call(runtime, workspaceRootPath, request.toWire()))
    }

    fun decodeCallResponse(payload: ByteArray): AiRuntimeResponse =
        when (val decoded = json.decodeFromString(AiRequestResponsePayload.serializer(), payload.decodeToString())) {
            is AiRequestResponsePayload.Call -> decoded.response.toRuntime()
            is AiRequestResponsePayload.CallFailure -> throw AiCallException(decoded.failure)
            else -> error("Worker Gateway AI response payload type mismatch: expected call result")
        }

    fun encodeEmbeddingRequest(
        runtime: ResolvedAiRuntime,
        request: AiEmbeddingRequest,
    ): ByteArray =
        encodeOperation(
            AiRequestResponseOperation.Embed(
                runtime = runtime,
                request = request.toWire(),
            )
        )

    fun decodeEmbeddingResponse(payload: ByteArray): AiEmbeddingResponse =
        when (val decoded = json.decodeFromString(AiRequestResponsePayload.serializer(), payload.decodeToString())) {
            is AiRequestResponsePayload.Embed -> decoded.response.toRuntime()
            is AiRequestResponsePayload.CallFailure -> throw AiCallException(decoded.failure)
            else -> error("Worker Gateway AI response payload type mismatch: expected embedding result")
        }

    fun encodeTranscriptionRequest(
        target: SpeechTranscriptionTarget,
        request: AiSpeechTranscriptionRequest,
    ): ByteArray =
        encodeOperation(
            AiRequestResponseOperation.Transcribe(
                target = target.toWire(),
                request = request.toWire(),
            )
        )

    fun decodeTranscriptionResponse(payload: ByteArray): String =
        decodePayload<AiRequestResponsePayload.Transcribe>(payload).text

    fun encodeSynthesisRequest(
        runtime: ResolvedAiRuntime,
        request: AiSpeechSynthesisRequest,
    ): ByteArray =
        encodeOperation(
            AiRequestResponseOperation.Synthesize(
                runtime = runtime,
                request = request.toWire(),
            )
        )

    fun decodeSynthesisResponse(payload: ByteArray): AiSpeechSynthesisResponse =
        decodePayload<AiRequestResponsePayload.Synthesize>(payload).response.toRuntime()

    fun encodeSubscriptionQuotaRequest(request: AiSubscriptionQuotaRequest): ByteArray =
        encodeOperation(AiRequestResponseOperation.SubscriptionQuota(request))

    fun decodeSubscriptionQuotaResponse(payload: ByteArray): AiSubscriptionQuotaSnapshot =
        decodePayload<AiRequestResponsePayload.SubscriptionQuota>(payload).snapshot

    suspend fun execute(
        payload: ByteArray,
        handler: AiRequestResponseExecutionHandler,
        executingWorkerId: com.gromozeka.domain.service.ConversationRuntimeWorkerId? = null,
    ): ByteArray {
        val result = when (val operation = decodeOperation(payload)) {
            is AiRequestResponseOperation.Models -> {
                val target = operation.connection.executionTarget as? com.gromozeka.domain.model.ai.AiExecutionTarget.Worker
                require(executingWorkerId != null && target?.workerId == executingWorkerId.value) {
                    "Model-list request targets another executor"
                }
                operation.connection.requireGatewayModelListing()
                try { AiRequestResponsePayload.Models(handler.listModels(operation.connection, operation.deadline)) }
                catch (error: AiCallException) { AiRequestResponsePayload.CallFailure(error.failure) }
            }
            is AiRequestResponseOperation.InspectContext -> {
                try { AiRequestResponsePayload.ContextInspection(handler.inspectContext(
                    operation.runtime, operation.workspaceRootPath, operation.request.toRuntime(), operation.allowProviderCount)) }
                catch (error: AiCallException) { AiRequestResponsePayload.CallFailure(error.failure) }
            }
            is AiRequestResponseOperation.Compact -> {
                try { AiRequestResponsePayload.Call(handler.compact(
                    operation.runtime, operation.workspaceRootPath, operation.request.toRuntime()).toWire()) }
                catch (error: AiCallException) { AiRequestResponsePayload.CallFailure(error.failure) }
            }
            is AiRequestResponseOperation.Call -> {
                require(operation.request.options.usagePurpose !in setOf(AI_CONTEXT_QUERY_PURPOSE, AI_ISOLATED_CALL_PURPOSE)) {
                    "Isolated context query requires its versioned wire operation"
                }
                executeCall(handler, operation.runtime, operation.workspaceRootPath, operation.request.toRuntime())
            }
            is AiRequestResponseOperation.IsolatedCall -> {
                val request = operation.request.toRuntime()
                requireIsolatedCallContract(operation.workspaceRootPath, request)
                executeCall(handler, operation.runtime, operation.workspaceRootPath, request)
            }
            is AiRequestResponseOperation.ContextQuery -> {
                val request = operation.request.toRuntime()
                requireContextQueryContract(operation.workspaceRootPath, request)
                executeCall(handler, operation.runtime, operation.workspaceRootPath, request)
            }

            is AiRequestResponseOperation.Embed -> {
                try { AiRequestResponsePayload.Embed(handler.embed(operation.runtime, operation.request.toRuntime()).toWire()) }
                catch (error: AiCallException) { AiRequestResponsePayload.CallFailure(error.failure) }
            }

            is AiRequestResponseOperation.Transcribe -> AiRequestResponsePayload.Transcribe(
                handler.transcribe(
                    target = operation.target.toRuntime(),
                    request = operation.request.toRuntime(),
                )
            )

            is AiRequestResponseOperation.Synthesize -> AiRequestResponsePayload.Synthesize(
                handler.synthesize(
                    runtime = operation.runtime,
                    request = operation.request.toRuntime(),
                ).toWire()
            )

            is AiRequestResponseOperation.SubscriptionQuota -> AiRequestResponsePayload.SubscriptionQuota(
                handler.readSubscriptionQuota(operation.request)
            )
        }
        return json.encodeToString(AiRequestResponsePayload.serializer(), result).encodeToByteArray()
    }

    private suspend fun executeCall(handler: AiRequestResponseExecutionHandler, runtime: ResolvedAiRuntime,
        workspaceRootPath: String?, request: AiRuntimeRequest): AiRequestResponsePayload =
        try { AiRequestResponsePayload.Call(handler.call(runtime, workspaceRootPath, request).toWire()) }
        catch (error: AiCallException) { AiRequestResponsePayload.CallFailure(error.failure) }

    private fun requireIsolatedCallContract(workspaceRootPath: String?, request: AiRuntimeRequest) {
        require(workspaceRootPath == null && request.options.usagePurpose == AI_ISOLATED_CALL_PURPOSE &&
            request.tools.isEmpty() && request.options.toolChoice == AiToolChoice.None &&
            request.options.toolAccess == com.gromozeka.domain.tool.ToolAccessPolicy.AllowOnly() &&
            "threadId" !in request.options.toolContext) { "Unsupported isolated AI call transport contract" }
    }

    private fun requireContextQueryContract(workspaceRootPath: String?, request: AiRuntimeRequest) {
        require(workspaceRootPath == null && request.options.usagePurpose == AI_CONTEXT_QUERY_PURPOSE &&
            request.tools.isEmpty() && request.options.toolChoice == AiToolChoice.None &&
            request.options.toolAccess == com.gromozeka.domain.tool.ToolAccessPolicy.AllowOnly()) {
            "Unsupported isolated context query transport contract"
        }
    }

    private fun encodeOperation(operation: AiRequestResponseOperation): ByteArray =
        json.encodeToString(AiRequestResponseOperation.serializer(), operation).encodeToByteArray()

    private fun decodeOperation(payload: ByteArray): AiRequestResponseOperation =
        json.decodeFromString(AiRequestResponseOperation.serializer(), payload.decodeToString())

    private inline fun <reified T : AiRequestResponsePayload> decodePayload(payload: ByteArray): T =
        json.decodeFromString(AiRequestResponsePayload.serializer(), payload.decodeToString()) as? T
            ?: error("Worker Gateway AI response payload type mismatch: expected ${T::class.simpleName}")
}

@Serializable
@JsonClassDiscriminator("operationKind")
private sealed interface AiRequestResponseOperation {
    @Serializable
    @SerialName("connection_models")
    data class Models(val connection: AiConnection, val deadline: kotlin.time.Instant) : AiRequestResponseOperation

    @Serializable
    @SerialName("inspect_context_v2")
    data class InspectContext(val runtime: ResolvedAiRuntime, val workspaceRootPath: String?, val request: AiRuntimeRequestWire, val allowProviderCount: Boolean) : AiRequestResponseOperation

    @Serializable
    @SerialName("compact_v1")
    data class Compact(val runtime: ResolvedAiRuntime, val workspaceRootPath: String?, val request: AiRuntimeRequestWire) : AiRequestResponseOperation

    @Serializable
    @SerialName("call")
    data class Call(
        val runtime: ResolvedAiRuntime,
        val workspaceRootPath: String?,
        val request: AiRuntimeRequestWire,
    ) : AiRequestResponseOperation

    @Serializable
    @SerialName("isolated_ai_call_v1")
    data class IsolatedCall(val runtime: ResolvedAiRuntime, val workspaceRootPath: String?,
        val request: AiRuntimeRequestWire) : AiRequestResponseOperation

    @Serializable
    @SerialName("isolated_context_query_v1")
    data class ContextQuery(
        val runtime: ResolvedAiRuntime,
        val workspaceRootPath: String?,
        val request: AiRuntimeRequestWire,
    ) : AiRequestResponseOperation

    @Serializable
    @SerialName("embed")
    data class Embed(
        val runtime: ResolvedAiRuntime,
        val request: AiEmbeddingRequestWire,
    ) : AiRequestResponseOperation

    @Serializable
    @SerialName("transcribe_v2")
    data class Transcribe(
        val target: SpeechTranscriptionTargetWire,
        val request: AiSpeechTranscriptionRequestWire,
    ) : AiRequestResponseOperation

    @Serializable
    @SerialName("synthesize")
    data class Synthesize(
        val runtime: ResolvedAiRuntime,
        val request: AiSpeechSynthesisRequestWire,
    ) : AiRequestResponseOperation

    @Serializable
    @SerialName("subscription_quota")
    data class SubscriptionQuota(
        val request: AiSubscriptionQuotaRequest,
    ) : AiRequestResponseOperation
}

@Serializable
@JsonClassDiscriminator("payloadKind")
private sealed interface AiRequestResponsePayload {
    @Serializable
    @SerialName("connection_models")
    data class Models(val result: AiConnectionModels) : AiRequestResponsePayload

    @Serializable
    @SerialName("context_inspection")
    data class ContextInspection(val inspection: AiContextInspection) : AiRequestResponsePayload

    @Serializable
    @SerialName("call_failure")
    data class CallFailure(val failure: AiCallFailure) : AiRequestResponsePayload

    @Serializable
    @SerialName("call")
    data class Call(val response: AiRuntimeResponseWire) : AiRequestResponsePayload

    @Serializable
    @SerialName("embed")
    data class Embed(val response: AiEmbeddingResponseWire) : AiRequestResponsePayload

    @Serializable
    @SerialName("transcribe")
    data class Transcribe(val text: String) : AiRequestResponsePayload

    @Serializable
    @SerialName("synthesize")
    data class Synthesize(val response: AiSpeechSynthesisResponseWire) : AiRequestResponsePayload

    @Serializable
    @SerialName("subscription_quota")
    data class SubscriptionQuota(
        val snapshot: AiSubscriptionQuotaSnapshot,
    ) : AiRequestResponsePayload
}

@Serializable
private data class AiRuntimeRequestWire(
    val systemPrompts: List<String>,
    val messages: List<Conversation.Message>,
    val tools: List<AiToolDescriptor>,
    val options: AiRuntimeOptionsWire,
)

@Serializable
private data class AiRuntimeOptionsWire(
    val toolAccess: com.gromozeka.domain.tool.ToolAccessPolicy = com.gromozeka.domain.tool.ToolAccessPolicy.DenyListed(),
    val maxOutputTokens: Int?,
    val reasoning: AiReasoningConfig?,
    val toolChoice: ToolChoiceWire,
    val responseFormat: ResponseFormatWire,
    val assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat,
    val toolContext: JsonObject,
    val usagePurpose: String? = null,
    val executionDeadline: kotlin.time.Instant? = null,
)

@Serializable
private data class ToolChoiceWire(
    val kind: Kind,
    val requiredToolName: String? = null,
) {
    @Serializable
    enum class Kind {
        AUTO,
        NONE,
        REQUIRED_ANY,
        REQUIRED_TOOL,
    }
}

@Serializable
private data class ResponseFormatWire(
    val kind: Kind,
    val name: String? = null,
    val schema: JsonObject? = null,
    val description: String? = null,
    val strict: Boolean = true,
) {
    @Serializable
    enum class Kind {
        TEXT,
        JSON_SCHEMA,
    }
}

@Serializable
private data class AiRuntimeResponseWire(
    val messages: List<AiAssistantMessageWire>,
    val usage: AiUsage?,
    val contextUsage: com.gromozeka.domain.model.ai.AiContextUsage? = null,
    val finishReason: String?,
    val providerMetadata: JsonObject,
    val outcome: AiStepOutcome,
)

@Serializable
private data class AiAssistantMessageWire(
    val content: List<Conversation.Message.ContentItem>,
    val metadata: JsonObject,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class AiEmbeddingRequestWire(
    val selection: AiRuntimeSelection,
    val inputs: List<String>,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val useCache: Boolean = true,
)

@Serializable
private data class AiEmbeddingResponseWire(
    val modelId: String,
    val dimensions: Int,
    val vectors: List<AiEmbeddingVectorWire>,
    val promptTokens: Int?,
)

@Serializable
private data class AiEmbeddingVectorWire(
    val index: Int,
    val values: List<Float>,
)

@Serializable
@JsonClassDiscriminator("targetKind")
private sealed interface SpeechTranscriptionTargetWire {
    @Serializable
    @SerialName("configured_model")
    data class ConfiguredModel(val runtime: ResolvedAiRuntime) : SpeechTranscriptionTargetWire

    @Serializable
    @SerialName("local_whisper")
    data class LocalWhisper(
        val settings: UserProfile.SpeechSettings.SpeechToText.LocalWhisper,
    ) : SpeechTranscriptionTargetWire
}

@Serializable
private data class AiSpeechTranscriptionRequestWire(
    val audioBase64: String,
    val format: SpeechAudioFormat,
    val language: String?,
    val prompt: String?,
)

@Serializable
private data class AiSpeechSynthesisRequestWire(
    val selection: AiRuntimeSelection,
    val text: String,
    val voiceTone: String,
    val voice: String,
    val speed: Float,
)

@Serializable
private data class AiSpeechSynthesisResponseWire(
    val audioBase64: String,
    val mediaType: String,
    val fileExtension: String,
)

private fun AiRuntimeRequest.toWire(): AiRuntimeRequestWire =
    AiRuntimeRequestWire(
        systemPrompts = systemPrompts,
        messages = messages,
        tools = tools.map { AiToolDescriptor(it.definition, it.metadata) },
        options = options.toWire(),
    )

private fun AiRuntimeRequestWire.toRuntime(): AiRuntimeRequest =
    AiRuntimeRequest(
        systemPrompts = systemPrompts,
        messages = messages,
        tools = tools.map(::DescriptorOnlyAiToolCallback),
        options = options.toRuntime(),
    )

private fun AiRuntimeOptions.toWire(): AiRuntimeOptionsWire =
    AiRuntimeOptionsWire(
        toolAccess = toolAccess,
        maxOutputTokens = maxOutputTokens,
        reasoning = reasoning,
        toolChoice = toolChoice.toWire(),
        responseFormat = responseFormat.toWire(),
        assistantResponseFormat = assistantResponseFormat,
        toolContext = toolContext.toJsonObject(),
        usagePurpose = usagePurpose,
        executionDeadline = executionDeadline,
    )

private fun AiRuntimeOptionsWire.toRuntime(): AiRuntimeOptions =
    AiRuntimeOptions(
        toolAccess = toolAccess,
        maxOutputTokens = maxOutputTokens,
        reasoning = reasoning,
        toolChoice = toolChoice.toRuntime(),
        responseFormat = responseFormat.toRuntime(),
        assistantResponseFormat = assistantResponseFormat,
        toolContext = toolContext.mapValues { (_, value) -> value.toRuntimeValue() },
        usagePurpose = usagePurpose,
        executionDeadline = executionDeadline,
    )

private fun AiToolChoice.toWire(): ToolChoiceWire =
    when (this) {
        AiToolChoice.Auto -> ToolChoiceWire(ToolChoiceWire.Kind.AUTO)
        AiToolChoice.None -> ToolChoiceWire(ToolChoiceWire.Kind.NONE)
        AiToolChoice.RequiredAny -> ToolChoiceWire(ToolChoiceWire.Kind.REQUIRED_ANY)
        is AiToolChoice.RequiredTool -> ToolChoiceWire(ToolChoiceWire.Kind.REQUIRED_TOOL, name)
    }

private fun ToolChoiceWire.toRuntime(): AiToolChoice =
    when (kind) {
        ToolChoiceWire.Kind.AUTO -> AiToolChoice.Auto
        ToolChoiceWire.Kind.NONE -> AiToolChoice.None
        ToolChoiceWire.Kind.REQUIRED_ANY -> AiToolChoice.RequiredAny
        ToolChoiceWire.Kind.REQUIRED_TOOL -> AiToolChoice.RequiredTool(
            requireNotNull(requiredToolName) { "Required tool choice name is missing" }
        )
    }

private fun AiResponseFormat.toWire(): ResponseFormatWire =
    when (this) {
        AiResponseFormat.Text -> ResponseFormatWire(ResponseFormatWire.Kind.TEXT)
        is AiResponseFormat.JsonSchema -> ResponseFormatWire(
            kind = ResponseFormatWire.Kind.JSON_SCHEMA,
            name = name,
            schema = schema,
            description = description,
            strict = strict,
        )
    }

private fun ResponseFormatWire.toRuntime(): AiResponseFormat =
    when (kind) {
        ResponseFormatWire.Kind.TEXT -> AiResponseFormat.Text
        ResponseFormatWire.Kind.JSON_SCHEMA -> AiResponseFormat.JsonSchema(
            name = requireNotNull(name) { "JSON schema response format name is missing" },
            schema = requireNotNull(schema) { "JSON schema response format schema is missing" },
            description = description,
            strict = strict,
        )
    }

private fun AiRuntimeResponse.toWire(): AiRuntimeResponseWire =
    AiRuntimeResponseWire(
        messages = messages.map { AiAssistantMessageWire(it.content, it.metadata.toJsonObject()) },
        usage = usage,
        contextUsage = contextUsage,
        finishReason = finishReason,
        providerMetadata = providerMetadata.toJsonObject(),
        outcome = outcome,
    )

private fun AiRuntimeResponseWire.toRuntime(): AiRuntimeResponse =
    AiRuntimeResponse(
        messages = messages.map { message ->
            AiAssistantMessage(
                content = message.content,
                metadata = message.metadata.mapValues { (_, value) -> value.toRuntimeValue() },
            )
        },
        usage = usage,
        contextUsage = contextUsage,
        finishReason = finishReason,
        providerMetadata = providerMetadata.mapValues { (_, value) -> value.toRuntimeValue() },
        outcome = outcome,
    )

private fun AiEmbeddingRequest.toWire(): AiEmbeddingRequestWire =
    AiEmbeddingRequestWire(selection, inputs, useCache)

private fun AiEmbeddingRequestWire.toRuntime(): AiEmbeddingRequest =
    AiEmbeddingRequest(selection, inputs, useCache)

private fun AiEmbeddingResponse.toWire(): AiEmbeddingResponseWire =
    AiEmbeddingResponseWire(
        modelId = modelId,
        dimensions = dimensions,
        vectors = vectors.map { AiEmbeddingVectorWire(it.index, it.values) },
        promptTokens = promptTokens,
    )

private fun AiEmbeddingResponseWire.toRuntime(): AiEmbeddingResponse =
    AiEmbeddingResponse(
        modelId = modelId,
        dimensions = dimensions,
        vectors = vectors.map { AiEmbeddingVector(it.index, it.values) },
        promptTokens = promptTokens,
    )

private fun SpeechTranscriptionTarget.toWire(): SpeechTranscriptionTargetWire = when (this) {
    is SpeechTranscriptionTarget.ConfiguredModel -> SpeechTranscriptionTargetWire.ConfiguredModel(runtime)
    is SpeechTranscriptionTarget.LocalWhisper -> SpeechTranscriptionTargetWire.LocalWhisper(settings)
}

private fun SpeechTranscriptionTargetWire.toRuntime(): SpeechTranscriptionTarget = when (this) {
    is SpeechTranscriptionTargetWire.ConfiguredModel -> SpeechTranscriptionTarget.ConfiguredModel(runtime)
    is SpeechTranscriptionTargetWire.LocalWhisper -> SpeechTranscriptionTarget.LocalWhisper(settings)
}

private fun AiSpeechTranscriptionRequest.toWire(): AiSpeechTranscriptionRequestWire =
    AiSpeechTranscriptionRequestWire(
        audioBase64 = Base64.getEncoder().encodeToString(audioData),
        format = format,
        language = language,
        prompt = prompt,
    )

private fun AiSpeechTranscriptionRequestWire.toRuntime(): AiSpeechTranscriptionRequest =
    AiSpeechTranscriptionRequest(
        audioData = Base64.getDecoder().decode(audioBase64),
        format = format,
        language = language,
        prompt = prompt,
    )

private fun AiSpeechSynthesisRequest.toWire(): AiSpeechSynthesisRequestWire =
    AiSpeechSynthesisRequestWire(selection, text, voiceTone, voice, speed)

private fun AiSpeechSynthesisRequestWire.toRuntime(): AiSpeechSynthesisRequest =
    AiSpeechSynthesisRequest(selection, text, voiceTone, voice, speed)

private fun AiSpeechSynthesisResponse.toWire(): AiSpeechSynthesisResponseWire =
    AiSpeechSynthesisResponseWire(
        audioBase64 = Base64.getEncoder().encodeToString(audioData),
        mediaType = mediaType,
        fileExtension = fileExtension,
    )

private fun AiSpeechSynthesisResponseWire.toRuntime(): AiSpeechSynthesisResponse =
    AiSpeechSynthesisResponse(
        audioData = Base64.getDecoder().decode(audioBase64),
        mediaType = mediaType,
        fileExtension = fileExtension,
    )

private data class DescriptorOnlyAiToolCallback(
    private val descriptor: AiToolDescriptor,
) : AiToolCallback {
    override val definition: AiToolDefinition = descriptor.definition
    override val metadata: AiToolMetadata = descriptor.metadata

    override fun call(toolInput: String, context: ToolExecutionContext?): String =
        error("Descriptor-only AI tool callbacks cannot be executed on a provider Worker")
}

private fun Map<String, Any?>.toJsonObject(): JsonObject =
    JsonObject(mapValues { (_, value) -> value.toJsonElement() })

private fun Any?.toJsonElement(): JsonElement =
    when (this) {
        null -> JsonNull
        is JsonElement -> this
        is String -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is Byte -> JsonPrimitive(toInt())
        is Short -> JsonPrimitive(toInt())
        is Int -> JsonPrimitive(this)
        is Long -> JsonPrimitive(this)
        is Float -> JsonPrimitive(this)
        is Double -> JsonPrimitive(this)
        is Number -> JsonPrimitive(toString())
        is Map<*, *> -> JsonObject(
            entries.associate { (key, value) ->
                require(key is String) { "AI runtime metadata map keys must be strings" }
                key to value.toJsonElement()
            }
        )
        is Iterable<*> -> JsonArray(map { it.toJsonElement() })
        is Array<*> -> JsonArray(map { it.toJsonElement() })
        else -> JsonPrimitive(toString())
    }

private fun JsonElement.toRuntimeValue(): Any? =
    when (this) {
        JsonNull -> null
        is JsonObject -> mapValues { (_, value) -> value.toRuntimeValue() }
        is JsonArray -> map { it.toRuntimeValue() }
        is JsonPrimitive -> when {
            isString -> content
            booleanOrNull != null -> booleanOrNull
            longOrNull != null -> longOrNull
            doubleOrNull != null -> doubleOrNull
            else -> content
        }
    }
