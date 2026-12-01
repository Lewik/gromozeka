package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiImageInputTokenEstimate
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiRequestTokenEstimate
import com.gromozeka.domain.model.ai.AiRequestTokenEstimationUnavailableException
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.PortableAiRequestTokenEstimator
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class OpenAiProviderStateTokenEstimator(
    private val provider: String,
    private val connectionId: String,
    private val modelConfigurationId: String,
    private val modelName: String,
    private val imageInputTokenization: AiModelSpec.ImageInputTokenization?,
) : PortableAiRequestTokenEstimator() {
    override val id: String = "${AiRequestTokenEstimate.id}+${OpenAiProviderStateTokenEstimate.ID}+" +
        (imageInputTokenization?.identity ?: "image-unavailable")

    override fun imageTokens(dimensions: Conversation.Message.ImageDimensions?): Int =
        AiImageInputTokenEstimate.tokens(imageInputTokenization, dimensions)

    override fun providerStateTokens(checkpoint: Conversation.Message.ContentItem.ContextCompactionResult): Int {
        checkpoint.providerScope?.let { scope ->
            require(scope.provider == provider && scope.connectionId == connectionId &&
                scope.modelConfigurationId == modelConfigurationId && scope.modelName == modelName) {
                "OpenAI provider state belongs to another provider, connection or model"
            }
        }
        val payload = checkpoint.payload as? Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState
            ?: error("OpenAI provider-state token estimation requires opaque provider state")
        return OpenAiProviderStateTokenEstimate.state(payload.state, ::imageTokens)
    }
}

/** Local estimate for replayable OpenAI Responses state when provider counting is unavailable. */
object OpenAiProviderStateTokenEstimate {
    const val ID: String = "openai-provider-state-v2"
    private const val IMAGE_DIMENSIONS_KEY = "image_dimensions_by_source"
    private val json = Json

    fun state(
        state: JsonObject,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int = AiRequestTokenEstimate::imageTokens,
    ): Int {
        val dimensionsBySource = imageDimensionsBySource(state)
        return checked(replayItems(state).sumOf { item ->
            itemTokens(item, imageTokens, dimensionsBySource).toLong()
        })
    }

    fun itemTokens(
        item: JsonObject,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int = AiRequestTokenEstimate::imageTokens,
        imageDimensionsBySource: Map<String, Conversation.Message.ImageDimensions> = emptyMap(),
    ): Int = checked(elementTokens(item, fieldName = null, imageTokens) { image ->
        image.imageSourceKey()?.let(imageDimensionsBySource::get)
    })

    /** Adds a local sidecar without modifying the provider-owned replay window itself. */
    fun attachImageDimensions(state: JsonObject, request: AiRuntimeRequest): JsonObject {
        require(IMAGE_DIMENSIONS_KEY !in state) { "OpenAI provider state already contains image dimensions" }
        val dimensionsBySource = requestImageDimensions(request)
        if (dimensionsBySource.isEmpty()) return state
        val retainedSources = replayItems(state).flatMap(::imageObjects)
            .mapNotNull { it.imageSourceKey() }
            .distinct()
        val sidecar = JsonObject(retainedSources.mapNotNull { source ->
            dimensionsBySource[source]?.let { dimensions ->
                sourceHash(source) to json.encodeToJsonElement(dimensions)
            }
        }.toMap())
        return if (sidecar.isEmpty()) state else JsonObject(state + (IMAGE_DIMENSIONS_KEY to sidecar))
    }

    fun requestImageDimensions(request: AiRuntimeRequest): Map<String, Conversation.Message.ImageDimensions> {
        val result = linkedMapOf<String, Conversation.Message.ImageDimensions>()
        fun add(source: String?, dimensions: Conversation.Message.ImageDimensions?) {
            if (source == null || dimensions == null) return
            val previous = result.putIfAbsent(source, dimensions)
            require(previous == null || previous == dimensions) {
                "The same OpenAI image source has conflicting pixel dimensions"
            }
        }
        request.messages.forEach { message ->
            message.content.forEach { item ->
                when (item) {
                    is Conversation.Message.ContentItem.ImageItem -> add(item.source.imageSourceKey(), item.imageDimensions)
                    is Conversation.Message.ContentItem.ToolResult -> item.result.forEach { data ->
                        when (data) {
                            is Conversation.Message.ContentItem.ToolResult.Data.Base64Data -> if (data.mediaType.type == "image") {
                                add("image_url:data:${data.mediaType.value};base64,${data.data}", data.imageDimensions)
                            }
                            is Conversation.Message.ContentItem.ToolResult.Data.UrlData -> Unit
                            is Conversation.Message.ContentItem.ToolResult.Data.ArtifactData -> Unit
                            is Conversation.Message.ContentItem.ToolResult.Data.Text -> Unit
                        }
                    }
                    is Conversation.Message.ContentItem.ContextCompactionResult -> {
                        val payload = item.payload as? Conversation.Message.ContentItem.ContextCompactionResult.Payload.OpaqueProviderState
                        payload?.state?.let(::imageDimensionsBySource)?.forEach { (source, dimensions) ->
                            add(source, dimensions)
                        }
                    }
                    else -> Unit
                }
            }
        }
        return result
    }

    private fun elementTokens(
        value: JsonElement,
        fieldName: String?,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int,
        imageDimensions: (JsonObject) -> Conversation.Message.ImageDimensions?,
    ): Long = when (value) {
        JsonNull -> 0L
        is JsonArray -> value.sumOf { elementTokens(it, fieldName = null, imageTokens, imageDimensions) }
        is JsonPrimitive -> primitiveTokens(value, fieldName)
        is JsonObject -> objectTokens(value, imageTokens, imageDimensions)
    }

    private fun objectTokens(
        value: JsonObject,
        imageTokens: (Conversation.Message.ImageDimensions?) -> Int,
        imageDimensions: (JsonObject) -> Conversation.Message.ImageDimensions?,
    ): Long = when (val type = value["type"]?.jsonPrimitive?.contentOrNull) {
        "compaction", "compaction_summary" -> compactionTokens(value.encryptedContent(type)).toLong()
        "reasoning" -> value["encrypted_content"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?.let { reasoningTokens(it).toLong() }
            ?: 0L
        "encrypted_content" -> encryptedFunctionOutputTokens(value.encryptedContent(type)).toLong()
        "input_image", "image", "computer_screenshot" -> {
            val detail = value["detail"]?.jsonPrimitive?.contentOrNull ?: "auto"
            if (detail != "auto") unavailable("Local OpenAI image estimation supports only detail=auto, got $detail")
            imageTokens(imageDimensions(value)).toLong()
        }
        "image_generation_call" -> {
            val generated = value["result"]?.jsonPrimitive?.contentOrNull
            val image = if (generated.isNullOrBlank()) 0L else imageTokens(null).toLong()
            image + value.entries.filterNot { it.key in METADATA_KEYS || it.key == "result" }
                .sumOf { (key, child) -> elementTokens(child, key, imageTokens, imageDimensions) }
        }
        "input_file" -> unavailable("Local OpenAI provider-state estimation does not support retained input files")
        "input_audio", "audio" -> unavailable("Local OpenAI provider-state estimation does not support retained audio")
        else -> value.entries.filterNot { it.key in METADATA_KEYS }
            .sumOf { (key, child) -> elementTokens(child, key, imageTokens, imageDimensions) }
    }

    private fun primitiveTokens(value: JsonPrimitive, fieldName: String?): Long {
        if (!value.isString) return AiRequestTokenEstimate.text(value.content).toLong()
        val content = value.content
        if (fieldName in BINARY_FIELDS || content.startsWith("data:", ignoreCase = true)) {
            unavailable("Unrecognized binary payload in retained OpenAI provider state: $fieldName")
        }
        return AiRequestTokenEstimate.text(content).toLong()
    }

    private fun imageDimensionsBySource(state: JsonObject): Map<String, Conversation.Message.ImageDimensions> {
        val sidecar = state[IMAGE_DIMENSIONS_KEY] as? JsonObject ?: return emptyMap()
        val sourcesByHash = replayItems(state).flatMap(::imageObjects)
            .mapNotNull { it.imageSourceKey() }
            .distinct()
            .groupBy(::sourceHash)
        require(sourcesByHash.values.none { it.size > 1 }) { "OpenAI image source hash collision" }
        require(sidecar.keys.all(sourcesByHash::containsKey)) {
            "OpenAI image dimension sidecar contains an unknown source"
        }
        return sidecar.map { (hash, encoded) ->
            sourcesByHash.getValue(hash).single() to
                json.decodeFromJsonElement<Conversation.Message.ImageDimensions>(encoded)
        }.toMap()
    }

    private fun replayItems(state: JsonObject): List<JsonObject> {
        val window = state["replay_window"] as? JsonArray
        val replayItem = state["replay_item"] as? JsonObject
        require((window != null) xor (replayItem != null)) {
            "OpenAI provider state must contain exactly one replay window or replay item"
        }
        val retained = state["retained_input"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        require(window == null || retained.isEmpty()) {
            "OpenAI replay window cannot contain separate retained input"
        }
        return window?.map { it.jsonObject } ?: listOf(requireNotNull(replayItem)) + retained
    }

    private fun imageObjects(value: JsonElement): List<JsonObject> = when (value) {
        is JsonArray -> value.flatMap(::imageObjects)
        is JsonObject -> when (value["type"]?.jsonPrimitive?.contentOrNull) {
            "input_image", "image", "computer_screenshot" -> listOf(value)
            "image_generation_call" -> if (value["result"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) emptyList() else listOf(value)
            else -> value.values.flatMap(::imageObjects)
        }
        else -> emptyList()
    }

    private fun Conversation.Message.ImageSource.imageSourceKey(): String = when (this) {
        is Conversation.Message.ImageSource.Base64ImageSource -> "image_url:data:$mediaType;base64,$data"
        is Conversation.Message.ImageSource.UrlImageSource -> "image_url:$url"
        is Conversation.Message.ImageSource.FileImageSource -> "file_id:$fileId"
    }

    private fun JsonObject.imageSourceKey(): String? = when {
        this["image_url"]?.jsonPrimitive?.contentOrNull != null ->
            "image_url:${this["image_url"]!!.jsonPrimitive.content}"
        this["file_id"]?.jsonPrimitive?.contentOrNull != null ->
            "file_id:${this["file_id"]!!.jsonPrimitive.content}"
        else -> null
    }

    private fun sourceHash(source: String): String = MessageDigest.getInstance("SHA-256")
        .digest(source.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun JsonObject.encryptedContent(type: String): String =
        get("encrypted_content")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: error("OpenAI $type item has no encrypted content")

    /*
     * These ciphertext ratios are empirical local scheduling heuristics, not OpenAI tokenizer semantics.
     * Provider counts remain authoritative whenever the route exposes them. Change [ID] before changing
     * the coefficients so stored calibrations cannot silently cross estimator revisions.
     */
    private fun reasoningTokens(encodedContent: String): Int {
        val decodedBytes = encodedContent.length.toLong() * 3 / 4
        return checked((decodedBytes - REASONING_ENVELOPE_BYTES).coerceAtLeast(0).let(::bytesToTokens))
    }

    private fun compactionTokens(encodedContent: String): Int =
        checked(ceilDiv(encodedContent.length.toLong(), COMPACTION_CIPHERTEXT_BYTES_PER_TOKEN))

    private fun encryptedFunctionOutputTokens(encodedContent: String): Int {
        val visibleBytes = ceilDiv(encodedContent.length.toLong() * 9, 16)
        return checked(bytesToTokens(visibleBytes))
    }

    private fun bytesToTokens(bytes: Long): Long = ceilDiv(bytes, BYTES_PER_TOKEN)

    private fun ceilDiv(value: Long, divisor: Long): Long =
        if (value == 0L) 0L else Math.addExact(value, divisor - 1) / divisor

    private fun unavailable(message: String): Nothing =
        throw AiRequestTokenEstimationUnavailableException(message)

    private fun checked(tokens: Long): Int {
        require(tokens in 0..Int.MAX_VALUE.toLong()) { "OpenAI provider state is too large to estimate" }
        return tokens.toInt()
    }

    private val METADATA_KEYS = setOf(
        "id", "type", "call_id", "status", "created_by", "caller", "annotations", "logprobs", "signature",
    )
    private val BINARY_FIELDS = setOf("encrypted_content", "file_data", "audio_url")
    private const val REASONING_ENVELOPE_BYTES = 650L
    private const val BYTES_PER_TOKEN = 4L
    private const val COMPACTION_CIPHERTEXT_BYTES_PER_TOKEN = 12L
}
