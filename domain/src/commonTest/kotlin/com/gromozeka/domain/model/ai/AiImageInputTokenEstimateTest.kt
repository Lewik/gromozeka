package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.Conversation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AiImageInputTokenEstimateTest {
    @Test
    fun `tile policies use model-specific base and resized tile costs`() {
        val gpt4oMini = AiModelSpec.ImageInputTokenization.Tiles(
            baseTokens = 2_833,
            tokensPerTile = 5_667,
        )

        assertEquals(25_501, estimate(gpt4oMini, 1024, 1024))
        assertEquals(48_169, estimate(gpt4oMini, 2048, 768))
    }

    @Test
    fun `patch policies apply multiplier and conservative resizing budget`() {
        val unlimited = AiModelSpec.ImageInputTokenization.Patches(
            multiplierNumerator = 6,
            multiplierDenominator = 5,
            maxDimensionPixels = 65_535,
        )
        val high = unlimited.copy(maxDimensionPixels = 2048, resizingPatchBudget = 2_500)

        assertEquals(1_229, estimate(unlimited, 1024, 1024))
        assertEquals(3_000, estimate(high, 2048, 2048))
        assertFailsWith<AiRequestTokenEstimationUnavailableException> {
            estimate(unlimited, 6000, 6000)
        }
    }

    @Test
    fun `missing policy or dimensions makes local estimation unavailable`() {
        val policy = AiModelSpec.ImageInputTokenization.Tiles(85, 170)

        assertFailsWith<AiRequestTokenEstimationUnavailableException> {
            AiImageInputTokenEstimate.tokens(null, dimensions(1, 1))
        }
        assertFailsWith<AiRequestTokenEstimationUnavailableException> {
            AiImageInputTokenEstimate.tokens(policy, null)
        }
    }

    private fun estimate(policy: AiModelSpec.ImageInputTokenization, width: Int, height: Int): Int =
        AiImageInputTokenEstimate.tokens(policy, dimensions(width, height))

    private fun dimensions(width: Int, height: Int) = Conversation.Message.ImageDimensions(width, height)
}
