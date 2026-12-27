package com.gromozeka.application.service.memory

import kotlin.time.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val memoryToolInputJson = Json { exceptionsWithDebugInfo = false }

internal fun <T> decodeMemoryToolInput(field: String, expected: String, decode: Json.() -> T): T = try {
    memoryToolInputJson.decode()
} catch (_: SerializationException) {
    // Decoder errors can carry input values even with debug excerpts disabled.
    invalidMemoryToolInput(field, expected)
}

internal fun parseMemoryToolInstant(field: String, value: String): Instant = try {
    Instant.parse(value)
} catch (_: IllegalArgumentException) {
    invalidMemoryToolInput(field, "expected an ISO 8601 timestamp with a UTC offset")
}

internal fun invalidMemoryToolInput(field: String, reason: String): Nothing =
    throw IllegalArgumentException("Invalid $field: $reason")
