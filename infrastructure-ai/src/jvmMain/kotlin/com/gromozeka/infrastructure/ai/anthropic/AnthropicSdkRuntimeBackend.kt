package com.gromozeka.infrastructure.ai.anthropic

import com.gromozeka.domain.model.assistantTextWithRuntimeObservations

import com.gromozeka.infrastructure.ai.diagnostics.AiTrafficDumpAnthropicClient
import com.gromozeka.infrastructure.ai.runtime.SdkHttpSupport
import com.gromozeka.infrastructure.ai.runtime.SdkHttpCallExecutor
import com.gromozeka.infrastructure.ai.runtime.SdkInferenceClient
import com.gromozeka.infrastructure.ai.runtime.SdkHttpClientPool
import com.gromozeka.infrastructure.ai.runtime.AnthropicControlledHttpClient
import com.gromozeka.infrastructure.ai.runtime.safeHttpFailure
import com.gromozeka.domain.model.ai.AiHttpSettings
import com.anthropic.errors.AnthropicException
import com.anthropic.core.LogLevel
import com.gromozeka.infrastructure.ai.runtime.ModelGenerationPolicy
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.anthropic.bedrock.backends.BedrockBackend
import com.anthropic.backends.Backend
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.core.jsonMapper
import com.anthropic.core.http.HttpRequest
import com.anthropic.core.http.HttpResponse
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.Base64ImageSource
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.DocumentBlockParam
import com.anthropic.models.messages.ImageBlockParam
import com.anthropic.models.messages.JsonOutputFormat
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCountTokensParams
import com.gromozeka.domain.model.ai.AiContextInspection
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.MessageParam
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.ThinkingBlockParam
import com.anthropic.models.messages.RedactedThinkingBlockParam
import com.anthropic.models.messages.Tool
import com.anthropic.models.messages.ToolChoiceAny
import com.anthropic.models.messages.ToolChoiceNone
import com.anthropic.models.messages.ToolResultBlockParam
import com.anthropic.models.messages.ToolUnion
import com.anthropic.models.messages.ToolUseBlockParam
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.projectedMessages
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiAssistantMessage
import com.gromozeka.domain.model.ai.AiContextUsage
import com.gromozeka.domain.model.ai.AiResponseFormat
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeResponse
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.model.ai.AiUsage
import com.gromozeka.domain.service.AiRuntime
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.domain.tool.AiToolCallback
import com.gromozeka.infrastructure.ai.parsers.AssistantResponseParser
import com.gromozeka.infrastructure.ai.parsers.OptionalAssistantFinalResponse
import com.gromozeka.infrastructure.ai.runtime.AiRuntimeBackend
import klog.KLoggers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.springframework.stereotype.Service
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain
import kotlin.jvm.optionals.getOrNull
import java.util.Base64

@Service
internal class AnthropicSdkRuntimeBackend(
    private val settingsProvider: SettingsProvider,
    private val httpClients: SdkHttpClientPool,
    private val admission: com.gromozeka.domain.service.AiCallAdmission,
) : AiRuntimeBackend {

    override fun supports(connectionKind: AiConnection.Kind): Boolean =
        connectionKind == AiConnection.Kind.ANTHROPIC_API || connectionKind == AiConnection.Kind.ANTHROPIC_BEDROCK

    override fun createRuntime(
        runtime: ResolvedAiRuntime,
        workspaceRootPath: String?
    ): AiRuntime {
        val connection = runtime.connection
        val modelConfiguration = runtime.modelConfiguration
        val connectionKind = connection.kind
        val messageMapper = AnthropicSdkMessageMapper(connectionKind, connection.id.value, modelConfiguration.providerModelId, ModelGenerationPolicy(runtime.modelSpec))
        var count: (suspend (AiRuntimeRequest) -> AiContextInspection)? = null
        val execute: suspend (AiRuntimeRequest) -> AiRuntimeResponse = when (connectionKind) {
            AiConnection.Kind.ANTHROPIC_API -> {
                val executor = SdkHttpCallExecutor(connection, modelConfiguration.defaultParameters.timeoutSeconds, admission = admission, modelConfiguration = modelConfiguration) { end ->
                    createDirectAnthropicClient(connection, end)
                }
                count = { request ->
                    val options = executor.withDeadline(request.options.copy(usagePurpose = "CONTEXT_COUNT"))
                    val params = messageMapper.toCountParams(modelConfiguration.providerModelId, request)
                    executor.call(options) { client, remaining, _ ->
                        client.async().messages().countTokens(params, com.anthropic.core.RequestOptions.builder().timeout(remaining).build())
                            .thenApply { AiContextInspection(Math.toIntExact(it.inputTokens()), AiContextInspection.Precision.PROVIDER_COUNT) }
                    }
                }
                val call: suspend (AiRuntimeRequest) -> AiRuntimeResponse = { request ->
                    val options = executor.withDeadline(request.options)
                    val params = messageMapper.toCreateParams(modelConfiguration.providerModelId, request)
                    executor.call(options) { client, remaining, _ ->
                        client.async().messages().create(params, com.anthropic.core.RequestOptions.builder().timeout(remaining).build())
                            .thenApply { messageMapper.toRuntimeResponse(it, request.options.assistantResponseFormat, request.options.responseFormat) }
                    }
                }
                call
            }
            AiConnection.Kind.ANTHROPIC_BEDROCK -> { request ->
                val params = messageMapper.toCreateParams(modelConfiguration.providerModelId, request)
                admission.execute(modelConfiguration, request.options.usagePurpose ?: "INFERENCE", request.options.executionDeadline) {
                    withContext(Dispatchers.IO) {
                        try {
                            val client = createBedrockAnthropicClient(connection)
                            AutoCloseable { client.close() }.use { messageMapper.toRuntimeResponse(client.messages().create(params), request.options.assistantResponseFormat, request.options.responseFormat) }
                        } catch (error: AnthropicException) { throw error.safeHttpFailure() }
                    }
                }
            }
            else -> error("Anthropic SDK runtime does not support connection kind $connectionKind")
        }

        return AnthropicSdkRuntime(
            connectionKind,
            modelConfiguration.providerModelId,
            execute, count
        )
    }

    private fun createDirectAnthropicClient(connection: AiConnection, deadlineNanos: Long): SdkInferenceClient<AnthropicClient> {
        val settings = SdkHttpSupport.settings(connection)
        val baseUrl = SdkHttpSupport.baseUrl(connection, "https://api.anthropic.com")
        val token = SdkHttpSupport.token(connection, settingsProvider, "ANTHROPIC_API_KEY")
        val transport = httpClients.openTransport(connection, baseUrl, deadlineNanos)
        try {
            val backend = com.anthropic.backends.AnthropicBackend.builder().baseUrl(baseUrl).apply {
                when (settings.authentication) {
                    AiHttpSettings.Authentication.PROVIDER_DEFAULT -> apiKey(token)
                    AiHttpSettings.Authentication.BEARER -> authToken(token)
                }
            }.build()
            val http = AnthropicControlledHttpClient(transport, backend)
            val options = com.anthropic.core.ClientOptions.builder().httpClient(http).baseUrl(baseUrl)
                .maxRetries(0).logLevel(LogLevel.OFF)
                .apply { SdkHttpSupport.headers(settings).forEach { (name, value) -> replaceHeaders(name, value) } }
            backend.applyCredentials(http, options)
            val client = com.anthropic.client.AnthropicClientImpl(options.build())
            return SdkInferenceClient(client, transport) { client.close() }
        } catch (error: Exception) { transport.close(); throw error }
    }

    private fun createBedrockAnthropicClient(connection: AiConnection): AnthropicClient {
        val awsConnection = connection as? AiConnection.AwsAiConnection
            ?: error("Bedrock Anthropic connection must expose AWS settings")
        val region = awsConnection.awsRegion?.takeIf { it.isNotBlank() }
        val baseUrl = (connection as? AiConnection.HttpAiConnection)?.baseUrl?.takeIf { it.isNotBlank() }
        val profile = awsConnection.awsProfile?.takeIf { it.isNotBlank() }
        val standardBackend = createBedrockBackend(region, profile)
        val backend = baseUrl?.let { BaseUrlOverrideBackend(standardBackend, it) } ?: standardBackend

        KLoggers.logger(this).info {
            "Creating Anthropic Bedrock client: " +
                "region=${region ?: "default-chain"} profile=${profile ?: "default-chain"} " +
                "baseUrlOverride=${baseUrl != null}"
        }

        return AnthropicOkHttpClient.builder()
            .maxRetries(0)
            .backend(backend)
            .addInterceptor { AiTrafficDumpAnthropicClient(it) }
            .build()
    }

    private fun createBedrockBackend(region: String?, profile: String?): BedrockBackend {
        val apiKey = System.getenv("AWS_BEARER_TOKEN_BEDROCK")?.takeIf { it.isNotBlank() }
        val resolvedRegion = resolveBedrockRegion(region, profile)
        val builder = BedrockBackend.builder().region(resolvedRegion)

        if (apiKey != null && profile == null) {
            return builder.apiKey(apiKey).build()
        }

        val credentialsProvider = DefaultCredentialsProvider.builder()
            .apply {
                profile?.let(::profileName)
                asyncCredentialUpdateEnabled(true)
            }
            .build()

        credentialsProvider.resolveCredentials()

        return builder
            .awsCredentialsProvider(credentialsProvider)
            .build()
    }

    private fun resolveBedrockRegion(region: String?, profile: String?): Region =
        region
            ?.let(Region::of)
            ?: DefaultAwsRegionProviderChain.builder()
                .apply { profile?.let(::profileName) }
                .build()
                .region
}

private class BaseUrlOverrideBackend(
    private val delegate: Backend,
    private val baseUrl: String,
) : Backend {
    override fun baseUrl(): String = baseUrl
    override fun prepareRequest(request: HttpRequest): HttpRequest = delegate.prepareRequest(request)
    override fun authorizeRequest(request: HttpRequest): HttpRequest = delegate.authorizeRequest(request)
    override fun prepareResponse(response: HttpResponse): HttpResponse = delegate.prepareResponse(response)
    override fun close() = delegate.close()
}

private class AnthropicSdkRuntime(
    private val connectionKind: AiConnection.Kind,
    private val modelName: String,
    private val execute: suspend (AiRuntimeRequest) -> AiRuntimeResponse,
    private val count: (suspend (AiRuntimeRequest) -> AiContextInspection)?,
) : AiRuntime {
    private val log = KLoggers.logger(this)

    override suspend fun inspectContext(request: AiRuntimeRequest, allowProviderCount: Boolean): AiContextInspection =
        if (allowProviderCount && count != null) count.invoke(request) else super.inspectContext(request, false)

    override suspend fun call(request: AiRuntimeRequest): AiRuntimeResponse {
        log.info {
            "Calling Anthropic SDK runtime: connectionKind=$connectionKind model=$modelName " +
                "messages=${request.messages.size} tools=${request.tools.size} " +
                "responseFormat=${request.options.responseFormat.logName()}"
        }

        val mapped = execute(request)
        val transformations = mapped.providerMetadata["inputTransformations"] as? JsonArray
        if (!transformations.isNullOrEmpty()) {
            log.info { "Anthropic transformed thinking blocks: model=$modelName transformations=$transformations" }
        }
        return mapped
    }

    override fun stream(request: AiRuntimeRequest): Flow<AiRuntimeResponse> = flow {
        emit(call(request))
    }
}

internal class AnthropicSdkMessageMapper(
    private val connectionKind: AiConnection.Kind,
    private val connectionId: String? = null,
    private val requestedModelName: String? = null,
    private val generation: ModelGenerationPolicy = ModelGenerationPolicy(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun toCountParams(modelName: String, request: AiRuntimeRequest): MessageCountTokensParams {
        val mapped = toCreateParams(modelName, request.copy(options = request.options.copy(
            maxOutputTokens = generation.outputTokenLimit(request.options))))
        val fields = Json.parseToJsonElement(com.anthropic.core.jsonMapper().writeValueAsString(mapped._body())).jsonObject
        val body = com.anthropic.core.jsonMapper().readValue(JsonObject(fields.filterKeys {
            it in setOf("model", "messages", "system", "tools", "tool_choice", "thinking", "output_config", "cache_control")
        }).toString(), MessageCountTokensParams.Body::class.java)
        return MessageCountTokensParams.builder().body(body).apply {
            if (generation.behavior.anthropicThinkingPrefixDrop) putAdditionalHeader("anthropic-beta", AnthropicThinkingParameters.PREFIX_DROP_BETA)
        }.build()
    }

    fun toCreateParams(modelName: String, request: AiRuntimeRequest): MessageCreateParams {
        val reasoning = generation.reasoning(request.options, request.tools.isNotEmpty())
        val outputBudget = generation.requiredOutputTokens(request)

        val builder = MessageCreateParams.builder()
            .model(modelName)
            .maxTokens(outputBudget.toLong())

        val systemPrompt = request.systemPrompts
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        if (systemPrompt.isNotBlank()) {
            if (connectionKind == AiConnection.Kind.ANTHROPIC_API) {
                builder.systemOfTextBlockParams(
                    listOf(
                        TextBlockParam.builder()
                            .text(systemPrompt)
                            .cacheControl(CacheControlEphemeral.builder().build())
                            .build()
                    )
                )
            } else {
                builder.system(systemPrompt)
            }
        }

        val messages = request.projectedMessages(connectionKind).mapNotNull { toMessageParam(it, modelName) }
        require(messages.isNotEmpty()) { "Anthropic request must contain at least one user or assistant message" }
        builder.messages(messages)

        if (connectionKind == AiConnection.Kind.ANTHROPIC_API) {
            builder.cacheControl(CacheControlEphemeral.builder().build())
        }

        applyTools(builder, request.tools, request.options.toolChoice)
        AnthropicThinkingParameters.create(reasoning, generation.behavior)
            ?.let(builder::thinking)
        if (generation.behavior.anthropicThinkingPrefixDrop) {
            builder.putAdditionalHeader("anthropic-beta", AnthropicThinkingParameters.PREFIX_DROP_BETA)
        }
        applyOutputConfig(builder, request.options.copy(reasoning = reasoning))

        return builder.build()
    }

    fun toRuntimeResponse(
        message: Message,
        assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat,
        responseFormat: AiResponseFormat = AiResponseFormat.Text,
    ): AiRuntimeResponse {
        val stopReason = message.stopReason().getOrNull()?.asString()
        val providerOutcome = when (stopReason) {
            "end_turn", "stop_sequence" -> AiStepOutcome.COMPLETE
            "tool_use" -> AiStepOutcome.TOOL_CALLS
            "pause_turn" -> AiStepOutcome.CONTINUE
            "max_tokens", "model_context_window_exceeded" -> AiStepOutcome.INCOMPLETE
            "refusal" -> AiStepOutcome.REFUSED
            else -> AiStepOutcome.FAILED
        }
        val outcome = OptionalAssistantFinalResponse.classify(
            responseFormat,
            providerOutcome,
            finalTexts = { message.content().mapNotNull { it.text().getOrNull()?.text() } },
            hasOtherOutput = { message.content().any { it.text().isEmpty && it.thinking().isEmpty && it.redactedThinking().isEmpty } },
        )
        val content = if (outcome == AiStepOutcome.SILENT) emptyList() else message.content().flatMap {
            toContentItems(it, assistantResponseFormat, outcome != AiStepOutcome.COMPLETE)
        }
        val assistantMessages = if (content.isEmpty()) {
            emptyList()
        } else {
            listOf(
                AiAssistantMessage(
                    content = content,
                    metadata = mapOf(
                        "provider" to connectionKind.name,
                        "model" to (requestedModelName ?: message.model().asString()),
                        "reportedModel" to message.model().asString(),
                        "messageId" to message.id(),
                        "connectionId" to connectionId,
                        "anthropicContent" to json.parseToJsonElement(jsonMapper().writeValueAsString(message.content())),
                    )
                )
            )
        }

        val usage = toAiUsage(message.usage())
        return AiRuntimeResponse(
            messages = assistantMessages,
            usage = usage,
            contextUsage = contextUsage(message.usage()),
            finishReason = stopReason,
            outcome = outcome,
            providerMetadata = mapOf(
                "provider" to connectionKind.name,
                "model" to (requestedModelName ?: message.model().asString()),
                "reportedModel" to message.model().asString(),
                "messageId" to message.id(),
                "contentBlockCount" to message.content().size,
                "inputTransformations" to message._additionalProperties()["input_transformations"]?.toKotlinxJsonElement(),
            )
        )
    }

    private fun toMessageParam(message: Conversation.Message, modelName: String): MessageParam? {
        return when (message.role) {
            Conversation.Message.Role.USER -> toUserMessageParam(message)
            Conversation.Message.Role.RUNTIME -> toUserMessageParam(message)
            Conversation.Message.Role.ASSISTANT -> toAssistantMessageParam(message, modelName)
            Conversation.Message.Role.SYSTEM -> null
        }
    }

    private fun toUserMessageParam(message: Conversation.Message): MessageParam? {
        val blocks = mutableListOf<ContentBlockParam>()
        message.content
            .filterIsInstance<Conversation.Message.ContentItem.ToolResult>()
            .map(::toolResultBlock)
            .forEach(blocks::add)

        val text = userText(message)
        if (text.isNotBlank()) {
            blocks.add(textBlock(text))
        }

        message.content
            .filterIsInstance<Conversation.Message.ContentItem.ImageItem>()
            .map { it.toAnthropicImageBlock() }
            .forEach(blocks::add)

        message.content
            .filterIsInstance<Conversation.Message.ContentItem.DocumentItem>()
            .map { it.toAnthropicDocumentBlock() }
            .forEach(blocks::add)

        return blocks.takeIf { it.isNotEmpty() }?.let {
            MessageParam.builder()
                .role(MessageParam.Role.USER)
                .contentOfBlockParams(it)
                .build()
        }
    }

    private fun Conversation.Message.ContentItem.ImageItem.toAnthropicImageBlock(): ContentBlockParam {
        val image = when (val imageSource = source) {
            is Conversation.Message.ImageSource.Base64ImageSource -> {
                val source = Base64ImageSource.builder()
                    .data(imageSource.data)
                    .mediaType(Base64ImageSource.MediaType.of(imageSource.mediaType))
                    .build()
                ImageBlockParam.builder().source(source).build()
            }
            is Conversation.Message.ImageSource.UrlImageSource ->
                ImageBlockParam.builder().urlSource(imageSource.url).build()
            is Conversation.Message.ImageSource.FileImageSource ->
                error("Anthropic does not accept a provider-independent image file id")
        }
        return ContentBlockParam.ofImage(image)
    }

    private fun Conversation.Message.ContentItem.DocumentItem.toAnthropicDocumentBlock(): ContentBlockParam =
        when (val documentSource = source) {
            is Conversation.Message.DocumentSource.Base64DocumentSource -> {
                val builder = DocumentBlockParam.builder().title(documentSource.fileName)
                when {
                    documentSource.mediaType == "application/pdf" ->
                        builder.base64Source(documentSource.data)
                    documentSource.mediaType.startsWith("text/") ||
                        documentSource.mediaType in ANTHROPIC_TEXT_DOCUMENT_TYPES ->
                        builder.textSource(
                            Base64.getDecoder().decode(documentSource.data).toString(Charsets.UTF_8)
                        )
                    else -> error(
                        "Anthropic does not support attachment type ${documentSource.mediaType}"
                    )
                }
                ContentBlockParam.ofDocument(builder.build())
            }
        }

    private fun toAssistantMessageParam(message: Conversation.Message, modelName: String): MessageParam? {
        val toolResults = message.content.filterIsInstance<Conversation.Message.ContentItem.ToolResult>()
        if (toolResults.isNotEmpty()) {
            return MessageParam.builder()
                .role(MessageParam.Role.USER)
                .contentOfBlockParams(toolResults.map(::toolResultBlock))
                .build()
        }

        val metadata = message.providerMetadata
        val sameProvider = metadata["provider"]?.jsonPrimitive?.contentOrNull == connectionKind.name &&
            metadata["connectionId"]?.jsonPrimitive?.contentOrNull == connectionId &&
            metadata["model"]?.jsonPrimitive?.contentOrNull == modelName
        val rawBlocks = metadata["anthropicContent"] as? JsonArray
        val observation = message.assistantTextWithRuntimeObservations("")
        check(observation.isEmpty() || rawBlocks == null) { "Runtime completion cannot contain provider-signed replay blocks" }
        val blocks = if (sameProvider && rawBlocks != null) {
            rawBlocks.map { jsonMapper().readValue(it.toString(), ContentBlockParam::class.java) }
        } else message.content.mapNotNull { item ->
            when (item) {
                is Conversation.Message.ContentItem.Thinking -> if (sameProvider) thinkingBlock(item) else null
                is Conversation.Message.ContentItem.AssistantMessage -> textBlock(item.structured.fullText)
                is Conversation.Message.ContentItem.ContextCompactionResult -> textBlock(item.toAnthropicText())
                is Conversation.Message.ContentItem.ToolCall -> toolUseBlock(item)
                else -> null
            }
        }

        val observedBlocks = listOfNotNull(observation.takeIf(String::isNotBlank)?.let(::textBlock)) + blocks
        return observedBlocks.takeIf { it.isNotEmpty() }?.let {
            MessageParam.builder()
                .role(MessageParam.Role.ASSISTANT)
                .contentOfBlockParams(it)
                .build()
        }
    }

    private fun Conversation.Message.ContentItem.ContextCompactionResult.toAnthropicText(): String =
        when (val payload = payload) {
            is Conversation.Message.ContentItem.ContextCompactionResult.Payload.ReadableSummary ->
                "Earlier conversation compact:\n${payload.text.trim()}"

            is Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState ->
                error("Anthropic runtime cannot replay opaque compaction state for provider=${providerScope?.provider}")
        }

    private fun userText(message: Conversation.Message): String {
        val instructionsPrefix = message.instructions
            .joinToString("\n") { it.toXmlLine() }
        val text = message.content
            .mapNotNull { it.userInputTextOrNull() }
            .joinToString("\n")

        return listOf(instructionsPrefix, text)
            .filter { it.isNotBlank() }
            .joinToString("\n")
    }

    private fun textBlock(text: String): ContentBlockParam =
        ContentBlockParam.ofText(
            TextBlockParam.builder()
                .text(text)
                .build()
        )

    private fun thinkingBlock(thinking: Conversation.Message.ContentItem.Thinking): ContentBlockParam? {
        val signature = thinking.signature?.takeIf { it.isNotBlank() } ?: return null
        if (thinking.kind == Conversation.Message.ContentItem.Thinking.Kind.REDACTED) {
            return ContentBlockParam.ofRedactedThinking(RedactedThinkingBlockParam.builder().data(signature).build())
        }

        return ContentBlockParam.ofThinking(
            ThinkingBlockParam.builder()
                .thinking(thinking.thinking)
                .signature(signature)
                .build()
        )
    }

    private fun toolUseBlock(toolCall: Conversation.Message.ContentItem.ToolCall): ContentBlockParam =
        ContentBlockParam.ofToolUse(
            ToolUseBlockParam.builder()
                .id(toolCall.id.value)
                .name(toolCall.call.name)
                .input(toolUseInput(toolCall.call.input))
                .build()
        )

    private fun toolResultBlock(toolResult: Conversation.Message.ContentItem.ToolResult): ContentBlockParam =
        ContentBlockParam.ofToolResult(
            ToolResultBlockParam.builder()
                .toolUseId(toolResult.toolUseId.value)
                .contentOfBlocks(toolResult.toAnthropicToolResultBlocks())
                .isError(toolResult.isError)
                .build()
        )

    private fun Conversation.Message.ContentItem.ToolResult.toAnthropicToolResultBlocks():
        List<ToolResultBlockParam.Content.Block> = result.map { data ->
            when (data) {
                is Conversation.Message.ContentItem.ToolResult.Data.Text ->
                    ToolResultBlockParam.Content.Block.ofText(
                        TextBlockParam.builder().text(data.content).build()
                    )

                is Conversation.Message.ContentItem.ToolResult.Data.Base64Data ->
                    data.toAnthropicToolResultBlock()

                is Conversation.Message.ContentItem.ToolResult.Data.UrlData ->
                    if (data.mediaType?.value?.startsWith("image/") == true) {
                        ToolResultBlockParam.Content.Block.ofImage(
                            ImageBlockParam.builder().urlSource(data.url).build()
                        )
                    } else {
                        ToolResultBlockParam.Content.Block.ofText(
                            TextBlockParam.builder().text("[url ${data.url}]").build()
                        )
                    }

                is Conversation.Message.ContentItem.ToolResult.Data.ArtifactData ->
                    error("Anthropic received an unmaterialized tool artifact: ${data.artifact.id.value}")
            }
        }

    private fun Conversation.Message.ContentItem.ToolResult.Data.Base64Data.toAnthropicToolResultBlock():
        ToolResultBlockParam.Content.Block = when {
            mediaType.value.startsWith("image/") -> {
                val source = Base64ImageSource.builder()
                    .data(data)
                    .mediaType(Base64ImageSource.MediaType.of(mediaType.value))
                    .build()
                ToolResultBlockParam.Content.Block.ofImage(
                    ImageBlockParam.builder().source(source).build()
                )
            }

            mediaType.value == "application/pdf" ->
                ToolResultBlockParam.Content.Block.ofDocument(
                    DocumentBlockParam.builder()
                        .title(fileName ?: "tool-output.pdf")
                        .base64Source(data)
                        .build()
                )

            mediaType.value.startsWith("text/") || mediaType.value in ANTHROPIC_TEXT_DOCUMENT_TYPES ->
                ToolResultBlockParam.Content.Block.ofDocument(
                    DocumentBlockParam.builder()
                        .title(fileName ?: "tool-output.txt")
                        .textSource(Base64.getDecoder().decode(data).toString(Charsets.UTF_8))
                        .build()
                )

            else -> error("Anthropic does not support binary tool result type ${mediaType.value}")
        }

    private fun toolUseInput(input: JsonElement): ToolUseBlockParam.Input {
        val builder = ToolUseBlockParam.Input.builder()
        if (input is JsonObject) {
            builder.putAllAdditionalProperties(input.toAnthropicProperties())
        } else {
            builder.putAdditionalProperty("value", input.toAnthropicJsonValue())
        }
        return builder.build()
    }

    private fun applyTools(
        builder: MessageCreateParams.Builder,
        tools: List<AiToolCallback>,
        toolChoice: AiToolChoice,
    ) {
        if (tools.isNotEmpty() && toolChoice !is AiToolChoice.None) {
            builder.tools(tools.map(::toAnthropicTool))
        }

        when (toolChoice) {
            AiToolChoice.Auto -> Unit
            AiToolChoice.None -> builder.toolChoice(ToolChoiceNone.builder().build())
            AiToolChoice.RequiredAny -> builder.toolChoice(ToolChoiceAny.builder().build())
            is AiToolChoice.RequiredTool -> builder.toolToolChoice(toolChoice.name)
        }
    }

    private fun toAnthropicTool(callback: AiToolCallback): ToolUnion {
        val schema = json.parseToJsonElement(callback.definition.inputSchema)
        require(schema is JsonObject) {
            "Tool ${callback.definition.name} input schema must be a JSON object"
        }

        val inputSchema = Tool.InputSchema.builder()
            .putAllAdditionalProperties(schema.toAnthropicProperties())
            .build()

        return ToolUnion.ofTool(
            Tool.builder()
                .name(callback.definition.name)
                .description(callback.definition.description)
                .inputSchema(inputSchema)
                .build()
        )
    }

    private fun applyOutputConfig(
        builder: MessageCreateParams.Builder,
        options: AiRuntimeOptions,
    ) {
        val outputConfigBuilder = OutputConfig.builder()
        var hasOutputConfig = false

        options.reasoning?.effort?.let { effort ->
            outputConfigBuilder.effort(OutputConfig.Effort.of(effort.name.lowercase()))
            hasOutputConfig = true
        }

        val responseFormat = options.responseFormat
        if (responseFormat is AiResponseFormat.JsonSchema) {
            require(supportsNativeStructuredOutput()) {
                "Connection kind $connectionKind does not support Anthropic native structured output"
            }
            outputConfigBuilder.format(
                JsonOutputFormat.builder()
                    .schema(
                        JsonOutputFormat.Schema.builder()
                            .putAllAdditionalProperties(responseFormat.schema.toAnthropicProperties())
                            .build()
                    )
                    .build()
            )
            hasOutputConfig = true
        }

        if (hasOutputConfig) {
            builder.outputConfig(outputConfigBuilder.build())
        }
    }

    private fun supportsNativeStructuredOutput(): Boolean =
        connectionKind == AiConnection.Kind.ANTHROPIC_API

    private fun toContentItems(
        block: com.anthropic.models.messages.ContentBlock,
        assistantResponseFormat: AiModelConfiguration.AssistantResponseFormat,
        progress: Boolean,
    ): List<Conversation.Message.ContentItem> {
        val items = mutableListOf<Conversation.Message.ContentItem>()

        block.thinking().getOrNull()?.let { thinking ->
            items.add(
                Conversation.Message.ContentItem.Thinking(
                    thinking = thinking.thinking(),
                    signature = thinking.signature(),
                    state = Conversation.Message.BlockState.COMPLETE
                )
            )
        }

        block.redactedThinking().getOrNull()?.let { redacted ->
            items.add(
                Conversation.Message.ContentItem.Thinking(
                    thinking = "",
                    signature = redacted.data(),
                    kind = Conversation.Message.ContentItem.Thinking.Kind.REDACTED,
                    state = Conversation.Message.BlockState.COMPLETE
                )
            )
        }

        block.text().getOrNull()?.let { text ->
            items.add(
                Conversation.Message.ContentItem.AssistantMessage(
                    structured = if (progress) AssistantResponseParser.parseProgress(text.text(), assistantResponseFormat)
                        else AssistantResponseParser.parse(text.text(), assistantResponseFormat),
                    state = Conversation.Message.BlockState.COMPLETE
                )
            )
        }

        block.toolUse().getOrNull()?.let { toolUse ->
            items.add(
                Conversation.Message.ContentItem.ToolCall(
                    id = Conversation.Message.ContentItem.ToolCall.Id(toolUse.id()),
                    call = Conversation.Message.ContentItem.ToolCall.Data(
                        name = toolUse.name(),
                        input = toolUse._input().toKotlinxJsonElement()
                    ),
                    state = Conversation.Message.BlockState.COMPLETE
                )
            )
        }

        if (items.isEmpty()) {
            items.add(AssistantResponseParser.providerBlock(json.parseToJsonElement(jsonMapper().writeValueAsString(block))))
        }
        return items
    }

    private fun contextUsage(usage: com.anthropic.models.messages.Usage): AiContextUsage? {
        val raw = Json.parseToJsonElement(jsonMapper().writeValueAsString(usage)).jsonObject
        val iterations = raw["iterations"] as? JsonArray
        if (iterations == null) return toAiUsage(usage).let { AiContextUsage(it.totalInputTokens, it.totalOutputTokens) }
        val last = iterations.map { it.jsonObject }.lastOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "message" }
            ?: return null
        val input = last["input_tokens"]?.jsonPrimitive?.longOrNull ?: return null
        val cacheRead = last["cache_read_input_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
        val cacheCreate = last["cache_creation_input_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
        return AiContextUsage(Math.toIntExact(input + cacheRead + cacheCreate),
            last["output_tokens"]?.jsonPrimitive?.longOrNull?.let(Math::toIntExact))
    }

    private fun toAiUsage(usage: com.anthropic.models.messages.Usage): AiUsage =
        AiUsage(
            promptTokens = usage.inputTokens().toIntClamped(),
            completionTokens = usage.outputTokens().toIntClamped(),
            cacheCreationTokens = usage.cacheCreationInputTokens().orElse(0L).toIntClamped(),
            cacheReadTokens = usage.cacheReadInputTokens().orElse(0L).toIntClamped(),
        )

    private fun JsonObject.toAnthropicProperties(): Map<String, JsonValue> =
        mapValues { (_, value) -> value.toAnthropicJsonValue() }

    private fun JsonElement.toAnthropicJsonValue(): JsonValue =
        JsonValue.from(toJsonCompatibleValue())

    private fun JsonElement.toJsonCompatibleValue(): Any? =
        when (this) {
            JsonNull -> null
            is JsonObject -> mapValues { (_, value) -> value.toJsonCompatibleValue() }
            is JsonArray -> map { it.toJsonCompatibleValue() }
            is JsonPrimitive -> when {
                isString -> content
                booleanOrNull != null -> booleanOrNull
                longOrNull != null -> longOrNull
                doubleOrNull != null -> doubleOrNull
                else -> content
            }
        }

    private fun JsonValue.toKotlinxJsonElement(): JsonElement =
        accept(
            object : JsonValue.Visitor<JsonElement> {
                override fun visitNull(): JsonElement = JsonNull
                override fun visitMissing(): JsonElement = JsonNull
                override fun visitBoolean(value: Boolean): JsonElement = JsonPrimitive(value)
                override fun visitNumber(value: Number): JsonElement =
                    when (value) {
                        is Byte, is Short, is Int, is Long -> JsonPrimitive(value.toLong())
                        else -> JsonPrimitive(value.toDouble())
                    }

                override fun visitString(value: String): JsonElement = JsonPrimitive(value)
                override fun visitArray(values: List<JsonValue>): JsonElement =
                    JsonArray(values.map { it.toKotlinxJsonElement() })

                override fun visitObject(values: Map<String, JsonValue>): JsonElement =
                    JsonObject(values.mapValues { (_, value) -> value.toKotlinxJsonElement() })
            }
        )

    private fun Long.toIntClamped(): Int =
        coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

    companion object {
        private val ANTHROPIC_TEXT_DOCUMENT_TYPES = setOf(
            "application/json",
            "application/xml",
            "application/yaml",
            "application/x-yaml",
        )
    }
}

private fun AiResponseFormat.logName(): String =
    when (this) {
        AiResponseFormat.Text -> "text"
        is AiResponseFormat.JsonSchema -> "json_schema:$name"
    }
