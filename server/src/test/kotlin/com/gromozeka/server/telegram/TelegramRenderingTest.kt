package com.gromozeka.server.telegram

import com.gromozeka.domain.model.*
import kotlin.test.*
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

class TelegramRenderingTest {
    @Test fun `markdown uses only Telegram tags and escapes user supplied HTML`() {
        val chunks = TelegramMarkdown.render("# Header\n\n**bold** and *italic* with `code`\nnext line\n\n<script>bad</script>\n\n[link](https://example.com/?a=1&b=2)\n\n1. One\n2. Two")
        val text = chunks.joinToString("")
        assertTrue(text.contains("<b>Header</b>")); assertTrue(text.contains("<b>bold</b>"))
        assertTrue(text.contains("<i>italic</i>")); assertTrue(text.contains("<code>code</code>"))
        assertTrue(text.contains("&lt;script&gt;")); assertFalse(text.contains("<script>"))
        assertTrue(text.contains("1. One")); assertTrue(text.contains("2. Two"))
        assertFalse(text.contains("<p>"))
        chunks.forEach(::assertValidHtml)
    }

    @Test fun `long code and Unicode are chunked without corrupting tags entities or surrogate pairs`() {
        val body = "Ж😀 <>&\n".repeat(2000)
        val chunks = TelegramMarkdown.render("```kotlin\n$body```", "Agent\n")
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 3900 })
        chunks.forEach(::assertValidHtml)
        val plain = chunks.joinToString("") { parse(it).documentElement.textContent }
        assertEquals("Agent\n$body\n", plain)
        assertTrue(chunks.all { it.contains("language-kotlin") })
    }

    @Test fun `malformed outer fence keeps nested Markdown code and following formatting`() {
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
        val html = TelegramMarkdown.render(source).single()

        assertTrue(html.contains("<pre><code class=\"language-markdown\">"))
        assertTrue(html.contains("```kotlin"))
        assertTrue(html.contains("Still inside the Markdown document."))
        assertTrue(html.contains("After <b>bold</b> text."))
        assertValidHtml(html)
    }

    @Test fun `literal tilde and HTML blocks keep backtick examples unchanged`() {
        val nestedExample = "```markdown\n```kotlin\nx\n```\n```"
        val tilde = TelegramMarkdown.render("~~~text\n$nestedExample\n~~~").single()
        val html = TelegramMarkdown.render("<pre>\n$nestedExample\n</pre>").single()

        assertTrue(tilde.contains("```markdown")); assertFalse(tilde.contains("````markdown"))
        assertTrue(html.contains("```markdown")); assertFalse(html.contains("````markdown"))
        assertTrue(html.contains("&lt;pre&gt;")); assertValidHtml(tilde); assertValidHtml(html)
    }

    @Test fun `malformed Markdown containers are repaired inside quotes and lists`() {
        val quote = TelegramMarkdown.render(
            "> ```markdown\n> before\n> ```kotlin\n> x\n> ```\n> after\n> ```",
        ).single()
        val list = TelegramMarkdown.render(
            "- ```markdown\n  ```json\n  {}\n  ```\n  ```",
        ).single()

        assertEquals(1, Regex("<pre>").findAll(quote).count()); assertTrue(quote.contains("<blockquote>"))
        assertEquals(1, Regex("<pre>").findAll(list).count()); assertTrue(list.contains("• "))
        assertValidHtml(quote); assertValidHtml(list)
    }

    @Test fun `unsafe links are plain text and nested quotes are flattened`() {
        val html = TelegramMarkdown.render("[unsafe](javascript:alert)\n\n> Outer\n> > Inner").single()
        assertFalse(html.contains("href")); assertEquals(1, Regex("<blockquote>").findAll(html).count())
        assertValidHtml(html)
    }

    @Test fun `opaque thinking never becomes a fake activity or leaks its payload`() {
        val renderer = TelegramMessageRendering("en")
        val opaque = Conversation.Message.ContentItem.Thinking("SECRET", kind = Conversation.Message.ContentItem.Thinking.Kind.REDACTED)
        assertNull(renderer.activity(opaque))
        assertTrue(renderer.activity(Conversation.Message.ContentItem.Thinking("Actual explanation"))!!.contains("Actual explanation"))
    }

    @Test fun `answer and expandable work share one message without a completed banner`() {
        val route = TelegramAgentRoute(AgentDefinition.Id("agent"))
        val binding = TelegramConversationBinding(-123, conversationId = Conversation.Id("group"), initiatorTelegramUserId = 42, routes = listOf(route))
        val invocation = TelegramInvocation("turn", "bot", User.Id("owner"), binding, route, Conversation.Message.Id("root"), 7,
            completed = true, agentName = "Agent", responseTexts = listOf("**The answer**"),
            activity = listOf("Actual thinking <untrusted>", "🛠 Tool activity"))
        val text = TelegramMessageRendering("en").presentation(invocation).single()
        assertTrue(text.startsWith("<b>The answer</b>"))
        assertTrue(text.contains("<blockquote expandable>"))
        assertTrue(text.contains("Actual thinking &lt;untrusted&gt;"))
        assertFalse(text.contains("Completed"))
        assertValidHtml(text)
        val long = invocation.copy(responseTexts = listOf("```kotlin\n" + "Ж😀 <>&\n".repeat(1500) + "```"))
        TelegramMessageRendering("en").presentation(long).forEach(::assertValidHtml)
    }

    private fun parse(html: String) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(InputSource(StringReader("<root>${html.replace("<blockquote expandable>", "<blockquote expandable=\"\">")}</root>")))
    private fun assertValidHtml(html: String) { assertTrue(html.length <= 4096); parse(html) }
}
