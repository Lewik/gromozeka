package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.ai.AiRequestTokenEstimate
import com.gromozeka.domain.model.ai.AiRequestTokenEstimationUnavailableException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OpenAiProviderStateTokenEstimateTest {
    @Test
    fun `retained image estimates do not depend on base64 length`() {
        val small = OpenAiProviderStateTokenEstimate.state(replayWindow(imageMessage(
            List(4) { image("data:image/png;base64,${"a".repeat(16)}") },
        )))
        val large = OpenAiProviderStateTokenEstimate.state(replayWindow(imageMessage(
            List(4) { image("data:image/png;base64,${"a".repeat(1_000_000)}") },
        )))

        assertEquals(small, large)
        assertTrue(small in 4 * AiRequestTokenEstimate.IMAGE_INPUT_TOKENS..4 * AiRequestTokenEstimate.IMAGE_INPUT_TOKENS + 100)
    }

    @Test
    fun `retained image source representation does not change its modality estimate`() {
        val dataUrl = OpenAiProviderStateTokenEstimate.itemTokens(imageMessage(listOf(
            image("data:image/png;base64,AAAA"),
        )))
        val remoteUrl = OpenAiProviderStateTokenEstimate.itemTokens(imageMessage(listOf(
            image("https://example.test/image.png"),
        )))
        val fileId = OpenAiProviderStateTokenEstimate.itemTokens(imageMessage(listOf(
            buildJsonObject {
                put("type", "input_image")
                put("file_id", "file-1")
                put("detail", "auto")
            },
        )))

        assertEquals(dataUrl, remoteUrl)
        assertEquals(dataUrl, fileId)
    }

    @Test
    fun `reasoning and compaction use distinct encrypted payload estimates`() {
        val encoded = "a".repeat(4_000)

        val reasoning = OpenAiProviderStateTokenEstimate.itemTokens(encrypted("reasoning", encoded))
        val compaction = OpenAiProviderStateTokenEstimate.itemTokens(encrypted("compaction", encoded))
        val legacyCompaction = OpenAiProviderStateTokenEstimate.itemTokens(encrypted("compaction_summary", encoded))

        assertEquals(588, reasoning)
        assertEquals(334, compaction)
        assertEquals(compaction, legacyCompaction)
        assertEquals(0, OpenAiProviderStateTokenEstimate.itemTokens(buildJsonObject {
            put("type", "reasoning")
            put("summary", JsonArray(emptyList()))
        }))
    }

    @Test
    fun `subscription replay item includes retained input`() {
        val state = buildJsonObject {
            put("replay_item", encrypted("compaction", "a".repeat(120)))
            put("retained_input", JsonArray(listOf(imageMessage(listOf(image("https://example.test/image.png"))))))
        }

        assertTrue(OpenAiProviderStateTokenEstimate.state(state) >= AiRequestTokenEstimate.IMAGE_INPUT_TOKENS + 10)
    }

    @Test
    fun `unsupported retained files fail instead of counting encoded bytes as text`() {
        val file = buildJsonObject {
            put("type", "input_file")
            put("file_data", "a".repeat(1_000_000))
        }

        assertFailsWith<AiRequestTokenEstimationUnavailableException> {
            OpenAiProviderStateTokenEstimate.itemTokens(file)
        }
    }

    private fun replayWindow(retained: JsonObject): JsonObject = buildJsonObject {
        put("replay_window", JsonArray(listOf(retained, encrypted("compaction", "a".repeat(120)))))
    }

    private fun imageMessage(images: List<JsonObject>): JsonObject = buildJsonObject {
        put("type", "message")
        put("role", "user")
        put("status", "completed")
        put("content", buildJsonArray {
            add(buildJsonObject {
                put("type", "input_text")
                put("text", "Describe the retained images")
            })
            images.forEach(::add)
        })
    }

    private fun image(url: String): JsonObject = buildJsonObject {
        put("type", "input_image")
        put("image_url", url)
        put("detail", "auto")
    }

    private fun encrypted(type: String, content: String): JsonObject = buildJsonObject {
        put("type", type)
        put("id", "$type-id")
        put("encrypted_content", content)
    }
}
