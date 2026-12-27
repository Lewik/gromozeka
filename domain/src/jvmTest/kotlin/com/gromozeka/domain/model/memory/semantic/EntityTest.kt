package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class EntityTest {
    private val namespace = MemoryNamespace("project:test")
    private val id = Entity.Id("entity:atlas")

    @Test
    fun `name changes preserve the Entity identity and cannot precede its creation`() {
        val old = state()
        val current = old.copy(canonicalName = "Atlas Lab", fromRevision = 3)
        assertEquals(old.entity, current.entity)
        assertEquals(3L, current.fromRevision)
        assertFailsWith<IllegalArgumentException> { old.copy(fromRevision = 0) }
    }

    @Test
    fun `rejects aliases that repeat canonical name ignoring case`() {
        assertFailsWith<IllegalArgumentException> { state(aliases = setOf("ATLAS")) }
    }

    @Test
    fun `rejects duplicate aliases ignoring case`() {
        assertFailsWith<IllegalArgumentException> { state(aliases = setOf("Atlas Lab", "ATLAS LAB")) }
    }

    @Test
    fun `rejects blank and untrimmed lookup names`() {
        assertFailsWith<IllegalArgumentException> { state(canonicalName = " ") }
        assertFailsWith<IllegalArgumentException> { state(canonicalName = " Atlas") }
        assertFailsWith<IllegalArgumentException> { state(canonicalName = "Atlas  Lab") }
        assertFailsWith<IllegalArgumentException> { state(aliases = setOf("Lab ")) }
    }

    @Test
    fun `name keys use full default folding without changing the saved label`() {
        val name = "Straße\u00A0ΟΣ\u202F\uD801\uDC00"
        assertEquals(name, state(canonicalName = name).canonicalName)
        assertEquals("strasse οσ \uD801\uDC28", name.entityNameKey())
        assertEquals("i\u0307pek", "İpek".entityNameKey())
        assertEquals("atlas lab", "\u0085Atlas\u202F\u2009Lab\u3000".entityNameKey())
    }

    @Test
    fun `time and exact revision cannot both select a snapshot`() {
        val now = Instant.parse("2026-12-24T00:00:00Z")
        assertFailsWith<IllegalArgumentException> { MemorySnapshot.Selection(revision = 0, knownAt = now) }
        assertFailsWith<IllegalArgumentException> { MemorySnapshot.Selection(revision = -1) }
    }

    private fun state(canonicalName: String = "Atlas", aliases: Set<String> = emptySet()) =
        Entity.State(Entity(namespace, id, createdInRevision = 1), canonicalName, aliases, fromRevision = 1,
            createdAt = Instant.parse("2026-12-24T00:00:00Z"))
}
