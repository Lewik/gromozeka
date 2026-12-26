package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.AiProvider
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Static knowledge about a provider model.
 *
 * A model spec describes the capabilities, safe limits and explicit request rules
 * of a provider model route. Copy and adjust it for an exact gateway model ID;
 * model names do not select request behavior. [AiModelConfiguration] decides how
 * that route is connected and tuned.
 */
@Serializable
data class AiModelSpec(
    val id: String,
    val provider: AiProvider,
    val capabilities: Set<AiModelCapability>,
    val limits: Limits = Limits(),
    val reasoning: AiReasoningCapabilities? = null,
    val behavior: AiModelBehavior = AiModelBehavior(),
    /** Null uses the portable generic image estimate; a value selects documented rules for this exact route. */
    val imageInputTokenization: ImageInputTokenization? = null,
) {
    init {
        require(id.isNotBlank()) { "AI model id must not be blank" }
        require(capabilities.isNotEmpty()) { "AI model capabilities must not be empty" }
        require((AiModelCapability.TEXT_GENERATION in capabilities) == (limits.textGeneration != null)) {
            "AI text generation capability requires text generation limits and vice versa"
        }
        require((AiModelCapability.EMBEDDINGS in capabilities) == (limits.embeddings != null)) {
            "AI embeddings capability requires embedding limits and vice versa"
        }
        require(reasoning == null || AiModelCapability.TEXT_GENERATION in capabilities) {
            "AI reasoning capabilities are valid only for text generation models"
        }
        require(behavior == AiModelBehavior() || AiModelCapability.TEXT_GENERATION in capabilities) {
            "AI model request behavior is valid only for text generation models"
        }
        require(behavior.defaultReasoningMode == null || reasoning?.modes.isNullOrEmpty() ||
            behavior.defaultReasoningMode in reasoning.modes) {
            "Default reasoning mode must be supported by the model spec"
        }
        require(behavior.minimumToolReasoningEffort == null || reasoning?.efforts.isNullOrEmpty() ||
            reasoning.efforts.any { it >= behavior.minimumToolReasoningEffort }) {
            "Minimum tool reasoning effort must be reachable by the model spec"
        }
        require(
            capabilities.intersect(AiModelCapability.INPUT_CAPABILITIES).isEmpty() ||
                AiModelCapability.TEXT_GENERATION in capabilities
        ) {
            "AI model input capabilities are valid only for text generation models"
        }
        require(imageInputTokenization == null || AiModelCapability.IMAGE_INPUT in capabilities) {
            "AI image tokenization requires image input capability"
        }
    }

    val contextWindowTokens: Int?
        get() = limits.textGeneration?.contextWindowTokens

    val maxOutputTokens: Int?
        get() = limits.textGeneration?.maxOutputTokens

    /** Parameters for the model's documented `detail: auto` image input token calculation. */
    @Serializable
    @JsonClassDiscriminator("type")
    sealed class ImageInputTokenization {
        abstract val identity: String

        @Serializable
        @SerialName("tiles")
        data class Tiles(
            val baseTokens: Int,
            val tokensPerTile: Int,
            val tileSizePixels: Int = 512,
            val maxDimensionPixels: Int = 2048,
            val shortSidePixels: Int = 768,
        ) : ImageInputTokenization() {
            init {
                require(baseTokens > 0) { "Image base tokens must be positive" }
                require(tokensPerTile > 0) { "Image tile tokens must be positive" }
                require(tileSizePixels > 0 && maxDimensionPixels > 0 && shortSidePixels > 0) {
                    "Image tile dimensions must be positive"
                }
                require(shortSidePixels <= maxDimensionPixels) {
                    "Image short-side limit must not exceed the maximum dimension"
                }
            }

            override val identity: String
                get() = "tiles:$baseTokens:$tokensPerTile:$tileSizePixels:$maxDimensionPixels:$shortSidePixels"
        }

        @Serializable
        @SerialName("patches")
        data class Patches(
            val multiplierNumerator: Int,
            val multiplierDenominator: Int,
            val patchSizePixels: Int = 32,
            val maxDimensionPixels: Int? = null,
            val resizingPatchBudget: Int? = null,
            val maximumAcceptedPatches: Int = 30_000,
        ) : ImageInputTokenization() {
            init {
                require(multiplierNumerator > 0 && multiplierDenominator > 0) {
                    "Image patch token multiplier must be positive"
                }
                require(patchSizePixels > 0) { "Image patch size must be positive" }
                require(maxDimensionPixels == null || maxDimensionPixels > 0) {
                    "Image maximum dimension must be positive"
                }
                require(resizingPatchBudget == null || resizingPatchBudget > 0) {
                    "Image resizing patch budget must be positive"
                }
                require(maximumAcceptedPatches > 0) { "Image accepted patch limit must be positive" }
                require(resizingPatchBudget == null || resizingPatchBudget <= maximumAcceptedPatches) {
                    "Image resizing patch budget must not exceed the accepted patch limit"
                }
            }

            override val identity: String
                get() = "patches:$multiplierNumerator:$multiplierDenominator:$patchSizePixels:" +
                    "${maxDimensionPixels ?: "none"}:${resizingPatchBudget ?: "none"}:$maximumAcceptedPatches"
        }
    }

    @Serializable
    data class Limits(
        val textGeneration: TextGeneration? = null,
        val embeddings: Embeddings? = null,
    ) {
        @Serializable
        data class TextGeneration(
            val contextWindowTokens: Int,
            val maxOutputTokens: Int? = null,
        ) {
            init {
                require(contextWindowTokens > 0) { "AI model context window must be positive" }
                require(maxOutputTokens == null || maxOutputTokens in 1..contextWindowTokens) {
                    "AI model max output tokens must be inside context window"
                }

            }
        }

        @Serializable
        data class Embeddings(
            /**
             * Output dimensions returned when the request does not override them.
             */
            val dimensions: Int? = null,
            val maxInputTokens: Int? = null,
        ) {
            init {
                require(dimensions == null || dimensions > 0) { "AI embedding dimensions must be positive" }
                require(maxInputTokens == null || maxInputTokens > 0) { "AI embedding max input tokens must be positive" }
            }
        }
    }


}

@Serializable
enum class AiModelCapability {
    TEXT_GENERATION,
    IMAGE_INPUT,
    DOCUMENT_INPUT,
    STRUCTURED_OUTPUT,
    TOOL_CALLING,
    SPEECH_TO_TEXT,
    REALTIME_TRANSCRIPTION,
    LIVE_VOICE,
    SPEAKER_DIARIZATION,
    TEXT_TO_SPEECH,
    EMBEDDINGS,

    ;

    companion object {
        val INPUT_CAPABILITIES = setOf(IMAGE_INPUT, DOCUMENT_INPUT)
    }
}
