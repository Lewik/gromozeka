package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.AssertionApplicationService
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.safeToolOutputText
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.AssertionSearchRepository
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.Source
import kotlinx.serialization.json.*

internal fun assertionRecordedJson(result: AssertionRepository.WriteResult): JsonObject =
    assertionRecordedJson(result.snapshot.revision, result.evidence.toToolJson())

internal fun assertionChangeJson(result: AssertionRepository.ChangeResult): JsonObject = buildJsonObject {
    val change = result.change
    put("status", when {
        !result.applied -> "already_retracted"
        change.replacementAssertionId != null -> "revised"
        else -> "retracted"
    })
    put("revision", change.createdInRevision)
    put("assertion_id", change.targetAssertionId.value)
    change.replacementAssertionId?.let { put("replacement_assertion_id", it.value) }
    change.sourceAnchor?.let { put("source_anchor", it.toToolJson()) }
}

internal fun Assertion.Evidence.requireToolResultFits(projectId: Project.Id) {
    val evidence = toToolJson()
    // Any of the populated Entities can be the query. Reserve room for the longest ID,
    // a continuation, and a later snapshot with more revision digits.
    val entityId = frame.referencedEntityIds.maxBy {
        JsonPrimitive(it.value).toString().safeToolOutputText().length
    }
    val cursor = cursorAfter(projectId, entityId, Long.MAX_VALUE)
    require(assertionRecordedJson(assertion.createdInRevision, evidence).fitsToolPreview() &&
        assertionListJson(entityId, Long.MAX_VALUE, listOf(evidence), cursor).fitsToolPreview()) {
        "Assertion evidence is too large for one tool result; shorten the quote or reduce Frame details"
    }
}

internal fun assertionPageJson(
    projectId: Project.Id,
    entityId: Entity.Id,
    limit: Int,
    result: AssertionRepository.ListResult,
): JsonObject {
    val revision = result.snapshot.revision
    if (result.assertions.isEmpty()) return assertionListJson(entityId, revision, emptyList(), null)
    val page = mutableListOf<JsonObject>()
    var accepted: JsonObject? = null
    for ((index, evidence) in result.assertions.take(limit).withIndex()) {
        page.add(evidence.toToolJson())
        val next = if (index + 1 < result.assertions.size) evidence.cursorAfter(projectId, entityId, revision) else null
        val candidate = assertionListJson(entityId, revision, page.toList(), next)
        if (!candidate.fitsToolPreview()) break
        accepted = candidate
    }
    return checkNotNull(accepted) { "Stored Assertion evidence is too large for one tool result" }
}

internal fun assertionSearchJson(result: AssertionSearchRepository.Result): JsonObject {
    fun body(matches: List<JsonObject>, truncated: Boolean) = buildJsonObject {
        put("revision", result.snapshot.revision)
        put("index_complete", result.indexComplete)
        put("matches", JsonArray(matches))
        put("result_truncated", truncated)
    }
    val matches = mutableListOf<JsonObject>()
    var response = body(emptyList(), false)
    for ((index, evidence) in result.assertions.withIndex()) {
        matches += evidence.toToolJson()
        val candidate = body(matches.toList(), index + 1 < result.assertions.size)
        if (!candidate.fitsToolPreview()) {
            check(matches.size > 1) { "Stored Assertion evidence is too large for a search result" }
            break
        }
        response = candidate
    }
    return response
}

private fun Assertion.Evidence.cursorAfter(projectId: Project.Id, entityId: Entity.Id, revision: Long) =
    AssertionApplicationService.Cursor(projectId, entityId, revision, AssertionRepository.Position(assertion.createdInRevision, assertion.id))

private fun assertionRecordedJson(revision: Long, evidence: JsonObject) = buildJsonObject {
    put("status", "recorded")
    put("revision", revision)
    put("evidence", evidence)
}

private fun assertionListJson(
    entityId: Entity.Id,
    revision: Long,
    evidence: List<JsonObject>,
    next: AssertionApplicationService.Cursor?,
) = buildJsonObject {
    put("entity_id", entityId.value)
    put("revision", revision)
    put("count", evidence.size)
    put("assertions", JsonArray(evidence))
    next?.let { cursor -> putJsonObject("next_cursor") {
        put("project_id", cursor.projectId.value)
        put("entity_id", cursor.entityId.value)
        put("revision", cursor.revision)
        put("after_revision", cursor.after.revision)
        put("after_assertion_id", cursor.after.assertionId.value)
    } }
}

private fun Assertion.Evidence.toToolJson() = buildJsonObject {
    putQuote(this@toToolJson)
    put("frame", frame.toToolJson())
    put("definition", definition.toToolJson())
}

internal fun Assertion.Evidence.toQuoteToolJson() = buildJsonObject { putQuote(this@toQuoteToolJson) }

private fun JsonObjectBuilder.putQuote(evidence: Assertion.Evidence) = with(evidence) {
    put("quote", quote)
    putJsonObject("assertion") {
        put("id", assertion.id.value)
        put("frame_id", assertion.frameId.value)
        put("created_in_revision", assertion.createdInRevision)
        put("source_anchor", assertion.sourceAnchor.toToolJson())
    }
    putJsonObject("source") {
        put("id", source.id.value)
        put("created_in_revision", source.createdInRevision)
        source.observedAt?.let { put("observed_at", it.toString()) }
        source.locator?.let { locator -> putJsonObject("locator") {
            put("kind", locator.kind)
            put("external_id", locator.externalId)
        } }
    }
}

internal fun Frame.toToolJson() = buildJsonObject {
    put("id", id.value)
    put("definition_id", definitionId.value)
    put("created_in_revision", createdInRevision)
    put("role_values", roleValues.toRoleValuesToolJson())
}

internal fun FrameDefinition.toToolJson() = buildJsonObject {
    put("id", id.value)
    put("name", name)
    put("description", description)
    put("created_in_revision", createdInRevision)
    putJsonObject("roles") { roles.values.forEach { put(it.id.value, it.description) } }
}

internal fun Map<FrameDefinition.Role.Id, List<Frame.RoleValue>>.toRoleValuesToolJson() = buildJsonObject {
    forEach { (role, values) -> put(role.value, JsonArray(values.map(Frame.RoleValue::toToolJson))) }
}

private fun Source.Anchor.toToolJson() = buildJsonObject {
    put("source_id", sourceId.value)
    put("start_offset", startOffset)
    put("end_offset", endOffset)
}
