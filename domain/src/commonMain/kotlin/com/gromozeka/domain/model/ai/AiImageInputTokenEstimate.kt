package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.Conversation
import kotlin.math.floor
import kotlin.math.min

/** Local estimate for one image sent with the adapters' fixed `detail: auto`. */
object AiImageInputTokenEstimate {
    const val FALLBACK_ID: String = "generic-patches-v1:3/2:32:2048:4096:1024x1024"
    fun tokens(
        tokenization: AiModelSpec.ImageInputTokenization?,
        dimensions: Conversation.Message.ImageDimensions?,
    ): Int {
        val policy = tokenization ?: FALLBACK_POLICY
        val size = dimensions ?: FALLBACK_DIMENSIONS
        return when (policy) {
            is AiModelSpec.ImageInputTokenization.Tiles -> tileTokens(policy, size)
            is AiModelSpec.ImageInputTokenization.Patches -> patchTokens(policy, size)
        }
    }

    private fun tileTokens(
        policy: AiModelSpec.ImageInputTokenization.Tiles,
        dimensions: Conversation.Message.ImageDimensions,
    ): Int {
        var scale = min(1.0, policy.maxDimensionPixels.toDouble() /
            maxOf(dimensions.pixelWidth, dimensions.pixelHeight).toDouble())
        val fittedShortSide = min(dimensions.pixelWidth * scale, dimensions.pixelHeight * scale)
        if (fittedShortSide > policy.shortSidePixels) {
            scale *= policy.shortSidePixels / fittedShortSide
        }
        val width = floor(dimensions.pixelWidth * scale).toLong().coerceAtLeast(1)
        val height = floor(dimensions.pixelHeight * scale).toLong().coerceAtLeast(1)
        val tiles = checkedMultiply(
            ceilDiv(width, policy.tileSizePixels.toLong()),
            ceilDiv(height, policy.tileSizePixels.toLong()),
        )
        return checkedTokens(policy.baseTokens.toLong() + checkedMultiply(tiles, policy.tokensPerTile.toLong()))
    }

    private fun patchTokens(
        policy: AiModelSpec.ImageInputTokenization.Patches,
        dimensions: Conversation.Message.ImageDimensions,
    ): Int {
        val scale = policy.maxDimensionPixels?.let { maximum ->
            min(1.0, maximum.toDouble() / maxOf(dimensions.pixelWidth, dimensions.pixelHeight).toDouble())
        } ?: 1.0
        val width = floor(dimensions.pixelWidth * scale).toLong().coerceAtLeast(1)
        val height = floor(dimensions.pixelHeight * scale).toLong().coerceAtLeast(1)
        val rawPatches = checkedMultiply(
            ceilDiv(width, policy.patchSizePixels.toLong()),
            ceilDiv(height, policy.patchSizePixels.toLong()),
        )
        // The provider's aspect-ratio adjustment can finish below the resizing budget. Using the
        // documented budget itself is a conservative local bound and cannot undercount that image.
        val billablePatches = policy.resizingPatchBudget?.toLong()?.takeIf { rawPatches > it } ?: rawPatches
        if (billablePatches > policy.maximumAcceptedPatches.toLong()) {
            unavailable("Image requires $billablePatches patches, above the model limit ${policy.maximumAcceptedPatches}")
        }
        return checkedTokens(ceilDiv(
            checkedMultiply(billablePatches, policy.multiplierNumerator.toLong()),
            policy.multiplierDenominator.toLong(),
        ))
    }

    private fun checkedMultiply(left: Long, right: Long): Long {
        if (left != 0L && right > Long.MAX_VALUE / left) unavailable("Image token estimate exceeds supported size")
        return left * right
    }

    private fun ceilDiv(value: Long, divisor: Long): Long =
        if (value == 0L) 0L else (value - 1) / divisor + 1

    private fun checkedTokens(tokens: Long): Int {
        if (tokens !in 0..Int.MAX_VALUE.toLong()) unavailable("Image token estimate exceeds supported size")
        return tokens.toInt()
    }

    // A standard-resolution visual estimate for routes without documented local rules. New image
    // ingestion normally provides real dimensions; 1024x1024 is only a transient legacy/remote fallback.
    private val FALLBACK_POLICY = AiModelSpec.ImageInputTokenization.Patches(
        multiplierNumerator = 3,
        multiplierDenominator = 2,
        maxDimensionPixels = 2048,
        resizingPatchBudget = 4096,
    )
    private val FALLBACK_DIMENSIONS = Conversation.Message.ImageDimensions(1024, 1024)

    private fun unavailable(message: String): Nothing =
        throw AiRequestTokenEstimationUnavailableException(message)
}
