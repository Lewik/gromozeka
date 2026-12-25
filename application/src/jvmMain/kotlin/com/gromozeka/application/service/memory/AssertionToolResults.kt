package com.gromozeka.application.service.memory

import com.gromozeka.application.service.ConversationArtifactApplicationService.Companion.MAX_TOOL_PREVIEW_CHARACTERS
import com.gromozeka.application.service.memory.semantic.AssertionApplicationService
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.safeToolOutputText
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.Entity
import kotlinx.serialization.json.*

internal fun assertionRecordedJson(result: AssertionRepository.WriteResult): JsonObject =
    assertionRecordedJson(result.snapshot.revision, result.evidence.toToolJson())

internal fun Assertion.Evidence.requireToolResultFits(projectId: Project.Id) {
    val evidence = toToolJson()
    // Any of the populated Entities can be the query. Reserve room for the longest ID,
    // a continuation, and a later snapshot with more revision digits.
    val entityId = frame.roleValues.values.asSequence().flatten().maxBy {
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
    result: AssertionApplicationService.Read,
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

private fun JsonObject.fitsToolPreview() = toString().safeToolOutputText().length <= MAX_TOOL_PREVIEW_CHARACTERS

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
    put("quote", quote)
    putJsonObject("assertion") {
        put("id", assertion.id.value)
        put("frame_id", assertion.frameId.value)
        put("created_in_revision", assertion.createdInRevision)
        putJsonObject("source_anchor") {
            put("source_id", assertion.sourceAnchor.sourceId.value)
            put("start_offset", assertion.sourceAnchor.startOffset)
            put("end_offset", assertion.sourceAnchor.endOffset)
        }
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
    putJsonObject("frame") {
        put("id", frame.id.value)
        put("definition_id", frame.definitionId.value)
        put("created_in_revision", frame.createdInRevision)
        putJsonObject("role_values") {
            frame.roleValues.forEach { (role, ids) -> put(role.value, JsonArray(ids.map { JsonPrimitive(it.value) })) }
        }
    }
    putJsonObject("definition") {
        put("id", definition.id.value)
        put("name", definition.name)
        put("description", definition.description)
        put("created_in_revision", definition.createdInRevision)
        putJsonObject("roles") { definition.roles.values.forEach { put(it.id.value, it.description) } }
    }
}
