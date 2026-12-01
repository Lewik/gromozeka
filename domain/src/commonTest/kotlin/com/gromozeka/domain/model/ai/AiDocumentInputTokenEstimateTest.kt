package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.Conversation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AiDocumentInputTokenEstimateTest {
    @Test
    fun `PDF estimate uses decoded bytes and a minimum standard page`() {
        val short = Conversation.Message.DocumentSource.Base64DocumentSource(
            data = "AQID",
            mediaType = "application/pdf",
            fileName = "report.pdf",
        )

        assertEquals(4_500, AiDocumentInputTokenEstimate.tokens(short))
        assertEquals(9_000, AiDocumentInputTokenEstimate.tokens("application/pdf", 50L * 1024 + 1))
    }

    @Test
    fun `text and generic documents estimate decoded content rather than Base64 characters`() {
        val text = Conversation.Message.DocumentSource.Base64DocumentSource(
            data = "SGVsbG8=",
            mediaType = "text/plain",
            fileName = "note.txt",
        )

        assertEquals(2, AiDocumentInputTokenEstimate.tokens(text))
        assertEquals(10, AiDocumentInputTokenEstimate.tokens("application/octet-stream", 120))
        assertEquals(4_500, AiDocumentInputTokenEstimate.dataUrlTokens("data:application/pdf;base64,AQID"))
    }

    @Test
    fun `invalid Base64 fails explicitly`() {
        for (invalid in listOf("abc", "ab=c", "!!!!")) {
            assertFailsWith<IllegalArgumentException> {
                AiDocumentInputTokenEstimate.decodedBase64Bytes(invalid)
            }
        }
    }
}
