package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.MemoryRevision
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import java.sql.Connection
import kotlin.time.Instant

internal class PostgresSemanticRevisions(private val connection: Connection, private val namespace: MemoryNamespace) {
    fun find(selection: MemorySnapshot.Selection): MemoryRevision? {
        val condition = when {
            selection.revision != null -> "AND r.number = ?"
            selection.knownAt != null -> "AND r.recorded_at <= ? AND (u.undone_at IS NULL OR u.undone_at > ?)"
            else -> "AND u.undone_at IS NULL"
        }
        val order = if (selection.knownAt == null) "r.number DESC" else "r.recorded_at DESC, r.number DESC"
        return connection.prepareStatement("""
            SELECT r.number, r.recorded_at, r.actor_user_id, r.agent_definition_id, u.undone_at
            FROM semantic_memory_revisions r
            -- Seek by revision rather than scanning the bank by undone_at. Only an exact match counts.
            LEFT JOIN LATERAL (
                SELECT revision, undone_at FROM semantic_memory_revision_undos
                WHERE namespace = r.namespace AND revision <= r.number
                ORDER BY revision DESC LIMIT 1
            ) u ON u.revision = r.number
            WHERE r.namespace = ? $condition
            ORDER BY $order LIMIT 1
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            selection.revision?.let { statement.setLong(2, it) }
            selection.knownAt?.floorToSqlTimestamp()?.let {
                statement.setTimestamp(2, it)
                statement.setTimestamp(3, it)
            }
            statement.executeQuery().use { rows ->
                if (!rows.next()) null else {
                    // The selected revision was current at the cutoff, but its contents are no longer available.
                    require(rows.getTimestamp("undone_at") == null) { "Memory snapshot was permanently removed by Undo" }
                    MemoryRevision(
                        namespace, rows.getLong("number"), rows.getTimestamp("recorded_at").toKotlinInstant(),
                        User.Id(rows.getString("actor_user_id")), rows.getString("agent_definition_id")?.let(AgentDefinition::Id),
                    )
                }
            }
        }
    }

    fun next(now: Instant, actor: MemoryRevision.Actor): MemoryRevision {
        val timeline = timeline(now)
        return MemoryRevision(namespace, Math.addExact(timeline.lastNumber, 1), timeline.eventTime, actor.userId, actor.agentDefinitionId)
    }

    fun publish(revision: MemoryRevision) {
        check(revision.namespace == namespace)
        connection.prepareStatement("""
            INSERT INTO semantic_memory_revisions (namespace, number, recorded_at, actor_user_id, agent_definition_id)
            VALUES (?, ?, ?, ?, ?)
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setLong(2, revision.number)
            statement.setTimestamp(3, revision.recordedAt.floorToSqlTimestamp())
            statement.setString(4, revision.actorUserId.value)
            statement.setString(5, revision.agentDefinitionId?.value)
            check(statement.executeUpdate() == 1) { "Memory publication must insert one revision" }
        }
    }

    fun markUndone(expected: MemorySnapshot, now: Instant, actor: MemoryRevision.Actor) {
        check(expected.namespace == namespace && expected.revision > 0)
        val timeline = timeline(now)
        connection.prepareStatement("""
            INSERT INTO semantic_memory_revision_undos (namespace, revision, undone_at, actor_user_id, agent_definition_id)
            VALUES (?, ?, ?, ?, ?)
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            statement.setLong(2, expected.revision)
            statement.setTimestamp(3, timeline.eventTime.floorToSqlTimestamp())
            statement.setString(4, actor.userId.value)
            statement.setString(5, actor.agentDefinitionId?.value)
            check(statement.executeUpdate() == 1) { "Undo must invalidate one revision" }
        }
    }

    private fun timeline(now: Instant): Timeline = connection.prepareStatement("""
        WITH bank AS (SELECT ?::text AS namespace)
        SELECT COALESCE(r.number, 0) AS number, GREATEST(r.recorded_at, u.undone_at) AS last_activity_at
        FROM bank
        LEFT JOIN LATERAL (
            SELECT number, recorded_at FROM semantic_memory_revisions
            WHERE namespace = bank.namespace ORDER BY number DESC LIMIT 1
        ) r ON TRUE
        LEFT JOIN LATERAL (
            SELECT undone_at FROM semantic_memory_revision_undos
            WHERE namespace = bank.namespace ORDER BY undone_at DESC LIMIT 1
        ) u ON TRUE
    """.trimIndent()).use { statement ->
        statement.setString(1, namespace.value)
        statement.executeQuery().use { rows ->
            check(rows.next())
            val lastActivity = rows.getTimestamp("last_activity_at")?.toKotlinInstant()
            // Undone revisions still reserve their number and time, even if the server clock moves backward.
            Timeline(rows.getLong("number"), lastActivity?.let { maxOf(it, now) } ?: now)
        }
    }

    private data class Timeline(val lastNumber: Long, val eventTime: Instant)
}
