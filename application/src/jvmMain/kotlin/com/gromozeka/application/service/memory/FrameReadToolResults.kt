package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.FrameReadApplicationService
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.FrameReadRepository
import com.gromozeka.domain.model.memory.semantic.FrameSearchRepository
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import kotlinx.serialization.json.*

private const val FRAME_CARD_VALUES = 8

internal fun framePageJson(projectId: Project.Id, limit: Int, page: FrameReadApplicationService.SearchPage): JsonObject {
    val (exact, result) = page
    fun render(frames: List<JsonObject>, after: Frame.Id?) = buildJsonObject {
        put("revision", result.snapshot.revision)
        put("frames", JsonArray(frames))
        if (after != null) putJsonObject("next_cursor") {
            put("project_id", projectId.value)
            put("exact", exact.toToolJson())
            put("revision", result.snapshot.revision)
            put("after_frame_id", after.value)
        }
    }
    if (result.frames.isEmpty()) return render(emptyList(), null)
    val cards = mutableListOf<JsonObject>()
    var accepted: JsonObject? = null
    for ((index, entry) in result.frames.take(limit).withIndex()) {
        cards += entry.toCard(exact)
        val candidate = render(cards.toList(), entry.frame.id.takeIf { index + 1 < result.frames.size })
        if (!candidate.fitsToolPreview()) break
        accepted = candidate
    }
    return checkNotNull(accepted) { "A Frame card is too large for one tool result" }
}

internal fun frameDefinitionSearchJson(result: FrameReadRepository.DefinitionSearchResult, limit: Int): JsonObject =
    frameDefinitionsJson(result.snapshot, result.definitions, limit)

internal fun frameDefinitionContextJson(result: FrameSearchRepository.DefinitionSearchResult): JsonObject =
    frameDefinitionsJson(result.snapshot, result.definitions, result.definitions.size, result.indexComplete)

private fun frameDefinitionsJson(
    snapshot: MemorySnapshot,
    candidates: List<FrameDefinition>,
    limit: Int,
    indexComplete: Boolean? = null,
): JsonObject {
    fun render(definitions: List<JsonObject>) = buildJsonObject {
        put("revision", snapshot.revision)
        put("definitions", JsonArray(definitions))
        put("has_more", definitions.size < candidates.size)
        indexComplete?.let { put("index_complete", it) }
    }
    val definitions = mutableListOf<JsonObject>()
    var accepted = render(emptyList())
    for (definition in candidates.take(limit)) {
        definitions += definition.toToolJson()
        val candidate = render(definitions.toList())
        if (!candidate.fitsToolPreview()) {
            check(definitions.size > 1) { "A FrameDefinition is too large for one tool result" }
            break
        }
        accepted = candidate
    }
    return accepted
}

internal fun frameContextJson(result: FrameSearchRepository.Result): JsonObject {
    fun render(cards: List<JsonObject>, truncated: Boolean) = buildJsonObject {
        put("revision", result.snapshot.revision)
        put("frames", JsonArray(cards))
        put("index_complete", result.indexComplete)
        put("result_truncated", truncated)
    }
    val cards = mutableListOf<JsonObject>()
    var accepted = render(emptyList(), result.frames.isNotEmpty())
    for (entry in result.frames) {
        cards += entry.toCard(exact = null, entityNames = result.entityNames)
        val candidate = render(cards.toList(), cards.size < result.frames.size)
        if (!candidate.fitsToolPreview()) {
            check(cards.size > 1) { "A Frame card is too large for one tool result" }
            break
        }
        accepted = candidate
    }
    return accepted
}

private fun FrameReadRepository.Exact.toToolJson() = buildJsonObject {
    definitionId?.let { put("definition_id", it.value) }
    if (filters.isNotEmpty()) putJsonArray("filters") {
        filters.forEach { filter -> add(buildJsonObject {
            filter.roleId?.let { put("role_id", it.value) }
            put("value", filter.value.toToolJson())
        }) }
    }
}

private fun FrameReadRepository.Entry.toCard(
    exact: FrameReadRepository.Exact?,
    entityNames: Map<Entity.Id, String> = emptyMap(),
): JsonObject {
    val values = frame.roleValues.flatMap { (role, items) -> items.map { role to it } }
    val matchedRoles = exact?.filters?.map { filter ->
        values.filter { (role, value) -> filter.matches(role, value) }.map { it.first.value }.distinct().also {
            check(it.isNotEmpty()) { "Exact search returned a Frame that does not match its filter" }
        }
    }
    val ordered = if (exact != null) {
        val (matching, rest) = values.partition { (role, value) -> exact.filters.any { it.matches(role, value) } }
        matching + rest
    } else {
        // Give distinct roles room in a context card before showing more values from the same role.
        val (firstValues, rest) = values.partition { (role, value) -> frame.roleValues.getValue(role).first() == value }
        firstValues + rest
    }
    val preview = ordered.take(FRAME_CARD_VALUES).groupBy({ it.first }, { it.second })
    return buildJsonObject {
        put("frame_id", frame.id.value)
        put("definition_id", definition.id.value)
        put("definition_name", definition.name)
        put("role_values_preview", preview.toRoleValuesToolJson())
        put("role_values_truncated", values.size > FRAME_CARD_VALUES)
        if (matchedRoles != null) put("matched_roles", JsonArray(matchedRoles.map { roles -> JsonArray(roles.map(::JsonPrimitive)) }))
        else {
            put("definition_description", definition.description)
            val visibleEntities = preview.values.flatten().filterIsInstance<Frame.RoleValue.EntityReference>().map { it.entityId }.distinct()
            if (visibleEntities.isNotEmpty()) putJsonObject("entity_names") {
                visibleEntities.forEach { put(it.value, entityNames.getValue(it)) }
            }
        }
    }
}

private fun FrameReadRepository.RoleFilter.matches(role: FrameDefinition.Role.Id, value: Frame.RoleValue): Boolean =
    this.value == value && (roleId == null || roleId == role)

internal fun frameBatchJson(ids: List<Frame.Id>, result: FrameReadRepository.Result): JsonObject {
    val entries = result.frames.map { entry ->
        val frame = entry.frame.toToolJson()
        val definition = entry.definition.toToolJson()
        RenderedFrame(frame, definition, entry.quotes?.let { sample -> RenderedQuoteSample(sample.evidence.map { it.toQuoteToolJson() }, sample.hasMore) })
    }
    val found = result.frames.mapTo(hashSetOf()) { it.frame.id }
    val notFound = JsonArray(ids.filterNot { it in found }.map { JsonPrimitive(it.value) })
    val quoteCounts = IntArray(entries.size)
    fun render() = buildJsonObject {
        put("revision", result.snapshot.revision)
        put("frames", JsonArray(entries.mapIndexed { index, entry -> buildJsonObject {
            put("frame", entry.frame)
            put("definition", entry.definition)
            entry.quotes?.let { (quotes, hasMore) ->
                put("quotes", JsonArray(quotes.take(quoteCounts[index])))
                put("has_more_quotes", hasMore || quoteCounts[index] < quotes.size)
            }
        } }))
        put("not_found_ids", notFound)
    }
    var accepted = render()
    require(accepted.fitsToolPreview()) { "Requested Frames are too large for one tool result; request fewer frame_ids" }
    val maxQuotes = entries.maxOfOrNull { it.quotes?.items?.size ?: 0 } ?: 0
    for (rank in 0 until maxQuotes) for ((index, entry) in entries.withIndex()) {
        if (quoteCounts[index] != rank || rank >= (entry.quotes?.items?.size ?: 0)) continue
        quoteCounts[index]++
        val candidate = render()
        if (candidate.fitsToolPreview()) accepted = candidate else quoteCounts[index]--
    }
    return accepted
}

private data class RenderedFrame(val frame: JsonObject, val definition: JsonObject, val quotes: RenderedQuoteSample?)

private data class RenderedQuoteSample(val items: List<JsonObject>, val hasMore: Boolean)
