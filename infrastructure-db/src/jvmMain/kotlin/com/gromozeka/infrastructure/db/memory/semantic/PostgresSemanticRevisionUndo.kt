package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import java.sql.Connection

internal fun Connection.removeRevisionContents(snapshot: MemorySnapshot) {
    var affected = 0L
    for (sql in undoRevisionContentsSql) {
        prepareStatement(sql).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setLong(2, snapshot.revision)
            affected += statement.executeUpdate()
        }
    }
    check(affected > 0) { "A live revision must contain records to undo" }
}

// Remove FK dependents first. Delete new Entity names before reopening the prior ones.
private val undoRevisionContentsSql = listOf(
    "DELETE FROM semantic_memory_assertion_changes WHERE namespace = ? AND created_in_revision = ?",
    "DELETE FROM semantic_memory_assertions WHERE namespace = ? AND created_in_revision = ?",
    "UPDATE semantic_memory_entity_assertions SET to_revision = NULL WHERE namespace = ? AND to_revision = ?",
    """
        DELETE FROM semantic_memory_frame_role_values v USING semantic_memory_frames f
        WHERE v.namespace = f.namespace AND v.frame_id = f.frame_id AND f.namespace = ? AND f.created_in_revision = ?
    """.trimIndent(),
    "DELETE FROM semantic_memory_frames WHERE namespace = ? AND created_in_revision = ?",
    """
        DELETE FROM semantic_memory_frame_definition_roles r USING semantic_memory_frame_definitions d
        WHERE r.namespace = d.namespace AND r.definition_id = d.definition_id AND d.namespace = ? AND d.created_in_revision = ?
    """.trimIndent(),
    "DELETE FROM semantic_memory_frame_definitions WHERE namespace = ? AND created_in_revision = ?",
    "DELETE FROM semantic_memory_sources WHERE namespace = ? AND created_in_revision = ?",
    "DELETE FROM semantic_memory_entity_names WHERE namespace = ? AND from_revision = ?",
    "UPDATE semantic_memory_entity_names SET to_revision = NULL WHERE namespace = ? AND to_revision = ?",
    "DELETE FROM semantic_memory_entities WHERE namespace = ? AND created_in_revision = ?",
)
