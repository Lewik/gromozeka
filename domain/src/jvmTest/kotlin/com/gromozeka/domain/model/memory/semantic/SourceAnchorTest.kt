package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SourceAnchorTest {
    @Test
    fun `quote uses exact UTF-16 offsets without changing the original`() {
        val source = source(" 📌 Atlas\u00A0uses PostgreSQL.\n")
        val anchor = Source.Anchor.forQuote(source, "Atlas\u00A0uses PostgreSQL.")
        assertEquals(4, anchor.startOffset)
        assertEquals(source.content.length - 1, anchor.endOffset)
        assertEquals("Atlas\u00A0uses PostgreSQL.", anchor.excerpt(source))
        assertFailsWith<IllegalArgumentException> { Source.Anchor.forQuote(source, "Atlas uses PostgreSQL.") }
    }

    @Test
    fun `an ambiguous overlapping quote requires offsets`() {
        val source = source("banana")
        assertFailsWith<IllegalArgumentException> { Source.Anchor.forQuote(source, "ana") }
        assertEquals("ana", Source.Anchor(source.id, 3, 6).excerpt(source))
    }

    @Test
    fun `range cannot cross a surrogate pair or a Source boundary`() {
        val source = source("📌 news")
        for ((start, end) in listOf(0 to 1, 1 to 2, 0 to 8, 2 to 3)) {
            assertFailsWith<IllegalArgumentException> { Source.Anchor(source.id, start, end).excerpt(source) }
        }
        assertFailsWith<IllegalArgumentException> { Source.Anchor(Source.Id("other"), 0, 2).excerpt(source) }
        assertEquals("📌", Source.Anchor(source.id, 0, 2).excerpt(source))
        assertFailsWith<IllegalArgumentException> { source("Broken\uD800") }
        assertFailsWith<IllegalArgumentException> { source("Broken\u0000") }
        assertFailsWith<IllegalArgumentException> { Entity.Id("entity:\uD800") }
    }

    private fun source(text: String) = Source(MemoryNamespace("project:test"), Source.Id("source:test"), text, null, null, 1)
}
