package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.Source
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun Source.contentFingerprint(): ByteArray = buildJsonArray {
    add(content)
    add(JsonPrimitive(locator?.kind))
    add(JsonPrimitive(locator?.externalId))
    add(observedAt?.let { time -> buildJsonArray {
        add(time.epochSeconds)
        add(time.nanosecondsOfSecond / 1_000)
    } } ?: JsonNull)
}.fingerprint()

internal fun FrameDefinition.contentFingerprint(): ByteArray = buildJsonArray {
    add(name)
    add(description)
    add(buildJsonObject {
        roles.values.sortedBy { it.id.value }.forEach { role -> put(role.id.value, role.description) }
    })
}.fingerprint()

private fun JsonArray.fingerprint(): ByteArray = MessageDigest.getInstance("SHA-256").digest(toString().encodeToByteArray())
