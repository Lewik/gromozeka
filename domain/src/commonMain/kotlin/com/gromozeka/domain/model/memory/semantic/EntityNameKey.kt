package com.gromozeka.domain.model.memory.semantic

/** The same lookup key is used for stored names, alias validation, and search text. */
fun String.entityNameKey(): String {
    val text = normalizeEntityLookupWhitespace()
    require(text.isNotEmpty()) { "Entity lookup text must not be blank" }
    return buildString(text.length) {
        var index = 0
        while (index < text.length) {
            val start = index
            val first = text[index++]
            val codePoint = if (first.isHighSurrogate()) {
                0x10000 + ((first.code - 0xD800) shl 10) + (text[index++].code - 0xDC00)
            } else {
                first.code
            }
            val replacement = UnicodeCaseFolding.replacementOf(codePoint)
            if (replacement == null) appendRange(text, start, index) else append(replacement)
        }
    }
}

fun String.normalizeEntityLookupWhitespace(): String {
    requireValidEntityText("lookup text")
    return buildString(length) {
        var pendingSpace = false
        for (char in this@normalizeEntityLookupWhitespace) {
            if (char.isEntityLookupWhitespace()) {
                pendingSpace = isNotEmpty()
            } else {
                if (pendingSpace) append(' ')
                append(char)
                pendingSpace = false
            }
        }
    }
}

internal fun String.requireValidEntityText(subject: String) {
    require('\u0000' !in this) { "Entity $subject must not contain NUL" }
    require(isWellFormedUtf16()) { "Entity $subject contains malformed UTF-16" }
}

private fun String.isWellFormedUtf16(): Boolean {
    var index = 0
    while (index < length) {
        val char = this[index++]
        if (char.isLowSurrogate()) return false
        if (char.isHighSurrogate()) {
            if (index == length || !this[index].isLowSurrogate()) return false
            index++
        }
    }
    return true
}

internal fun String.hasValidEntityNameSpacing(): Boolean {
    if (isEmpty() || this != trim() || first().isEntityLookupWhitespace() || last().isEntityLookupWhitespace()) {
        return false
    }
    var previousWasSpace = false
    for (char in this) {
        val space = char.isEntityLookupWhitespace()
        if (char in '\t'..'\r' || char == '\u0085' || char in '\u2028'..'\u2029' || (space && previousWasSpace)) {
            return false
        }
        previousWasSpace = space
    }
    return true
}

// Unicode 17.0 White_Space, not the platform's regex whitespace class.
private fun Char.isEntityLookupWhitespace(): Boolean = when (this) {
    in '\u0009'..'\u000D', ' ', '\u0085', '\u00A0', '\u1680', in '\u2000'..'\u200A',
    '\u2028', '\u2029', '\u202F', '\u205F', '\u3000',
    -> true
    else -> false
}
