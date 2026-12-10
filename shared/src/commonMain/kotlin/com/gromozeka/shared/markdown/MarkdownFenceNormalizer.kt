package com.gromozeka.shared.markdown

/**
 * Makes a Markdown document or gromozeka-copy container unambiguous when generated
 * content uses an outer backtick fence with nested same-length fenced examples.
 *
 * The stored text is not changed. Only the delimiter of a complete recognized
 * container is widened before rendering. Ordinary code blocks, valid longer outer
 * fences, and incomplete input remain byte-for-byte unchanged.
 */
fun normalizeNestedMarkdownFences(markdown: String): String {
    if ("```" !in markdown) return markdown
    val lines = markdown.split('\n').toMutableList()
    var changed = false
    var openingIndex = 0

    while (openingIndex < lines.size) {
        val opening = parseBacktickFence(lines[openingIndex])
        if (opening == null) {
            openingIndex += 1
            continue
        }
        if (!opening.supportsNestedFences) {
            val closingIndex = ((openingIndex + 1) until lines.size).firstOrNull { index ->
                parseBacktickFence(lines[index])?.let { fence ->
                    fence.info.isEmpty() && fence.length >= opening.length
                } == true
            } ?: break
            openingIndex = closingIndex + 1
            continue
        }

        var nestedOpeningLength: Int? = null
        var maximumNestedLength = 0
        var closingIndex = -1
        var index = openingIndex + 1
        while (index < lines.size) {
            val fence = parseBacktickFence(lines[index])
            if (fence != null) {
                val activeNestedOpeningLength = nestedOpeningLength
                if (fence.info.isNotEmpty()) {
                    maximumNestedLength = maxOf(maximumNestedLength, fence.length)
                    if (activeNestedOpeningLength == null) nestedOpeningLength = fence.length
                } else if (activeNestedOpeningLength != null) {
                    maximumNestedLength = maxOf(maximumNestedLength, fence.length)
                    if (fence.length >= activeNestedOpeningLength) nestedOpeningLength = null
                } else if (fence.length >= opening.length) {
                    closingIndex = index
                    break
                }
            }
            index += 1
        }

        if (closingIndex < 0) break

        if (maximumNestedLength >= opening.length) {
            val delimiterLength = maximumNestedLength + 1
            lines[openingIndex] = opening.render(delimiterLength)
            val closing = checkNotNull(parseBacktickFence(lines[closingIndex]))
            lines[closingIndex] = closing.render(maxOf(delimiterLength, closing.length))
            changed = true
        }
        openingIndex = closingIndex + 1
    }

    return if (changed) lines.joinToString("\n") else markdown
}

private data class BacktickFence(
    val indentation: String,
    val length: Int,
    val suffix: String,
) {
    val info: String = suffix.removeSuffix("\r").trim()
    val supportsNestedFences: Boolean
        get() = info.takeWhile { !it.isWhitespace() }.lowercase() in NESTED_FENCE_CONTAINERS

    fun render(delimiterLength: Int): String = indentation + "`".repeat(delimiterLength) + suffix
}

private val NESTED_FENCE_CONTAINERS = setOf("markdown", "md", "mdown", "mkdown", "gromozeka-copy")

private fun parseBacktickFence(line: String): BacktickFence? {
    val match = BACKTICK_FENCE.matchEntire(line) ?: return null
    return BacktickFence(
        indentation = match.groupValues[1],
        length = match.groupValues[2].length,
        suffix = match.groupValues[3],
    )
}

private val BACKTICK_FENCE = Regex("^( {0,3})(`{3,})([^`]*)$")
