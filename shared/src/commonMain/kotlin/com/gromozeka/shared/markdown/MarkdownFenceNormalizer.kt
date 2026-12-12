package com.gromozeka.shared.markdown

/**
 * Makes a Markdown document or gromozeka-copy container unambiguous when generated
 * content uses an outer backtick fence with nested same-length fenced examples.
 *
 * The stored text is not changed. Only the delimiter of a complete recognized
 * container is widened before rendering. The scan follows blockquote/list prefixes
 * and skips literal fenced-code and HTML blocks, so ordinary copied source remains
 * byte-for-byte unchanged.
 */
fun normalizeNestedMarkdownFences(markdown: String): String {
    if ("```" !in markdown) return markdown
    return MarkdownFenceNormalizer(markdown).normalize()
}

// This is deliberately a block-boundary scanner, not a Markdown parser: it tracks only
// containers and literal leaf blocks that determine whether a fence delimiter is structural.
private class MarkdownFenceNormalizer(private val original: String) {
    private val lines = original.split('\n').toMutableList()
    private val expandedLines = lines.map(::expandTabs)
    private val containers = mutableListOf<Container>()
    private var literalBlock: LiteralBlock? = null
    private var paragraphContinuationAllowed = false
    private var changed = false

    fun normalize(): String {
        var lineIndex = 0
        while (lineIndex < lines.size) {
            val expandedLine = expandedLines[lineIndex]
            val activeLiteralBlock = literalBlock
            if (activeLiteralBlock != null) {
                val contentStart = matchContainers(expandedLine.text, activeLiteralBlock.containers)
                if (contentStart == null) {
                    literalBlock = null
                    continue
                }
                if (activeLiteralBlock.endsAt(expandedLine.text, contentStart)) literalBlock = null
                paragraphContinuationAllowed = false
                lineIndex += 1
                continue
            }

            val resolvedContent = resolveContent(expandedLine.text)
            if (resolvedContent is ResolvedContent.LazyParagraph) {
                lineIndex += 1
                continue
            }
            val contentStart = (resolvedContent as ResolvedContent.Structural).start
            val htmlBlock = parseHtmlBlock(expandedLine.text, contentStart)
                ?.takeIf { !paragraphContinuationAllowed || it.canInterruptParagraph }
            if (htmlBlock != null) {
                if (!htmlBlock.endsAt(expandedLine.text, contentStart)) {
                    literalBlock = LiteralBlock.Html(htmlBlock, containers.toList())
                }
                paragraphContinuationAllowed = false
                lineIndex += 1
                continue
            }

            val opening = parseFence(expandedLine.text, contentStart)
            if (opening == null) {
                paragraphContinuationAllowed = isParagraphText(expandedLine.text, contentStart)
                lineIndex += 1
                continue
            }
            paragraphContinuationAllowed = false
            if (opening.marker != '`' || !opening.supportsNestedFences) {
                literalBlock = LiteralBlock.Fence(opening.marker, opening.length, containers.toList())
                lineIndex += 1
                continue
            }

            val repair = findRepair(lineIndex, opening, containers.toList())
            if (repair == null) {
                literalBlock = LiteralBlock.Fence(opening.marker, opening.length, containers.toList())
                lineIndex += 1
                continue
            }
            if (repair.maximumNestedLength >= opening.length) {
                val delimiterLength = repair.maximumNestedLength + 1
                widenFence(lineIndex, opening, delimiterLength)
                widenFence(repair.closingLineIndex, repair.closing, maxOf(delimiterLength, repair.closing.length))
                changed = true
            }
            lineIndex = repair.closingLineIndex + 1
        }

        return if (changed) lines.joinToString("\n") else original
    }

    private fun resolveContent(line: String): ResolvedContent {
        while (true) {
            val match = matchContainerPrefix(line, containers)
            if (match.matchedCount == containers.size) {
                var index = match.contentStart
                var addedContainer = false
                while (true) {
                    val parsed = parseContainer(
                        line = line,
                        start = index,
                        paragraphOpen = paragraphContinuationAllowed && !addedContainer,
                    ) ?: break
                    containers += parsed.container
                    index = parsed.contentStart
                    addedContainer = true
                }
                return ResolvedContent.Structural(index)
            }
            if (paragraphContinuationAllowed && isParagraphText(line, match.contentStart)) {
                return ResolvedContent.LazyParagraph
            }
            while (containers.size > match.matchedCount) containers.removeAt(containers.lastIndex)
        }
    }

    private fun findRepair(
        openingLineIndex: Int,
        opening: Fence,
        openingContainers: List<Container>,
    ): FenceRepair? {
        var nestedOpeningLength: Int? = null
        var maximumNestedLength = 0
        var lineIndex = openingLineIndex + 1
        while (lineIndex < expandedLines.size) {
            val line = expandedLines[lineIndex]
            val contentStart = matchContainers(line.text, openingContainers) ?: return null
            val fence = parseFence(line.text, contentStart)
            if (fence?.marker == '`') {
                val activeNestedOpeningLength = nestedOpeningLength
                if (fence.info.isNotEmpty()) {
                    if (activeNestedOpeningLength == null) {
                        nestedOpeningLength = fence.length
                        maximumNestedLength = maxOf(maximumNestedLength, fence.length)
                    }
                } else if (activeNestedOpeningLength != null) {
                    maximumNestedLength = maxOf(maximumNestedLength, fence.length)
                    if (fence.length >= activeNestedOpeningLength) nestedOpeningLength = null
                } else if (fence.length >= opening.length) {
                    return FenceRepair(lineIndex, fence, maximumNestedLength)
                }
            }
            lineIndex += 1
        }
        return null
    }

    private fun widenFence(lineIndex: Int, fence: Fence, delimiterLength: Int) {
        val line = expandedLines[lineIndex]
        val rawStart = line.rawOffset(fence.delimiterStart)
        val rawEnd = line.rawOffset(fence.delimiterStart + fence.length)
        lines[lineIndex] = lines[lineIndex].replaceRange(rawStart, rawEnd, "`".repeat(delimiterLength))
    }
}

private data class FenceRepair(
    val closingLineIndex: Int,
    val closing: Fence,
    val maximumNestedLength: Int,
)

private sealed interface LiteralBlock {
    val containers: List<Container>
    fun endsAt(line: String, contentStart: Int): Boolean

    data class Fence(
        val marker: Char,
        val openingLength: Int,
        override val containers: List<Container>,
    ) : LiteralBlock {
        override fun endsAt(line: String, contentStart: Int): Boolean {
            val fence = parseFence(line, contentStart) ?: return false
            return fence.marker == marker && fence.info.isEmpty() && fence.length >= openingLength
        }
    }

    data class Html(
        val block: HtmlBlock,
        override val containers: List<Container>,
    ) : LiteralBlock {
        override fun endsAt(line: String, contentStart: Int): Boolean = block.endsAt(line, contentStart)
    }
}

private sealed interface Container {
    data object BlockQuote : Container
    data class ListItem(val contentIndent: Int) : Container
}

private data class ParsedContainer(
    val container: Container,
    val contentStart: Int,
)

private sealed interface ResolvedContent {
    data class Structural(val start: Int) : ResolvedContent
    data object LazyParagraph : ResolvedContent
}

private data class ContainerMatch(
    val contentStart: Int,
    val matchedCount: Int,
)

private fun matchContainers(line: String, containers: List<Container>): Int? {
    val match = matchContainerPrefix(line, containers)
    return match.contentStart.takeIf { match.matchedCount == containers.size }
}

private fun matchContainerPrefix(line: String, containers: List<Container>): ContainerMatch {
    var index = 0
    containers.forEachIndexed { containerIndex, container ->
        index = when (container) {
            Container.BlockQuote -> matchBlockQuote(line, index)
                ?: return ContainerMatch(index, containerIndex)
            is Container.ListItem -> {
                if (line.isBlankFrom(index)) {
                    index
                } else {
                    if (line.countSpacesFrom(index) < container.contentIndent) {
                        return ContainerMatch(index, containerIndex)
                    }
                    index + container.contentIndent
                }
            }
        }
    }
    return ContainerMatch(index, containers.size)
}

private fun parseContainer(line: String, start: Int, paragraphOpen: Boolean = false): ParsedContainer? {
    val indentation = line.countSpacesFrom(start)
    if (indentation > 3) return null
    val markerStart = start + indentation
    if (markerStart >= line.contentEnd()) return null

    if (line[markerStart] == '>') {
        var contentStart = markerStart + 1
        if (contentStart < line.contentEnd() && line[contentStart] == ' ') contentStart += 1
        return ParsedContainer(Container.BlockQuote, contentStart)
    }

    if (isThematicBreak(line.substring(markerStart, line.contentEnd()))) return null
    val listMarker = parseListMarker(line, markerStart) ?: return null
    if (paragraphOpen && listMarker.orderedStart != null && listMarker.orderedStart != 1) return null
    val markerEnd = listMarker.end
    val markerWidth = markerEnd - markerStart
    val contentEnd = line.contentEnd()
    if (markerEnd == contentEnd) {
        return ParsedContainer(
            container = Container.ListItem(indentation + markerWidth + 1),
            contentStart = markerEnd,
        )
    }
    val followingSpaces = line.countSpacesFrom(markerEnd)
    if (followingSpaces == 0) return null
    val padding = if (followingSpaces <= 4) followingSpaces else 1
    return ParsedContainer(
        container = Container.ListItem(indentation + markerWidth + padding),
        contentStart = markerEnd + padding,
    )
}

private fun matchBlockQuote(line: String, start: Int): Int? {
    val indentation = line.countSpacesFrom(start)
    if (indentation > 3) return null
    val marker = start + indentation
    if (marker >= line.contentEnd() || line[marker] != '>') return null
    var contentStart = marker + 1
    if (contentStart < line.contentEnd() && line[contentStart] == ' ') contentStart += 1
    return contentStart
}

private data class ListMarker(
    val end: Int,
    val orderedStart: Int?,
)

private fun parseListMarker(line: String, start: Int): ListMarker? {
    val end = line.contentEnd()
    if (start >= end) return null
    if (line[start] == '-' || line[start] == '+' || line[start] == '*') {
        return ListMarker(start + 1, orderedStart = null)
    }
    var index = start
    while (index < end && index - start < 9 && line[index].isDigit()) index += 1
    if (index == start || index >= end || (line[index] != '.' && line[index] != ')')) return null
    return ListMarker(index + 1, line.substring(start, index).toInt())
}

private data class Fence(
    val marker: Char,
    val delimiterStart: Int,
    val length: Int,
    val info: String,
) {
    val supportsNestedFences: Boolean
        get() = info.takeWhile { !it.isWhitespace() }.lowercase() in NESTED_FENCE_CONTAINERS
}

private fun isParagraphText(line: String, contentStart: Int): Boolean {
    if (line.isBlankFrom(contentStart)) return false
    val indentation = line.countSpacesFrom(contentStart)
    if (indentation > 3) return false
    val textStart = contentStart + indentation
    if (parseFence(line, contentStart) != null) return false
    if (parseHtmlBlock(line, contentStart)?.canInterruptParagraph == true) return false
    if (parseContainer(line, contentStart, paragraphOpen = true) != null) return false
    val text = line.substring(textStart, line.contentEnd())
    if (text.startsWith('#') && (text.length == 1 || text[1].isWhitespace())) return false
    if (isThematicBreak(text)) return false
    return true
}

private fun isThematicBreak(text: String): Boolean {
    val markers = text.filterNot(Char::isWhitespace)
    return markers.length >= 3 && markers.all { it == markers[0] } &&
        (markers[0] == '-' || markers[0] == '*' || markers[0] == '_')
}

private fun parseFence(line: String, contentStart: Int): Fence? {
    val indentation = line.countSpacesFrom(contentStart)
    if (indentation > 3) return null
    val delimiterStart = contentStart + indentation
    val contentEnd = line.contentEnd()
    if (delimiterStart >= contentEnd) return null
    val marker = line[delimiterStart]
    if (marker != '`' && marker != '~') return null
    var delimiterEnd = delimiterStart
    while (delimiterEnd < contentEnd && line[delimiterEnd] == marker) delimiterEnd += 1
    val length = delimiterEnd - delimiterStart
    if (length < 3) return null
    val suffix = line.substring(delimiterEnd, contentEnd)
    if (marker == '`' && '`' in suffix) return null
    return Fence(marker, delimiterStart, length, suffix.trim())
}

private sealed interface HtmlBlock {
    val canInterruptParagraph: Boolean
    fun endsAt(line: String, contentStart: Int): Boolean

    data object RawTag : HtmlBlock {
        override val canInterruptParagraph: Boolean = true
        override fun endsAt(line: String, contentStart: Int): Boolean {
            val content = line.substring(contentStart, line.contentEnd())
            return RAW_HTML_END.any { content.indexOf(it, ignoreCase = true) >= 0 }
        }
    }

    data class Token(val token: String, val ignoreCase: Boolean = false) : HtmlBlock {
        override val canInterruptParagraph: Boolean = true
        override fun endsAt(line: String, contentStart: Int): Boolean =
            line.indexOf(token, startIndex = contentStart, ignoreCase = ignoreCase) >= 0
    }

    data class BlankTerminated(
        override val canInterruptParagraph: Boolean,
    ) : HtmlBlock {
        override fun endsAt(line: String, contentStart: Int): Boolean = line.isBlankFrom(contentStart)
    }
}

private fun parseHtmlBlock(line: String, contentStart: Int): HtmlBlock? {
    val indentation = line.countSpacesFrom(contentStart)
    if (indentation > 3) return null
    val start = contentStart + indentation
    if (start >= line.contentEnd() || line[start] != '<') return null
    val content = line.substring(start, line.contentEnd())
    val lower = content.lowercase()

    if (RAW_HTML_START.any { lower.startsWith(it) && lower.hasTagBoundary(it.length) }) return HtmlBlock.RawTag
    if (content.startsWith("<!--")) return HtmlBlock.Token("-->")
    if (content.startsWith("<?")) return HtmlBlock.Token("?>")
    if (content.startsWith("<![CDATA[")) return HtmlBlock.Token("]]>")
    if (content.length >= 3 && content.startsWith("<!") && content[2].isAsciiLetter()) return HtmlBlock.Token(">")
    if (startsBlockHtmlTag(lower)) return HtmlBlock.BlankTerminated(canInterruptParagraph = true)
    if (looksLikeCompleteHtmlTag(content)) return HtmlBlock.BlankTerminated(canInterruptParagraph = false)
    return null
}

// Type-7 HTML blocks cannot interrupt paragraphs. Treating a standalone tag line
// conservatively as literal may skip a repair, but never rewrites user HTML source.
private fun looksLikeCompleteHtmlTag(content: String): Boolean {
    val trimmed = content.trimEnd()
    if (!trimmed.endsWith('>') || trimmed.length < 3 || trimmed[0] != '<') return false
    var index = 1
    if (trimmed[index] == '/') index += 1
    return index < trimmed.lastIndex && trimmed[index].isAsciiLetter()
}

private fun startsBlockHtmlTag(lower: String): Boolean {
    if (!lower.startsWith('<')) return false
    var index = 1
    if (index < lower.length && lower[index] == '/') index += 1
    val nameStart = index
    while (index < lower.length && (lower[index].isAsciiLetter() || lower[index].isDigit())) index += 1
    if (index == nameStart) return false
    val name = lower.substring(nameStart, index)
    if (name !in BLOCK_HTML_TAGS) return false
    return index == lower.length || lower[index].isWhitespace() || lower[index] == '>' ||
        (lower[index] == '/' && index + 1 < lower.length && lower[index + 1] == '>')
}

private fun String.hasTagBoundary(index: Int): Boolean =
    index == length || this[index].isWhitespace() || this[index] == '>'

private fun String.contentEnd(): Int = if (endsWith('\r')) length - 1 else length

private fun String.countSpacesFrom(start: Int): Int {
    var index = start
    val end = contentEnd()
    while (index < end && this[index] == ' ') index += 1
    return index - start
}

private fun String.isBlankFrom(start: Int): Boolean {
    val end = contentEnd()
    for (index in start until end) if (this[index] != ' ') return false
    return true
}

private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

private data class ExpandedLine(
    val text: String,
    private val rawOffsets: IntArray,
) {
    fun rawOffset(expandedOffset: Int): Int = rawOffsets[expandedOffset]
}

private fun expandTabs(raw: String): ExpandedLine {
    if ('\t' !in raw) return ExpandedLine(raw, IntArray(raw.length + 1) { it })
    val text = StringBuilder(raw.length)
    val offsets = mutableListOf(0)
    raw.forEachIndexed { rawIndex, character ->
        if (character == '\t') {
            val spaces = 4 - text.length % 4
            repeat(spaces) { offset ->
                text.append(' ')
                offsets += if (offset == spaces - 1) rawIndex + 1 else rawIndex
            }
        } else {
            text.append(character)
            offsets += rawIndex + 1
        }
    }
    return ExpandedLine(text.toString(), offsets.toIntArray())
}

private val NESTED_FENCE_CONTAINERS = setOf("markdown", "md", "mdown", "mkdown", "gromozeka-copy")
private val RAW_HTML_START = listOf("<pre", "<script", "<style", "<textarea")
private val RAW_HTML_END = listOf("</pre>", "</script>", "</style>", "</textarea>")
private val BLOCK_HTML_TAGS = setOf(
    "address", "article", "aside", "base", "basefont", "blockquote", "body", "caption", "center", "col",
    "colgroup", "dd", "details", "dialog", "dir", "div", "dl", "dt", "fieldset", "figcaption", "figure",
    "footer", "form", "frame", "frameset", "h1", "h2", "h3", "h4", "h5", "h6", "head", "header", "hr",
    "html", "iframe", "legend", "li", "link", "main", "menu", "menuitem", "nav", "noframes", "ol",
    "optgroup", "option", "p", "param", "section", "source", "summary", "table", "tbody", "td", "tfoot",
    "th", "thead", "title", "tr", "track", "ul",
)
