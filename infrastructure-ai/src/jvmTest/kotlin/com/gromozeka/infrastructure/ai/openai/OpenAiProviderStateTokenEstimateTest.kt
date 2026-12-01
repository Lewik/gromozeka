package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiImageInputTokenEstimate
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiRequestTokenEstimationUnavailableException
import com.gromozeka.domain.model.ai.AiRuntimeRequest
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
import kotlin.time.Instant

class OpenAiProviderStateTokenEstimateTest {
    @Test
    fun `retained images use persisted dimensions instead of base64 length`() {
        fun estimate(encoded: String): Int {
            val sources = List(4) { "data:image/png;base64,$encoded" }
            val state = replayWindow(imageMessage(sources.map(::image)))
            val withDimensions = OpenAiProviderStateTokenEstimate.attachImageDimensions(
                state,
                request(sources.map { source -> imageItem(source, 1024, 1024) }),
            )
            return OpenAiProviderStateTokenEstimate.state(withDimensions, ::imageTokens)
        }

        val small = estimate("a".repeat(16))
        val large = estimate("a".repeat(1_000_000))

        assertEquals(small, large)
        assertTrue(small in 4 * 25_501..4 * 25_501 + 100)
    }

    @Test
    fun `missing dimensions or model policy makes retained image estimation unavailable`() {
        val state = replayWindow(imageMessage(listOf(image("https://example.test/image.png"))))
        assertFailsWith<AiRequestTokenEstimationUnavailableException> {
            OpenAiProviderStateTokenEstimate.state(state, ::imageTokens)
        }
        val withDimensions = OpenAiProviderStateTokenEstimate.attachImageDimensions(
            state,
            request(listOf(Conversation.Message.ContentItem.ImageItem(
                source = Conversation.Message.ImageSource.UrlImageSource("https://example.test/image.png"),
                imageDimensions = Conversation.Message.ImageDimensions(640, 480),
            ))),
        )
        assertFailsWith<AiRequestTokenEstimationUnavailableException> {
            OpenAiProviderStateTokenEstimate.state(withDimensions)
        }
    }

    @Test
    fun `legacy fallback keeps distinct encrypted payload estimates while measured accounting excludes them`() {
        val encoded = "a".repeat(4_000)

        val reasoning = OpenAiProviderStateTokenEstimate.itemTokens(encrypted("reasoning", encoded))
        val compaction = OpenAiProviderStateTokenEstimate.itemTokens(encrypted("compaction", encoded))
        val legacyCompaction = OpenAiProviderStateTokenEstimate.itemTokens(encrypted("compaction_summary", encoded))

        assertEquals(588, reasoning)
        assertEquals(334, compaction)
        assertEquals(compaction, legacyCompaction)
        for (type in listOf("reasoning", "compaction", "compaction_summary", "encrypted_content")) {
            assertEquals(0, OpenAiProviderStateTokenEstimate.itemTokens(
                encrypted(type, encoded),
                opaqueCiphertextPolicy = OpenAiProviderStateTokenEstimate.OpaqueCiphertextPolicy.EXCLUDE,
            ))
        }
        assertEquals(0, OpenAiProviderStateTokenEstimate.itemTokens(buildJsonObject {
            put("type", "reasoning")
            put("summary", JsonArray(emptyList()))
        }))
    }

    @Test
    fun `provider-state measurement overrides ciphertext and image heuristics`() {
        val state = replayWindow(imageMessage(listOf(image("https://example.test/image.png"))))
        val measured = OpenAiProviderStateTokenEstimate.attachInputTokenMeasurement(
            state,
            321,
            OpenAiProviderStateTokenEstimate.MeasurementPrecision.PROVIDER_COUNT,
        )

        assertEquals(321, OpenAiProviderStateTokenEstimate.state(measured))
        assertFailsWith<IllegalArgumentException> {
            OpenAiProviderStateTokenEstimate.attachInputTokenMeasurement(
                measured,
                123,
                OpenAiProviderStateTokenEstimate.MeasurementPrecision.USAGE_UPPER_BOUND,
            )
        }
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

    private fun imageItem(
        dataUrl: String,
        width: Int,
        height: Int,
    ): Conversation.Message.ContentItem.ImageItem {
        val prefix = "data:image/png;base64,"
        require(dataUrl.startsWith(prefix))
        return Conversation.Message.ContentItem.ImageItem(
            source = Conversation.Message.ImageSource.Base64ImageSource(dataUrl.removePrefix(prefix), "image/png"),
            imageDimensions = Conversation.Message.ImageDimensions(width, height),
        )
    }

    private fun request(content: List<Conversation.Message.ContentItem>) = AiRuntimeRequest(
        systemPrompts = emptyList(),
        messages = listOf(Conversation.Message(
            id = Conversation.Message.Id("images"),
            conversationId = Conversation.Id("conversation"),
            role = Conversation.Message.Role.USER,
            content = content,
            createdAt = Instant.fromEpochMilliseconds(0),
        )),
    )

    private fun encrypted(type: String, content: String): JsonObject = buildJsonObject {
        put("type", type)
        put("id", "$type-id")
        put("encrypted_content", content)
    }

    private fun imageTokens(dimensions: Conversation.Message.ImageDimensions?): Int =
        AiImageInputTokenEstimate.tokens(IMAGE_POLICY, dimensions)

    private companion object {
        val IMAGE_POLICY = AiModelSpec.ImageInputTokenization.Tiles(2_833, 5_667)
    }
}
