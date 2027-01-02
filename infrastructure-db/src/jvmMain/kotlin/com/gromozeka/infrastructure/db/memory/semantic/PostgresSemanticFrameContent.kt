package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import java.sql.Connection
import java.sql.ResultSet
import kotlinx.serialization.json.Json

internal class PostgresSemanticFrameContent(private val connection: Connection) {
    fun find(snapshot: MemorySnapshot, id: Frame.Id): Frame? {
        val header = connection.prepareStatement("""
            SELECT frame_id, definition_id, created_in_revision AS frame_revision
            FROM semantic_memory_frames WHERE namespace = ? AND frame_id = ? AND created_in_revision <= ?
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setString(2, id.value)
            statement.setLong(3, snapshot.revision)
            statement.executeQuery().use { rows -> if (rows.next()) rows.toFrameHeader(snapshot.namespace) else null }
        } ?: return null
        return header.withRoleValues(loadRoleValues(snapshot.namespace, setOf(id)).getValue(id))
    }

    fun searchDefinitions(snapshot: MemorySnapshot, name: String, limit: Int): List<FrameDefinition> {
        val ids = connection.prepareStatement("""
            SELECT definition_id FROM semantic_memory_frame_definitions
            WHERE namespace = ? AND name COLLATE "C" = ? AND created_in_revision <= ?
            ORDER BY created_in_revision, definition_id LIMIT ?
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setString(2, name)
            statement.setLong(3, snapshot.revision)
            statement.setInt(4, limit)
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(FrameDefinition.Id(rows.getString(1)))
            } }
        }
        if (ids.isEmpty()) return emptyList()
        val definitions = loadDefinitions(snapshot, ids.toSet())
        return ids.map(definitions::getValue)
    }

    fun loadDefinitions(snapshot: MemorySnapshot, ids: Set<FrameDefinition.Id>): Map<FrameDefinition.Id, FrameDefinition> =
        connection.prepareStatement("""
            SELECT d.definition_id, d.name, d.description, d.created_in_revision, roles.role_descriptions
            FROM unnest(?::text[]) AS ids(definition_id)
            CROSS JOIN LATERAL (
                SELECT namespace, definition_id, name, description, created_in_revision
                FROM semantic_memory_frame_definitions d
                WHERE d.namespace = ? AND d.definition_id = ids.definition_id AND d.created_in_revision <= ?
                LIMIT 1
            ) d
            CROSS JOIN LATERAL (
                SELECT jsonb_object_agg(r.role_id, r.description) AS role_descriptions
                FROM semantic_memory_frame_definition_roles r
                WHERE r.namespace = d.namespace AND r.definition_id = d.definition_id
            ) roles
        """.trimIndent()).use { statement ->
            statement.setString(2, snapshot.namespace.value)
            statement.setLong(3, snapshot.revision)
            connection.createArrayOf("text", ids.map { it.value }.toTypedArray()).useSqlArray { values ->
                statement.setArray(1, values)
                statement.executeQuery().use { rows -> buildMap {
                    while (rows.next()) {
                        val id = FrameDefinition.Id(rows.getString("definition_id"))
                        val encoded = checkNotNull(rows.getString("role_descriptions")) { "A published FrameDefinition has no roles" }
                        val roles = Json.decodeFromString<Map<String, String>>(encoded).map { (role, description) ->
                            FrameDefinition.Role(FrameDefinition.Role.Id(role), description)
                        }.associateBy(FrameDefinition.Role::id)
                        put(id, FrameDefinition(snapshot.namespace, id, rows.getString("name"), rows.getString("description"),
                            roles, rows.getLong("created_in_revision")))
                    }
                } }
            }
        }

    fun loadRoleValues(namespace: MemoryNamespace, ids: Set<Frame.Id>): Map<Frame.Id, Map<FrameDefinition.Role.Id, List<Frame.RoleValue>>> =
        connection.prepareStatement("""
            SELECT ids.frame_id, v.role_id, v.entity_id, v.text_value, v.integer_value
            FROM unnest(?::text[]) AS ids(frame_id)
            CROSS JOIN LATERAL (
                SELECT v.role_id, v.ordinal, v.entity_id, v.text_value, v.integer_value
                FROM semantic_memory_frame_role_values v
                WHERE v.namespace = ? AND v.frame_id = ids.frame_id
                ORDER BY v.role_id, v.ordinal
                LIMIT ${FrameDefinition.MAX_ROLES * Frame.MAX_VALUES_PER_ROLE + 1}
            ) v
            ORDER BY ids.frame_id, v.role_id, v.ordinal
        """.trimIndent()).use { statement ->
            statement.setString(2, namespace.value)
            connection.createArrayOf("text", ids.map { it.value }.toTypedArray()).useSqlArray { values ->
                statement.setArray(1, values)
                statement.executeQuery().use { rows ->
                    val grouped = linkedMapOf<Frame.Id, MutableMap<FrameDefinition.Role.Id, MutableList<Frame.RoleValue>>>()
                    while (rows.next()) {
                        val frameId = Frame.Id(rows.getString("frame_id"))
                        val roleId = FrameDefinition.Role.Id(rows.getString("role_id"))
                        grouped.getOrPut(frameId) { linkedMapOf() }.getOrPut(roleId) { mutableListOf() }
                            .add(rows.toRoleValue())
                    }
                    grouped
                }
            }
        }

    private fun ResultSet.toRoleValue(): Frame.RoleValue {
        getString("entity_id")?.let { return Frame.RoleValue.EntityReference(Entity.Id(it)) }
        getString("text_value")?.let { return Frame.RoleValue.Text(it) }
        val integer = getLong("integer_value")
        check(!wasNull()) { "A published Frame role value must have a value" }
        return Frame.RoleValue.Integer(integer)
    }

    data class Header(
        val namespace: MemoryNamespace, val id: Frame.Id, val definitionId: FrameDefinition.Id, val revision: Long,
    ) {
        fun withRoleValues(values: Map<FrameDefinition.Role.Id, List<Frame.RoleValue>>) = Frame(namespace, id, definitionId, values, revision)
    }
}

internal fun ResultSet.toFrameHeader(namespace: MemoryNamespace) = PostgresSemanticFrameContent.Header(
    namespace, Frame.Id(getString("frame_id")), FrameDefinition.Id(getString("definition_id")), getLong("frame_revision"),
)
