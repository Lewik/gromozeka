package com.gromozeka.infrastructure.db.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.AssertionRepository
import com.gromozeka.domain.model.memory.semantic.DuplicateMemoryRecordException
import com.gromozeka.domain.model.memory.semantic.DuplicateMemoryRecordException.RecordType
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.model.memory.semantic.Source
import com.gromozeka.shared.uuid.uuid7
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class PostgresSemanticAssertionRecords(private val connection: Connection) {
    fun prepare(head: MemorySnapshot, revision: Long, recording: AssertionRepository.Recording): Assertion.Evidence {
        val (source, anchor) = prepareExcerpt(head, revision, AssertionRepository.ExcerptInput(recording.source, recording.anchor))
        val (frame, definition) = when (val input = recording.frame) {
            is AssertionRepository.FrameInput.Existing -> {
                val existing = requireNotNull(findFrame(head, input.id)) { "Frame not found in this memory bank" }
                existing to loadDefinitions(head, setOf(existing.definitionId)).getValue(existing.definitionId)
            }
            is AssertionRepository.FrameInput.New -> {
                val schema = when (val selected = input.definition) {
                    is AssertionRepository.DefinitionInput.Existing -> requireNotNull(loadDefinitions(head, setOf(selected.id))[selected.id]) {
                        "FrameDefinition not found in this memory bank"
                    }
                    is AssertionRepository.DefinitionInput.New -> FrameDefinition(
                        head.namespace, FrameDefinition.Id("frame-definition:${uuid7()}"),
                        selected.name, selected.description, selected.roles, revision,
                    )
                }
                val created = Frame(head.namespace, Frame.Id("frame:${uuid7()}"), schema.id, input.roleValues, revision)
                created.requireDefinedRoles(schema)
                requireEntities(head, created.referencedEntityIds)
                created to schema
            }
        }
        return Assertion.Evidence(
            Assertion(head.namespace, Assertion.Id("assertion:${uuid7()}"), frame.id, anchor, revision),
            frame, definition, source,
        )
    }

    fun prepareExcerpt(
        head: MemorySnapshot,
        revision: Long,
        excerpt: AssertionRepository.ExcerptInput,
    ): PreparedExcerpt {
        val source = when (val input = excerpt.source) {
            is AssertionRepository.SourceInput.Existing -> requireNotNull(findSource(head, input.id)) {
                "Source not found in this memory bank"
            }
            is AssertionRepository.SourceInput.New -> Source(
                head.namespace, Source.Id("source:${uuid7()}"), input.content, input.locator,
                input.observedAt?.floorToSqlTimestamp()?.toKotlinInstant(), revision,
            )
        }
        val anchor = when (val input = excerpt.anchor) {
            is AssertionRepository.AnchorInput.Quote -> Source.Anchor.forQuote(source, input.text)
            is AssertionRepository.AnchorInput.Range -> Source.Anchor(source.id, input.startOffset, input.endOffset)
        }
        anchor.excerpt(source)
        return PreparedExcerpt(source, anchor)
    }

    fun rejectDuplicateEvidence(head: MemorySnapshot, evidence: Assertion.Evidence) {
        val (assertion, frame, definition, source) = evidence
        rejectDuplicateSource(head, source)
        when {
            definition.createdInRevision > head.revision -> matchingDefinitionId(head, definition)?.let {
                throw DuplicateMemoryRecordException(head, RecordType.FRAME_DEFINITION, it.value)
            }
            frame.createdInRevision > head.revision -> matchingFrameId(head, frame)?.let {
                throw DuplicateMemoryRecordException(head, RecordType.FRAME, it.value)
            }
            source.createdInRevision <= head.revision -> activeAssertionId(head, assertion)?.let {
                throw DuplicateMemoryRecordException(head, RecordType.ASSERTION, it)
            }
        }
    }

    fun rejectDuplicateSource(head: MemorySnapshot, source: Source) {
        if (source.createdInRevision <= head.revision) return
        val existingId = selectIds("""
            SELECT source_id FROM semantic_memory_sources
            WHERE namespace = ? AND created_in_revision <= ? AND content COLLATE "C" = ?
                AND locator_kind COLLATE "C" IS NOT DISTINCT FROM ?
                AND locator_external_id COLLATE "C" IS NOT DISTINCT FROM ?
                AND observed_at IS NOT DISTINCT FROM ?
            ORDER BY created_in_revision, source_id LIMIT 1
        """) {
            setString(1, head.namespace.value)
            setLong(2, head.revision)
            setString(3, source.content)
            setString(4, source.locator?.kind)
            setString(5, source.locator?.externalId)
            setTimestamp(6, source.observedAt?.floorToSqlTimestamp())
        }.singleOrNull()
        if (existingId != null) throw DuplicateMemoryRecordException(head, RecordType.SOURCE, existingId)
    }

    fun insert(evidence: Assertion.Evidence) {
        val (assertion, frame, definition, source) = evidence
        val revision = assertion.createdInRevision
        if (source.createdInRevision == revision) insertSource(source)
        if (definition.createdInRevision == revision) insertDefinition(definition)
        if (frame.createdInRevision == revision) insertFrame(frame)
        insert("""
            INSERT INTO semantic_memory_assertions (
                namespace, assertion_id, frame_id, source_id, start_offset, end_offset, created_in_revision
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
        """) {
            setString(1, assertion.namespace.value)
            setString(2, assertion.id.value)
            setString(3, assertion.frameId.value)
            setString(4, assertion.sourceAnchor.sourceId.value)
            setInt(5, assertion.sourceAnchor.startOffset)
            setInt(6, assertion.sourceAnchor.endOffset)
            setLong(7, revision)
        }
    }

    fun changeFor(head: MemorySnapshot, target: Assertion.Id): Assertion.Change? = connection.prepareStatement("""
        SELECT c.created_in_revision, c.replacement_assertion_id, c.source_id, c.start_offset, c.end_offset
        FROM semantic_memory_assertions a
        LEFT JOIN semantic_memory_assertion_changes c
          ON c.namespace = a.namespace AND c.target_assertion_id = a.assertion_id
        WHERE a.namespace = ? AND a.assertion_id = ? AND a.created_in_revision <= ?
    """.trimIndent()).use { statement ->
        statement.setString(1, head.namespace.value)
        statement.setString(2, target.value)
        statement.setLong(3, head.revision)
        statement.executeQuery().use { rows ->
            require(rows.next()) { "Assertion not found in this memory bank" }
            val revision = rows.getLong("created_in_revision")
            if (rows.wasNull()) null else Assertion.Change(
                head.namespace, target, revision,
                replacementAssertionId = rows.getString("replacement_assertion_id")?.let(Assertion::Id),
                sourceAnchor = rows.getString("source_id")?.let { sourceId ->
                    Source.Anchor(Source.Id(sourceId), rows.getInt("start_offset"), rows.getInt("end_offset"))
                },
            )
        }
    }

    fun insertChange(change: Assertion.Change, excerpt: PreparedExcerpt?) {
        check(change.sourceAnchor == excerpt?.anchor && (excerpt == null || excerpt.source.namespace == change.namespace)) {
            "Assertion change must use its prepared evidence"
        }
        if (excerpt != null && excerpt.source.createdInRevision == change.createdInRevision) insertSource(excerpt.source)
        insert("""
            INSERT INTO semantic_memory_assertion_changes (
                namespace, target_assertion_id, created_in_revision, replacement_assertion_id, source_id, start_offset, end_offset
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
        """) {
            setString(1, change.namespace.value)
            setString(2, change.targetAssertionId.value)
            setLong(3, change.createdInRevision)
            setString(4, change.replacementAssertionId?.value)
            setString(5, change.sourceAnchor?.sourceId?.value)
            setObject(6, change.sourceAnchor?.startOffset, Types.INTEGER)
            setObject(7, change.sourceAnchor?.endOffset, Types.INTEGER)
        }
    }

    data class PreparedExcerpt(val source: Source, val anchor: Source.Anchor)

    fun list(
        snapshot: MemorySnapshot,
        entityId: Entity.Id,
        limit: Int,
        after: AssertionRepository.Position?,
    ): List<Assertion.Evidence> {
        require(after == null || after.revision <= snapshot.revision) { "Assertion cursor is newer than the snapshot" }
        val seek = if (after == null) "" else "AND (a.created_in_revision, a.assertion_id) < (?, ?)"
        val hits = connection.prepareStatement("""
            SELECT a.assertion_id, a.start_offset, a.end_offset, a.created_in_revision AS assertion_revision,
                   f.frame_id, f.definition_id, f.created_in_revision AS frame_revision,
                   s.source_id, s.content, s.locator_kind, s.locator_external_id, s.observed_at,
                   s.created_in_revision AS source_revision
            FROM semantic_memory_assertions a
            JOIN semantic_memory_frames f USING (namespace, frame_id)
            JOIN semantic_memory_sources s USING (namespace, source_id)
            WHERE a.namespace = ? AND a.created_in_revision <= ? AND NOT EXISTS (
                SELECT 1 FROM semantic_memory_assertion_changes c
                WHERE c.namespace = a.namespace AND c.target_assertion_id = a.assertion_id AND c.created_in_revision <= ?
            ) AND EXISTS (
                SELECT 1 FROM semantic_memory_frame_role_values v
                WHERE v.namespace = a.namespace AND v.frame_id = a.frame_id AND v.entity_id = ?
            ) $seek
            ORDER BY a.created_in_revision DESC, a.assertion_id DESC
            LIMIT ?
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setLong(2, snapshot.revision)
            statement.setLong(3, snapshot.revision)
            statement.setString(4, entityId.value)
            if (after == null) {
                statement.setInt(5, limit)
            } else {
                statement.setLong(5, after.revision)
                statement.setString(6, after.assertionId.value)
                statement.setInt(7, limit)
            }
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) {
                    val source = rows.toSource(snapshot.namespace)
                    val frame = rows.toFrameHeader(snapshot.namespace)
                    val assertion = Assertion(snapshot.namespace, Assertion.Id(rows.getString("assertion_id")), frame.id,
                        Source.Anchor(source.id, rows.getInt("start_offset"), rows.getInt("end_offset")),
                        rows.getLong("assertion_revision"))
                    add(AssertionRow(assertion, frame, source))
                }
            } }
        }
        if (hits.isEmpty()) return emptyList()
        val definitions = loadDefinitions(snapshot, hits.mapTo(hashSetOf()) { it.frame.definitionId })
        val roleValues = loadRoleValues(snapshot.namespace, hits.mapTo(hashSetOf()) { it.frame.id })
        return hits.map { (assertion, frame, source) ->
            Assertion.Evidence(assertion, frame.withRoleValues(roleValues.getValue(frame.id)),
                definitions.getValue(frame.definitionId), source)
        }
    }

    private fun findSource(snapshot: MemorySnapshot, id: Source.Id): Source? = connection.prepareStatement("""
        SELECT source_id, content, locator_kind, locator_external_id, observed_at, created_in_revision AS source_revision
        FROM semantic_memory_sources WHERE namespace = ? AND source_id = ? AND created_in_revision <= ?
    """.trimIndent()).use { statement ->
        statement.setString(1, snapshot.namespace.value)
        statement.setString(2, id.value)
        statement.setLong(3, snapshot.revision)
        statement.executeQuery().use { rows -> if (rows.next()) rows.toSource(snapshot.namespace) else null }
    }

    private fun findFrame(snapshot: MemorySnapshot, id: Frame.Id): Frame? {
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

    private fun requireEntities(snapshot: MemorySnapshot, ids: Set<Entity.Id>) {
        val found = connection.prepareStatement("""
            SELECT entity_id FROM semantic_memory_entities
            WHERE namespace = ? AND created_in_revision <= ? AND entity_id = ANY (?)
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setLong(2, snapshot.revision)
            connection.createArrayOf("text", ids.map { it.value }.toTypedArray()).useSqlArray { values ->
                statement.setArray(3, values)
                statement.executeQuery().use { rows -> buildSet { while (rows.next()) add(Entity.Id(rows.getString(1))) } }
            }
        }
        require(found == ids) { "One or more Frame role Entities were not found in this memory bank" }
    }

    private fun loadDefinitions(snapshot: MemorySnapshot, ids: Set<FrameDefinition.Id>): Map<FrameDefinition.Id, FrameDefinition> =
        connection.prepareStatement("""
            SELECT d.definition_id, d.name, d.description, d.created_in_revision,
                   jsonb_object_agg(r.role_id, r.description) FILTER (WHERE r.role_id IS NOT NULL) AS role_descriptions
            FROM semantic_memory_frame_definitions d
            LEFT JOIN semantic_memory_frame_definition_roles r USING (namespace, definition_id)
            WHERE d.namespace = ? AND d.created_in_revision <= ? AND d.definition_id = ANY (?)
            GROUP BY d.namespace, d.definition_id
        """.trimIndent()).use { statement ->
            statement.setString(1, snapshot.namespace.value)
            statement.setLong(2, snapshot.revision)
            connection.createArrayOf("text", ids.map { it.value }.toTypedArray()).useSqlArray { values ->
                statement.setArray(3, values)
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

    private fun loadRoleValues(namespace: MemoryNamespace, ids: Set<Frame.Id>): Map<Frame.Id, Map<FrameDefinition.Role.Id, List<Frame.RoleValue>>> =
        connection.prepareStatement("""
            SELECT frame_id, role_id, entity_id, text_value, integer_value FROM semantic_memory_frame_role_values
            WHERE namespace = ? AND frame_id = ANY (?) ORDER BY frame_id, role_id, ordinal
        """.trimIndent()).use { statement ->
            statement.setString(1, namespace.value)
            connection.createArrayOf("text", ids.map { it.value }.toTypedArray()).useSqlArray { values ->
                statement.setArray(2, values)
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

    private fun matchingDefinitionId(head: MemorySnapshot, definition: FrameDefinition): FrameDefinition.Id? {
        val candidates = selectIds("""
            SELECT definition_id FROM semantic_memory_frame_definitions
            WHERE namespace = ? AND created_in_revision <= ? AND name COLLATE "C" = ? AND description COLLATE "C" = ?
            ORDER BY created_in_revision, definition_id
        """) {
            setString(1, head.namespace.value)
            setLong(2, head.revision)
            setString(3, definition.name)
            setString(4, definition.description)
        }.mapTo(linkedSetOf(), FrameDefinition::Id)
        if (candidates.isEmpty()) return null
        val definitions = loadDefinitions(head, candidates)
        return candidates.firstOrNull { definitions.getValue(it).roles == definition.roles }
    }

    private fun matchingFrameId(head: MemorySnapshot, frame: Frame): Frame.Id? = selectIds("""
        WITH requested AS MATERIALIZED (
            SELECT semantic_memory_frame_content_key(?, ?::jsonb) AS content_key
        )
        SELECT f.frame_id FROM semantic_memory_frames f
        WHERE f.namespace = ? AND f.created_in_revision <= ?
            AND f.content_fingerprint = (SELECT sha256(content_key) FROM requested)
            AND semantic_memory_stored_frame_content_key(f.namespace, f.frame_id, f.definition_id) = (SELECT content_key FROM requested)
        ORDER BY f.created_in_revision, f.frame_id LIMIT 1
    """) {
        setFrameContent(1, frame)
        setString(3, head.namespace.value)
        setLong(4, head.revision)
    }.singleOrNull()?.let(Frame::Id)

    private fun PreparedStatement.setFrameContent(startIndex: Int, frame: Frame) {
        setString(startIndex, frame.definitionId.value)
        val roleRows = buildJsonArray {
            frame.roleValues.forEach { (role, values) ->
                values.forEachIndexed { ordinal, value ->
                    add(buildJsonObject {
                        put("role_id", role.value)
                        put("ordinal", ordinal)
                        when (value) {
                            is Frame.RoleValue.EntityReference -> put("entity_id", value.entityId.value)
                            is Frame.RoleValue.Text -> put("text_value", value.value)
                            is Frame.RoleValue.Integer -> put("integer_value", value.value)
                        }
                    })
                }
            }
        }
        setString(startIndex + 1, roleRows.toString())
    }

    private fun activeAssertionId(head: MemorySnapshot, assertion: Assertion): String? = selectIds("""
        SELECT a.assertion_id FROM semantic_memory_assertions a
        WHERE a.namespace = ? AND a.created_in_revision <= ? AND a.frame_id = ?
            AND a.source_id = ? AND a.start_offset = ? AND a.end_offset = ? AND NOT EXISTS (
                SELECT 1 FROM semantic_memory_assertion_changes c
                WHERE c.namespace = a.namespace AND c.target_assertion_id = a.assertion_id AND c.created_in_revision <= ?
            )
        ORDER BY a.created_in_revision, a.assertion_id LIMIT 1
    """) {
        setString(1, head.namespace.value)
        setLong(2, head.revision)
        setString(3, assertion.frameId.value)
        setString(4, assertion.sourceAnchor.sourceId.value)
        setInt(5, assertion.sourceAnchor.startOffset)
        setInt(6, assertion.sourceAnchor.endOffset)
        setLong(7, head.revision)
    }.singleOrNull()

    private fun selectIds(sql: String, bind: PreparedStatement.() -> Unit): List<String> =
        connection.prepareStatement(sql.trimIndent()).use { statement ->
            statement.bind()
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }

    private fun insertSource(source: Source) = insert("""
        INSERT INTO semantic_memory_sources (
            namespace, source_id, content, locator_kind, locator_external_id, observed_at, created_in_revision
        ) VALUES (?, ?, ?, ?, ?, ?, ?)
    """) {
        setString(1, source.namespace.value)
        setString(2, source.id.value)
        setString(3, source.content)
        setString(4, source.locator?.kind)
        setString(5, source.locator?.externalId)
        setTimestamp(6, source.observedAt?.floorToSqlTimestamp())
        setLong(7, source.createdInRevision)
    }

    private fun insertDefinition(definition: FrameDefinition) {
        insert("""
            INSERT INTO semantic_memory_frame_definitions (namespace, definition_id, name, description, created_in_revision)
            VALUES (?, ?, ?, ?, ?)
        """) {
            setString(1, definition.namespace.value)
            setString(2, definition.id.value)
            setString(3, definition.name)
            setString(4, definition.description)
            setLong(5, definition.createdInRevision)
        }
        connection.prepareStatement("""
            INSERT INTO semantic_memory_frame_definition_roles (namespace, definition_id, role_id, description) VALUES (?, ?, ?, ?)
        """.trimIndent()).use { statement ->
            definition.roles.values.forEach { role ->
                statement.setString(1, definition.namespace.value)
                statement.setString(2, definition.id.value)
                statement.setString(3, role.id.value)
                statement.setString(4, role.description)
                statement.addBatch()
            }
            statement.insertBatch(definition.roles.size)
        }
    }

    private fun insertFrame(frame: Frame) {
        insert("""
            INSERT INTO semantic_memory_frames (namespace, frame_id, definition_id, created_in_revision, content_fingerprint)
            VALUES (?, ?, ?, ?, sha256(semantic_memory_frame_content_key(?, ?::jsonb)))
        """) {
            setString(1, frame.namespace.value)
            setString(2, frame.id.value)
            setString(3, frame.definitionId.value)
            setLong(4, frame.createdInRevision)
            setFrameContent(5, frame)
        }
        connection.prepareStatement("""
            INSERT INTO semantic_memory_frame_role_values (
                namespace, frame_id, definition_id, role_id, ordinal, entity_id, text_value, integer_value
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()).use { statement ->
            frame.roleValues.forEach { (role, values) ->
                values.forEachIndexed { ordinal, value ->
                    statement.setString(1, frame.namespace.value)
                    statement.setString(2, frame.id.value)
                    statement.setString(3, frame.definitionId.value)
                    statement.setString(4, role.value)
                    statement.setInt(5, ordinal)
                    statement.setString(6, (value as? Frame.RoleValue.EntityReference)?.entityId?.value)
                    statement.setString(7, (value as? Frame.RoleValue.Text)?.value)
                    statement.setObject(8, (value as? Frame.RoleValue.Integer)?.value, Types.BIGINT)
                    statement.addBatch()
                }
            }
            statement.insertBatch(frame.roleValues.values.sumOf { it.size })
        }
    }

    private fun insert(sql: String, bind: PreparedStatement.() -> Unit) {
        connection.prepareStatement(sql.trimIndent()).use {
            it.bind()
            check(it.executeUpdate() == 1) { "Expected one semantic memory record to be inserted" }
        }
    }

    private fun PreparedStatement.insertBatch(expected: Int) {
        val counts = executeBatch()
        check(counts.size == expected && counts.all { it == 1 || it == java.sql.Statement.SUCCESS_NO_INFO }) {
            "Expected $expected semantic memory records to be inserted"
        }
    }

    private fun ResultSet.toSource(namespace: MemoryNamespace): Source = Source(
        namespace, Source.Id(getString("source_id")), getString("content"),
        getString("locator_kind")?.let { Source.Locator(it, checkNotNull(getString("locator_external_id"))) },
        getTimestamp("observed_at")?.toKotlinInstant(), getLong("source_revision"),
    )

    private fun ResultSet.toRoleValue(): Frame.RoleValue {
        getString("entity_id")?.let { return Frame.RoleValue.EntityReference(Entity.Id(it)) }
        getString("text_value")?.let { return Frame.RoleValue.Text(it) }
        val integer = getLong("integer_value")
        check(!wasNull()) { "A published Frame role value must have a value" }
        return Frame.RoleValue.Integer(integer)
    }

    private fun ResultSet.toFrameHeader(namespace: MemoryNamespace) = FrameHeader(
        namespace, Frame.Id(getString("frame_id")), FrameDefinition.Id(getString("definition_id")), getLong("frame_revision"),
    )

    private data class AssertionRow(val assertion: Assertion, val frame: FrameHeader, val source: Source)

    private data class FrameHeader(
        val namespace: MemoryNamespace, val id: Frame.Id, val definitionId: FrameDefinition.Id, val revision: Long,
    ) {
        fun withRoleValues(values: Map<FrameDefinition.Role.Id, List<Frame.RoleValue>>) = Frame(namespace, id, definitionId, values, revision)
    }
}
