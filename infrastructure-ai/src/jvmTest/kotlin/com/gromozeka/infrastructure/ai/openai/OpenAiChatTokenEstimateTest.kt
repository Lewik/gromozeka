package com.gromozeka.infrastructure.ai.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpenAiChatTokenEstimateTest {
    @Test
    fun `Chat files estimate decoded PDF media instead of Base64 text`() {
        fun estimate(data: String): Int = OpenAiChatTokenEstimate.input(body(
            """{"type":"file","file":{"filename":"report.pdf","file_data":"data:application/pdf;base64,$data"}}""",
        ))

        val small = estimate("AQID")
        val large = estimate("A".repeat(1_000_000))

        assertTrue(small in 4_500..4_600)
        assertTrue(large in 67_500..67_600)
    }

    @Test
    fun `Chat images without dimensions or route policy use the portable fallback`() {
        val request = body(
            """{"type":"image_url","image_url":{"url":"https://example.test/image.png","detail":"auto"}}""",
        )
        val baseline = OpenAiChatTokenEstimate.input(request, imageTokens = { 0 })

        assertEquals(baseline + 1_536, OpenAiChatTokenEstimate.input(request))
    }

    private fun body(content: String): JsonObject = JsonObject(mapOf(
        "messages" to JsonArray(listOf(Json.parseToJsonElement(
            """{"role":"user","content":[$content]}""",
        ))),
    ))
}
