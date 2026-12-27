package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.jvm.JvmInline
import kotlin.time.Instant
import kotlinx.serialization.Serializable

/** One immutable text supplied as evidence. Its locator is not fetched or verified. */
@Serializable
data class Source(
    val namespace: MemoryNamespace,
    val id: Id,
    val content: String,
    val locator: Locator?,
    val observedAt: Instant?,
    val createdInRevision: Long,
) {
    init {
        require(namespace.value.isNotBlank() && createdInRevision > 0) { "Invalid Source publication" }
        content.requireMemoryText("Source content", MAX_CONTENT_LENGTH)
    }

    fun metadata(): Metadata = Metadata(namespace, id, locator, observedAt, createdInRevision)

    /** Source identity and provenance without loading the original text. */
    data class Metadata(
        val namespace: MemoryNamespace,
        val id: Id,
        val locator: Locator?,
        val observedAt: Instant?,
        val createdInRevision: Long,
    )

    @Serializable
    @JvmInline
    value class Id(val value: String) {
        init { value.requireMemoryRecordId("Source ID") }
    }

    @Serializable
    data class Locator(val kind: String, val externalId: String) {
        init {
            kind.requireMemoryText("Source locator kind", MAX_KIND_LENGTH)
            externalId.requireMemoryText("Source locator external ID", MAX_EXTERNAL_ID_LENGTH)
        }

        companion object {
            const val MAX_KIND_LENGTH = 64
            const val MAX_EXTERNAL_ID_LENGTH = 2048
        }
    }

    /** Nonempty half-open range of UTF-16 code units in the original Source. */
    @Serializable
    data class Anchor(val sourceId: Id, val startOffset: Int, val endOffset: Int) {
        init {
            require(startOffset >= 0 && endOffset > startOffset) { "Invalid Source anchor range" }
            require(endOffset - startOffset <= MAX_QUOTE_LENGTH) { "Source quote is too long" }
        }

        fun excerpt(source: Source): String {
            require(source.id == sourceId) { "Anchor belongs to a different Source" }
            val text = source.content
            require(endOffset <= text.length) { "Anchor exceeds Source content" }
            require(!text[startOffset].isLowSurrogate() && (endOffset == text.length || !text[endOffset].isLowSurrogate())) {
                "Anchor must not split a UTF-16 surrogate pair"
            }
            return text.substring(startOffset, endOffset).also {
                require(it.isNotBlank()) { "Source quote must not be blank" }
            }
        }

        companion object {
            const val MAX_QUOTE_LENGTH = 4096

            fun forQuote(source: Source, quote: String): Anchor {
                quote.requireMemoryText("Source quote", MAX_QUOTE_LENGTH)
                val start = source.content.indexOf(quote)
                require(start >= 0) { "Quote is not an exact excerpt of the Source" }
                require(source.content.indexOf(quote, start + 1) < 0) {
                    "Quote occurs more than once in the Source; specify start_offset and end_offset"
                }
                return Anchor(source.id, start, start + quote.length)
            }
        }
    }

    companion object {
        const val MAX_CONTENT_LENGTH = 65_536
    }
}
