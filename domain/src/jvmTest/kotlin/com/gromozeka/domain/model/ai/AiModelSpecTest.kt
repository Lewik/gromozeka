package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.AiProvider
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AiModelSpecTest {
    @Test
    fun decodesModelSpecFromJson() {
        val spec = Json {
            ignoreUnknownKeys = true
            classDiscriminator = "type"
        }.decodeFromString<AiModelSpec>(
            """
            {
              "id": "gpt-5.5",
              "provider": "OPENAI",
              "capabilities": ["TEXT_GENERATION", "IMAGE_INPUT", "STRUCTURED_OUTPUT", "TOOL_CALLING"],
              "limits": {
                "textGeneration": {
                  "contextWindowTokens": 1050000,
                  "maxOutputTokens": 128000
                }
              },
              "reasoning": {
                "modes": ["ADAPTIVE"],
                "efforts": ["LOW", "MEDIUM", "HIGH"],
                "displays": ["SUMMARIZED", "OMITTED"]
              },
              "imageInputTokenization": {
                "type": "patches",
                "multiplierNumerator": 6,
                "multiplierDenominator": 5,
                "maxDimensionPixels": 6000,
                "resizingPatchBudget": 10000
              }
            }
            """.trimIndent()
        )

        assertEquals(
            setOf(AiModelCapability.TEXT_GENERATION, AiModelCapability.IMAGE_INPUT, AiModelCapability.STRUCTURED_OUTPUT, AiModelCapability.TOOL_CALLING),
            spec.capabilities
        )
        assertEquals(1_050_000, spec.contextWindowTokens)
        assertEquals(128_000, spec.maxOutputTokens)
        assertEquals(setOf(AiReasoningMode.ADAPTIVE), spec.reasoning?.modes)
        assertEquals(setOf(AiReasoningEffort.LOW, AiReasoningEffort.MEDIUM, AiReasoningEffort.HIGH), spec.reasoning?.efforts)
        assertEquals(setOf(AiReasoningDisplay.SUMMARIZED, AiReasoningDisplay.OMITTED), spec.reasoning?.displays)
        assertEquals(
            AiModelSpec.ImageInputTokenization.Patches(6, 5, maxDimensionPixels = 6000, resizingPatchBudget = 10_000),
            spec.imageInputTokenization,
        )
    }

    @Test
    fun rejectsMaxOutputTokensOutsideContextWindow() {
        assertFailsWith<IllegalArgumentException> {
            AiModelSpec(
                id = "broken-model",
                provider = AiProvider.OPENAI,
                capabilities = setOf(AiModelCapability.TEXT_GENERATION),
                limits = AiModelSpec.Limits(
                    textGeneration = AiModelSpec.Limits.TextGeneration(
                        contextWindowTokens = 100_000,
                        maxOutputTokens = 100_001,
                    )
                ),
            )
        }
    }

    @Test
    fun rejectsImageTokenizationWithoutImageCapability() {
        assertFailsWith<IllegalArgumentException> {
            AiModelSpec(
                id = "broken-model",
                provider = AiProvider.OPENAI,
                capabilities = setOf(AiModelCapability.TEXT_GENERATION),
                limits = AiModelSpec.Limits(AiModelSpec.Limits.TextGeneration(100_000)),
                imageInputTokenization = AiModelSpec.ImageInputTokenization.Tiles(85, 170),
            )
        }
    }

    @Test
    fun rejectsInputCapabilitiesWithoutTextGeneration() {
        assertFailsWith<IllegalArgumentException> {
            AiModelSpec(
                id = "broken-model",
                provider = AiProvider.OPENAI,
                capabilities = setOf(AiModelCapability.IMAGE_INPUT),
            )
        }
    }
}
