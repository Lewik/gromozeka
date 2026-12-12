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
        val normalized = normalizeNestedMarkdownFences(source)
        assertEquals(normalized, normalizeNestedMarkdownFences(normalized))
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
        val validQuoted = "> ````markdown\n> ```kotlin\n> x\n> ```\n> ````\n"
        val validListed = "- ````markdown\n  ```kotlin\n  x\n  ```\n  ````\n"
        val orderedListThatCannotInterruptParagraph =
            "paragraph\n2. ```markdown\n   ```json\n   {}\n   ```\n   ```\n"

        assertEquals(validNested, normalizeNestedMarkdownFences(validNested))
        assertEquals(ordinary, normalizeNestedMarkdownFences(ordinary))
        assertEquals(ambiguousOrdinaryCode, normalizeNestedMarkdownFences(ambiguousOrdinaryCode))
        assertEquals(validQuoted, normalizeNestedMarkdownFences(validQuoted))
        assertEquals(validListed, normalizeNestedMarkdownFences(validListed))
        assertEquals(
            orderedListThatCannotInterruptParagraph,
            normalizeNestedMarkdownFences(orderedListThatCannotInterruptParagraph),
        )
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
    fun `does not rewrite backtick examples inside tilde fenced code`() {
        val source = "~~~text\n```markdown\n```kotlin\nx\n```\n```\n~~~\n"
        val copyable = "~~~gromozeka-copy language=\"markdown\"\n```markdown\n```kotlin\nx\n```\n```\n~~~\n"
        val quoted = "> ~~~text\n> ```markdown\n> ```kotlin\n> x\n> ```\n> ```\n> ~~~\n"
        val quotedBackticks = "> ````text\n> ```markdown\n> ```kotlin\n> x\n> ```\n> ````\n"

        assertEquals(source, normalizeNestedMarkdownFences(source))
        assertEquals(copyable, normalizeNestedMarkdownFences(copyable))
        assertEquals(quoted, normalizeNestedMarkdownFences(quoted))
        assertEquals(quotedBackticks, normalizeNestedMarkdownFences(quotedBackticks))
    }

    @Test
    fun `does not rewrite backtick examples inside raw HTML blocks`() {
        val source = "<pre>\n```markdown\n```kotlin\nx\n```\n```\n</pre>\n"
        val comment = "<!--\n```markdown\n```kotlin\nx\n```\n```\n-->\n"
        val quoted = "> <pre>\n> ```markdown\n> ```kotlin\n> x\n> ```\n> ```\n> </pre>\n"
        val custom = "<custom data=\">\">\n```markdown\n```kotlin\nx\n```\n```\n</custom>\n\nAfter"
        val followedByMarkdown = "<div>\n```markdown\n```kotlin\nx\n```\n```\n</div>\n\n```markdown\n```json\n{}\n```\n```"
        val expectedFollowedByMarkdown = "<div>\n```markdown\n```kotlin\nx\n```\n```\n</div>\n\n````markdown\n```json\n{}\n```\n````"
        val typeSevenCannotInterruptParagraph = "paragraph\n<custom>\n```markdown\n```json\n{}\n```\n```"
        val expectedTypeSevenCannotInterruptParagraph = "paragraph\n<custom>\n````markdown\n```json\n{}\n```\n````"

        assertEquals(source, normalizeNestedMarkdownFences(source))
        assertEquals(comment, normalizeNestedMarkdownFences(comment))
        assertEquals(quoted, normalizeNestedMarkdownFences(quoted))
        assertEquals(custom, normalizeNestedMarkdownFences(custom))
        assertEquals(expectedFollowedByMarkdown, normalizeNestedMarkdownFences(followedByMarkdown))
        assertEquals(
            expectedTypeSevenCannotInterruptParagraph,
            normalizeNestedMarkdownFences(typeSevenCannotInterruptParagraph),
        )
    }

    @Test
    fun `does not rewrite an indented literal code block`() {
        val source = "    ```markdown\n    ```kotlin\n    x\n    ```\n    ```\n"

        assertEquals(source, normalizeNestedMarkdownFences(source))
    }

    @Test
    fun `repairs a malformed Markdown container inside a blockquote`() {
        val source = "> ```markdown\n> before\n> ```kotlin\n> x\n> ```\n> after\n> ```\n"
        val expected = "> ````markdown\n> before\n> ```kotlin\n> x\n> ```\n> after\n> ````\n"
        val nested = ">> ```markdown\n>> ```json\n>> {}\n>> ```\n>> ```\n"
        val expectedNested = ">> ````markdown\n>> ```json\n>> {}\n>> ```\n>> ````\n"
        val quotedList = "> - ```markdown\n>   ```kotlin\n>   x\n>   ```\n>   ```\n"
        val expectedQuotedList = "> - ````markdown\n>   ```kotlin\n>   x\n>   ```\n>   ````\n"
        val tabIndented = ">\t```markdown\n>\t```json\n>\t{}\n>\t```\n>\t```\n"
        val expectedTabIndented = ">\t````markdown\n>\t```json\n>\t{}\n>\t```\n>\t````\n"

        assertEquals(expected, normalizeNestedMarkdownFences(source))
        assertEquals(expectedNested, normalizeNestedMarkdownFences(nested))
        assertEquals(expectedQuotedList, normalizeNestedMarkdownFences(quotedList))
        assertEquals(expectedTabIndented, normalizeNestedMarkdownFences(tabIndented))
    }

    @Test
    fun `repairs malformed Markdown containers in list items and nested lists`() {
        val item = "- ```markdown\n  ```kotlin\n  x\n  ```\n  ```\n"
        val expectedItem = "- ````markdown\n  ```kotlin\n  x\n  ```\n  ````\n"
        val interruptingOrdered = "paragraph\n1. ```markdown\n   ```json\n   {}\n   ```\n   ```\n"
        val expectedInterruptingOrdered = "paragraph\n1. ````markdown\n   ```json\n   {}\n   ```\n   ````\n"
        val continuation = "10. item\n    ```markdown\n    ```json\n    {}\n    ```\n    ```\n"
        val expectedContinuation = "10. item\n    ````markdown\n    ```json\n    {}\n    ```\n    ````\n"
        val lazyContinuation = "10. item\nlazy paragraph continuation\n    ```markdown\n    ```json\n    {}\n    ```\n    ```\n"
        val expectedLazyContinuation = "10. item\nlazy paragraph continuation\n    ````markdown\n    ```json\n    {}\n    ```\n    ````\n"
        val nested = "- outer\n  - ```markdown\n    ```json\n    {}\n    ```\n    ```\n"
        val expectedNested = "- outer\n  - ````markdown\n    ```json\n    {}\n    ```\n    ````\n"
        val tabIndented = "-\t```markdown\n\t```json\n\t{}\n\t```\n\t```\n"
        val expectedTabIndented = "-\t````markdown\n\t```json\n\t{}\n\t```\n\t````\n"

        assertEquals(expectedItem, normalizeNestedMarkdownFences(item))
        assertEquals(expectedInterruptingOrdered, normalizeNestedMarkdownFences(interruptingOrdered))
        assertEquals(expectedContinuation, normalizeNestedMarkdownFences(continuation))
        assertEquals(expectedLazyContinuation, normalizeNestedMarkdownFences(lazyContinuation))
        assertEquals(expectedNested, normalizeNestedMarkdownFences(nested))
        assertEquals(expectedTabIndented, normalizeNestedMarkdownFences(tabIndented))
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
