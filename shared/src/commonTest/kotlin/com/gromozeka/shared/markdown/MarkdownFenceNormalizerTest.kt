package com.gromozeka.shared.markdown

import kotlin.test.Test
import kotlin.test.assertEquals

class MarkdownFenceNormalizerTest {
    @Test
    fun `widens an outer fence around nested backtick fences`() {
        val source = """
            ```markdown
            # Guide
            ```kotlin
            val value = 1
            ```
            Still inside the Markdown document.
            ```
            After **bold** text.
        """.trimIndent()

        assertEquals(
            """
                ````markdown
                # Guide
                ```kotlin
                val value = 1
                ```
                Still inside the Markdown document.
                ````
                After **bold** text.
            """.trimIndent(),
            normalizeNestedMarkdownFences(source),
        )
    }

    @Test
    fun `leaves valid longer outer fences and ordinary Markdown unchanged`() {
        val validNested = """
            ````markdown
            ```kotlin
            val value = 1
            ```
            ````
        """.trimIndent()
        val ordinary = "Before\n\n```kotlin\nval value = 1\n```\n\nAfter"
        val ambiguousOrdinaryCode = "```text\n```kotlin\nliteral example\n```\nAfter\n```"

        assertEquals(validNested, normalizeNestedMarkdownFences(validNested))
        assertEquals(ordinary, normalizeNestedMarkdownFences(ordinary))
        assertEquals(ambiguousOrdinaryCode, normalizeNestedMarkdownFences(ambiguousOrdinaryCode))
    }

    @Test
    fun `does not guess when a nested fence or outer fence is incomplete`() {
        val incompleteNested = """
            ```markdown
            ```kotlin
            val value = 1
            ```
        """.trimIndent()
        val incompleteOuter = """
            ```markdown
            ```kotlin
            val value = 1
        """.trimIndent()

        assertEquals(incompleteNested, normalizeNestedMarkdownFences(incompleteNested))
        assertEquals(incompleteOuter, normalizeNestedMarkdownFences(incompleteOuter))
    }

    @Test
    fun `outer delimiter is longer than a longer nested closing fence`() {
        val source = "```markdown\n```kotlin\nval value = 1\n````\n```"
        val expected = "`````markdown\n```kotlin\nval value = 1\n````\n`````"

        assertEquals(expected, normalizeNestedMarkdownFences(source))
    }

    @Test
    fun `short bare fence inside a longer nested fence does not close it`() {
        val source = "```markdown\n````kotlin\n```\n````\n```\nAfter"
        val expected = "`````markdown\n````kotlin\n```\n````\n`````\nAfter"

        assertEquals(expected, normalizeNestedMarkdownFences(source))
    }

    @Test
    fun `info fence inside an active nested fence remains literal content`() {
        val source = "```markdown\n````kotlin\n```json\n````\n```\nAfter"
        val expected = "`````markdown\n````kotlin\n```json\n````\n`````\nAfter"

        assertEquals(expected, normalizeNestedMarkdownFences(source))
    }

    @Test
    fun `preserves CRLF and a trailing newline while widening delimiters`() {
        val source = "```markdown\r\n```kotlin\r\nval value = 1\r\n```\r\n```\r\n"
        val expected = "````markdown\r\n```kotlin\r\nval value = 1\r\n```\r\n````\r\n"

        assertEquals(expected, normalizeNestedMarkdownFences(source))
    }

    @Test
    fun `repairs multiple malformed containers without changing their inner fences`() {
        val source = """
            ```gromozeka-copy language="markdown"
            ```bash
            echo first
            ```
            ```

            Between.

            ```md
            ```json
            {"ok":true}
            ```
            ```
        """.trimIndent()

        val normalized = normalizeNestedMarkdownFences(source)

        assertEquals(2, Regex("(?m)^````(?:gromozeka-copy|md)").findAll(normalized).count())
        assertEquals(4, Regex("(?m)^```(?:bash|json)?$").findAll(normalized).count())
    }
}
