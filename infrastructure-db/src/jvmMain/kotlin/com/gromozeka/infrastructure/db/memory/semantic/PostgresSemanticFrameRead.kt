package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameReadRepository
import com.gromozeka.domain.model.memory.semantic.FrameReadRepository.RoleFilter
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import java.sql.Connection
import java.sql.PreparedStatement

internal class PostgresSemanticFrameRead(private val connection: Connection) {
    fun search(snapshot: MemorySnapshot, exact: FrameReadRepository.Exact, limit: Int, after: Frame.Id?): FrameReadRepository.Result {
        val first = exact.filters.firstOrNull()
        val candidateTable = if (first == null) "semantic_memory_frames" else "semantic_memory_frame_role_values"
        val candidatePredicate = first?.sqlPredicate("requested") ?: "requested.definition_id = ?"
        val seek = if (after == null) "" else "AND requested.frame_id > ?"
        // Keep deduplication, ordering, and LIMIT in one SELECT so an ordered index scan can stop at the page boundary.
        val distinct = if (first == null) "" else "DISTINCT ON (requested.frame_id)"
        val definitionFilter = exact.definitionId?.takeIf { first != null }
        val otherFilters = exact.filters.drop(1)
        val frameConditions = buildString {
            if (definitionFilter != null) appendLine("AND f.definition_id = ?")
            for (filter in otherFilters) appendLine("""
                AND EXISTS (
                    SELECT 1 FROM semantic_memory_frame_role_values v
                    WHERE v.namespace = f.namespace AND v.frame_id = f.frame_id AND ${filter.sqlPredicate("v")}
                )
            """.trimIndent())
        }
        val headers = connection.prepareStatement("""
            WITH $FRAME_READ_SNAPSHOT
            SELECT $distinct requested.frame_id, visible.definition_id, visible.frame_revision
            FROM snapshot
            JOIN $candidateTable requested ON requested.namespace = snapshot.namespace AND $candidatePredicate $seek
            CROSS JOIN LATERAL (${visibleFrame(frameConditions)}) visible
            ORDER BY requested.frame_id
            LIMIT ?
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setLong(2, snapshot.revision)
            var index = 3
            if (first == null) statement.setString(index++, checkNotNull(exact.definitionId).value)
            else index = statement.bindFilter(index, first)
            after?.let { statement.setString(index++, it.value) }
            definitionFilter?.let { statement.setString(index++, it.value) }
            for (filter in otherFilters) index = statement.bindFilter(index, filter)
            statement.setInt(index, limit)
            statement.readHeaders(snapshot)
        }
        return FrameReadRepository.Result(snapshot, loadFrames(snapshot, headers))
    }

    fun get(snapshot: MemorySnapshot, ids: List<Frame.Id>, includeQuotes: Boolean): FrameReadRepository.Result {
        if (includeQuotes) {
            val limit = FrameReadRepository.MAX_QUOTES_PER_FRAME
            val evidenceByFrame = PostgresSemanticAssertionRecords(connection).loadActiveForFrames(snapshot, ids, limit + 1)
            val frames = ids.mapNotNull { id -> evidenceByFrame[id]?.let { evidence ->
                val first = evidence.first()
                FrameReadRepository.Entry(first.frame, first.definition, FrameReadRepository.QuoteSample(evidence.take(limit), evidence.size > limit))
            } }
            return FrameReadRepository.Result(snapshot, frames)
        }
        val headers = connection.prepareStatement("""
            WITH $FRAME_READ_SNAPSHOT
            SELECT requested.frame_id, visible.definition_id, visible.frame_revision
            FROM snapshot
            CROSS JOIN unnest(?::text[]) WITH ORDINALITY AS requested(frame_id, ord)
            CROSS JOIN LATERAL (${visibleFrame()}) visible
            ORDER BY requested.ord
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setLong(2, snapshot.revision)
            connection.createArrayOf("text", ids.map { it.value }.toTypedArray()).useSqlArray { array ->
                statement.setArray(3, array)
                statement.readHeaders(snapshot)
            }
        }
        return FrameReadRepository.Result(snapshot, loadFrames(snapshot, headers))
    }

    private fun loadFrames(snapshot: MemorySnapshot, headers: List<PostgresSemanticFrameContent.Header>): List<FrameReadRepository.Entry> {
        if (headers.isEmpty()) return emptyList()
        val content = PostgresSemanticFrameContent(connection)
        val definitions = content.loadDefinitions(snapshot, headers.mapTo(hashSetOf()) { it.definitionId })
        val roleValues = content.loadRoleValues(snapshot.namespace, headers.mapTo(hashSetOf()) { it.id })
        return headers.map { header ->
            FrameReadRepository.Entry(header.withRoleValues(roleValues.getValue(header.id)), definitions.getValue(header.definitionId))
        }
    }

    private fun PreparedStatement.readHeaders(snapshot: MemorySnapshot) = executeQuery().use { rows -> buildList {
        while (rows.next()) add(rows.toFrameHeader(snapshot.namespace))
    } }

    private fun visibleFrame(conditions: String = "") = """
        SELECT f.definition_id, f.created_in_revision AS frame_revision
        FROM semantic_memory_frames f
        WHERE f.namespace = snapshot.namespace AND f.frame_id = requested.frame_id
          AND f.created_in_revision <= snapshot.revision
          $conditions
          AND EXISTS (SELECT 1 $ACTIVE_ASSERTIONS_FOR_FRAME)
        LIMIT 1
    """.trimIndent()

    private fun RoleFilter.sqlPredicate(alias: String): String = buildString {
        append(when (value) {
            is Frame.RoleValue.EntityReference -> "$alias.entity_id = ?"
            is Frame.RoleValue.Text -> "$alias.text_value COLLATE \"C\" = ?"
            is Frame.RoleValue.Integer -> "$alias.integer_value = ?"
        })
        if (roleId != null) append(" AND $alias.role_id = ?")
    }

    private fun PreparedStatement.bindFilter(start: Int, filter: RoleFilter): Int {
        when (val value = filter.value) {
            is Frame.RoleValue.EntityReference -> setString(start, value.entityId.value)
            is Frame.RoleValue.Text -> setString(start, value.value)
            is Frame.RoleValue.Integer -> setLong(start, value.value)
        }
        var next = start + 1
        filter.roleId?.let { setString(next++, it.value) }
        return next
    }
}

internal const val FRAME_READ_SNAPSHOT = "snapshot AS (SELECT ?::text AS namespace, ?::bigint AS revision)"

internal const val ACTIVE_ASSERTIONS_FOR_FRAME = """
    FROM semantic_memory_assertions a
    WHERE a.namespace = snapshot.namespace AND a.frame_id = requested.frame_id
      AND a.created_in_revision <= snapshot.revision
      AND NOT EXISTS (
          SELECT 1 FROM semantic_memory_assertion_changes c
          WHERE c.namespace = a.namespace AND c.target_assertion_id = a.assertion_id
            AND c.created_in_revision <= snapshot.revision
      )
"""
