package com.gromozeka.domain.model.memory.semantic

const val MEMORY_RECORD_ID_MAX_LENGTH = 256

internal fun String.requireMemoryRecordId(subject: String) {
    requireMemoryText(subject, MEMORY_RECORD_ID_MAX_LENGTH)
    require(this == trim()) { "$subject must not have surrounding whitespace" }
}

internal fun String.requireMemoryText(subject: String, maxLength: Int) {
    require(length <= maxLength) { "$subject is too long" }
    require(isNotBlank()) { "$subject must not be blank" }
    require('\u0000' !in this) { "$subject must not contain NUL" }
    require(isWellFormedUtf16()) { "$subject contains malformed UTF-16" }
}

internal fun String.isWellFormedUtf16(): Boolean {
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
