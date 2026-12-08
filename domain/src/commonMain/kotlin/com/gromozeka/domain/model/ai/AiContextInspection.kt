package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.Artifact
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Conversation.Message.ContentItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The next request, not cumulative billed usage. Estimates never claim tokenizer accuracy. */
@Serializable
data class AiContextInspection(
    val inputTokens: Int,
    val precision: Precision,
    val nativeCompactionAvailable: Boolean = false,
) {
    init { require(inputTokens >= 0) { "Context size cannot be negative" } }

    @Serializable
    enum class Precision { PROVIDER_COUNT, REFERENCE_MODEL_ESTIMATE, USAGE_CALIBRATED_ESTIMATE, ESTIMATE }
}

class AiRequestTokenEstimationUnavailableException(message: String) : IllegalStateException(message)

/** Input and output must use the same projection and scale; change id when either changes. */
interface AiRequestTokenEstimator {
    val id: String
    /** Portable projection identity; change it when [providerStateTokens] semantics change. */
    val portableEstimatorId: String get() = AiRequestTokenEstimate.id
    fun input(request: AiRuntimeRequest): Int
    fun output(messages: List<AiAssistantMessage>): Int

    fun imageTokens(dimensions: Conversation.Message.ImageDimensions?): Int =
        AiImageInputTokenEstimate.tokens(tokenization = null, dimensions = dimensions)

    fun providerStateTokens(checkpoint: ContentItem.ContextCompactionResult): Int =
        AiRequestTokenEstimate.providerStateTokens(checkpoint)
}

/** Portable request projection with an overridable provider-state estimate. */
abstract class PortableAiRequestTokenEstimator : AiRequestTokenEstimator {
    final override val portableEstimatorId: String get() = id

    final override fun input(request: AiRuntimeRequest): Int =
        AiRequestTokenEstimate.input(request, ::providerStateTokens, ::imageTokens)

    final override fun output(messages: List<AiAssistantMessage>): Int =
        AiRequestTokenEstimate.output(messages, ::providerStateTokens, ::imageTokens)
}

/** Portable estimate when a route has no preflight counting API. UTF-8/4 includes non-ASCII input. */
object AiRequestTokenEstimate : PortableAiRequestTokenEstimator() {
    override val id: String = "portable-visible-context-v5+${AiImageInputTokenEstimate.FALLBACK_ID}+${AiDocumentInputTokenEstimate.ID}"
    private val json = Json { encodeDefaults = false }

    fun input(
        request: AiRuntimeRequest,
        providerStateTokens: (ContentItem.ContextCompactionResult) -> Int,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int = ::imageTokens,
    ): Int = checked(
        request.systemPrompts.sumOf { text(it).toLong() } +
            request.tools.sumOf { text(it.definition.name + it.definition.description + it.definition.inputSchema).toLong() + 8 } +
            request.messages.sumOf { message(it, providerStateTokens, imageTokens).toLong() } +
            when (val format = request.options.responseFormat) {
                is AiResponseFormat.JsonSchema -> text(format.schema.toString()).toLong()
                AiResponseFormat.Text -> 0L
            } + 8
    )

    fun message(message: Conversation.Message): Int = message(message, ::providerStateTokens, ::imageTokens)

    fun message(
        message: Conversation.Message,
        providerStateTokens: (ContentItem.ContextCompactionResult) -> Int,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int = ::imageTokens,
    ): Int = checked(
        message.content.sumOf { contentTokens(it, providerStateTokens, imageTokens).toLong() } +
            text(json.encodeToString(message.instructions)) + 4
    )

    fun output(
        messages: List<AiAssistantMessage>,
        providerStateTokens: (ContentItem.ContextCompactionResult) -> Int,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int = ::imageTokens,
    ): Int = checked(messages.sumOf {
        it.content.sumOf { item -> contentTokens(item, providerStateTokens, imageTokens).toLong() } + text("[]") + 4
    })

    override fun providerStateTokens(checkpoint: ContentItem.ContextCompactionResult): Int {
        val payload = checkpoint.payload as? ContentItem.ContextCompactionResult.Payload.OpaqueProviderState
            ?: error("Provider-state token estimation requires opaque provider state")
        return checked(opaqueTokens(payload.state))
    }

    private fun contentTokens(
        item: ContentItem,
        providerStateTokens: (ContentItem.ContextCompactionResult) -> Int,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int,
    ): Int = when (item) {
        is ContentItem.Thinking -> if (item.kind == ContentItem.Thinking.Kind.THINKING)
            text(item.thinking) else 0
        is ContentItem.ContextCompactionResult -> when (val payload = item.payload) {
            is ContentItem.ContextCompactionResult.Payload.ReadableSummary -> text(payload.text)
            is ContentItem.ContextCompactionResult.Payload.OpaqueProviderState -> providerStateTokens(item)
        }
        is ContentItem.ImageItem -> imageItemTokens(item, imageTokens)
        is ContentItem.DocumentItem -> documentItemTokens(item)
        is ContentItem.ArtifactItem -> when (item.artifact.kind) {
            Artifact.Kind.IMAGE -> checked(serializedTokens(item).toLong() + imageTokens(item.artifact.imageDimensions))
            Artifact.Kind.DOCUMENT -> checked(serializedTokens(item).toLong() +
                AiDocumentInputTokenEstimate.tokens(item.artifact.mediaType, item.artifact.sizeBytes))
            Artifact.Kind.FILE -> unavailable("Portable estimation does not support unmaterialized file artifacts")
        }
        is ContentItem.ToolResult -> toolResultTokens(item, imageTokens)
        else -> text(json.encodeToString(ContentItem.serializer(), item))
    }

    private fun imageItemTokens(
        item: ContentItem.ImageItem,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int,
    ): Int {
        val source = when (val source = item.source) {
            is Conversation.Message.ImageSource.Base64ImageSource -> source.copy(data = "")
            is Conversation.Message.ImageSource.UrlImageSource -> source.copy(url = "")
            is Conversation.Message.ImageSource.FileImageSource -> source.copy(fileId = "")
        }
        return checked(serializedTokens(item.copy(source = source)).toLong() + imageTokens(item.imageDimensions))
    }

    private fun documentItemTokens(item: ContentItem.DocumentItem): Int {
        val source = when (val source = item.source) {
            is Conversation.Message.DocumentSource.Base64DocumentSource -> source.copy(data = "")
        }
        return checked(serializedTokens(item.copy(source = source)).toLong() +
            AiDocumentInputTokenEstimate.tokens(item.source))
    }

    private fun toolResultTokens(
        item: ContentItem.ToolResult,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int,
    ): Int {
        var mediaTokenCount = 0L
        val result = item.result.map { data ->
            when (data) {
                is ContentItem.ToolResult.Data.Base64Data -> when (Artifact.Kind.fromMediaType(data.mediaType.value)) {
                    Artifact.Kind.IMAGE -> {
                        mediaTokenCount += imageTokens(data.imageDimensions)
                        data.copy(data = "")
                    }
                    Artifact.Kind.DOCUMENT -> {
                        mediaTokenCount += AiDocumentInputTokenEstimate.tokens(
                            data.mediaType.value,
                            AiDocumentInputTokenEstimate.decodedBase64Bytes(data.data),
                        )
                        data.copy(data = "")
                    }
                    Artifact.Kind.FILE -> unavailable("Portable estimation does not support inline binary tool data")
                }
                is ContentItem.ToolResult.Data.UrlData -> when (data.mediaType?.let { Artifact.Kind.fromMediaType(it.value) }) {
                    Artifact.Kind.IMAGE -> {
                        mediaTokenCount += imageTokens(null)
                        data.copy(url = "")
                    }
                    Artifact.Kind.DOCUMENT -> {
                        mediaTokenCount += AiDocumentInputTokenEstimate.tokens(requireNotNull(data.mediaType).value, null)
                        data.copy(url = "")
                    }
                    Artifact.Kind.FILE, null -> data
                }
                is ContentItem.ToolResult.Data.ArtifactData -> data.also {
                    when (data.artifact.kind) {
                        Artifact.Kind.IMAGE -> mediaTokenCount += imageTokens(data.artifact.imageDimensions)
                        Artifact.Kind.DOCUMENT -> mediaTokenCount += AiDocumentInputTokenEstimate.tokens(
                            data.artifact.mediaType,
                            data.artifact.sizeBytes,
                        )
                        Artifact.Kind.FILE -> Unit
                    }
                }
                is ContentItem.ToolResult.Data.Text -> data
            }
        }
        return checked(serializedTokens(item.copy(result = result)).toLong() + mediaTokenCount)
    }

    private fun serializedTokens(item: ContentItem): Int =
        text(json.encodeToString(ContentItem.serializer(), item))

    private fun opaqueTokens(value: JsonElement): Long = when (value) {
        is JsonObject -> value.entries.sumOf { (key, child) ->
            if (key == "encrypted_content" && child is JsonPrimitive && child.isString) {
                // Same decoded-payload approximation used by the subscription adapter; not base64 text tokens.
                ((child.content.length.toLong() * 3 / 4 - 650).coerceAtLeast(0) + 3) / 4
            } else if (key in setOf("id", "type", "call_id", "signature")) 0L else opaqueTokens(child)
        }
        is JsonArray -> value.sumOf(::opaqueTokens)
        is JsonPrimitive -> text(value.content).toLong()
    }

    fun text(text: String): Int = ((text.encodeToByteArray().size.toLong() + 3) / 4).toInt()

    private fun unavailable(message: String): Nothing =
        throw AiRequestTokenEstimationUnavailableException(message)

    private fun checked(tokens: Long): Int {
        require(tokens in 0..Int.MAX_VALUE.toLong()) { "Request is too large to count" }
        return tokens.toInt()
    }
}

/** Explicit connection capability, not a claim inferred from a gateway URL. */
val AiConnection.hasContextCountApi: Boolean
    get() = when (this) {
        is AiConnection.OpenAiApi -> responsesInputTokenCountEnabled
        is AiConnection.AnthropicApi -> true
        else -> false
    }
