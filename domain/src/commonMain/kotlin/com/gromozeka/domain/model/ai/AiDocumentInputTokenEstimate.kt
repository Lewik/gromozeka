package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.Conversation

/** Portable media estimate for document inputs when the provider has no preflight token counter. */
object AiDocumentInputTokenEstimate {
    const val ID: String = "document-media-v1:pdf-50k-4500:text-4:unknown-16k"

    fun tokens(source: Conversation.Message.DocumentSource): Int = when (source) {
        is Conversation.Message.DocumentSource.Base64DocumentSource ->
            tokens(source.mediaType, decodedBase64Bytes(source.data))
    }

    fun tokens(mediaType: String, sizeBytes: Long?): Int {
        val bytes = sizeBytes ?: UNKNOWN_DOCUMENT_BYTES
        require(bytes >= 0) { "Document byte size must not be negative" }
        val normalized = mediaType.substringBefore(';').trim().lowercase()
        val estimate = when {
            normalized == "application/pdf" -> {
                val pages = ceilDiv(bytes.coerceAtLeast(1), PDF_BYTES_PER_PAGE)
                checkedMultiply(pages, PDF_TOKENS_PER_PAGE)
            }
            normalized.startsWith("text/") || normalized in TEXT_LIKE_MEDIA_TYPES ->
                ceilDiv(bytes, TEXT_BYTES_PER_TOKEN)
            else -> ceilDiv(bytes, GENERIC_DOCUMENT_BYTES_PER_TOKEN)
        }
        return checkedTokens(estimate)
    }

    fun inferMediaType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "pdf" -> "application/pdf"
        "txt", "md", "csv", "tsv", "json", "xml", "yaml", "yml" -> "text/plain"
        else -> "application/octet-stream"
    }

    fun dataUrlTokens(dataUrl: String): Int {
        require(dataUrl.startsWith("data:", ignoreCase = true)) { "Document payload is not a data URL" }
        val comma = dataUrl.indexOf(',')
        require(comma > 5) { "Document data URL has no metadata" }
        val metadata = dataUrl.substring(5, comma).split(';')
        require(metadata.size >= 2 && metadata.last().equals("base64", ignoreCase = true)) {
            "Document data URL must contain Base64 data"
        }
        return tokens(metadata.first(), decodedBase64Bytes(dataUrl.substring(comma + 1)))
    }

    fun decodedBase64Bytes(encoded: String): Long {
        require(encoded.length % 4 == 0) { "Base64 document length must be divisible by four" }
        var padding = 0
        if (encoded.endsWith("==")) padding = 2
        else if (encoded.endsWith('=')) padding = 1
        encoded.forEachIndexed { index, character ->
            val payload = character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9' ||
                character == '+' || character == '/'
            require(payload || (character == '=' && index >= encoded.length - padding)) {
                "Document contains invalid Base64 data"
            }
        }
        return encoded.length.toLong() / 4 * 3 - padding
    }

    private fun ceilDiv(value: Long, divisor: Long): Long =
        if (value == 0L) 0L else (value - 1) / divisor + 1

    private fun checkedMultiply(left: Long, right: Long): Long {
        require(left == 0L || right <= Long.MAX_VALUE / left) { "Document token estimate is too large" }
        return left * right
    }

    private fun checkedTokens(tokens: Long): Int {
        require(tokens in 0..Int.MAX_VALUE.toLong()) { "Document token estimate is too large" }
        return tokens.toInt()
    }

    private val TEXT_LIKE_MEDIA_TYPES = setOf(
        "application/json",
        "application/javascript",
        "application/typescript",
        "application/xml",
        "application/yaml",
    )
    private const val TEXT_BYTES_PER_TOKEN = 4L
    private const val GENERIC_DOCUMENT_BYTES_PER_TOKEN = 12L
    // Providers render PDF text and page images. Without durable page metadata, 50 KiB/page and
    // 4,500 tokens/page approximate the documented 1,500-3,000 text plus up to 1,568 visual tokens.
    private const val PDF_BYTES_PER_PAGE = 50L * 1024
    private const val PDF_TOKENS_PER_PAGE = 4_500L
    private const val UNKNOWN_DOCUMENT_BYTES = 16L * 1024
}
