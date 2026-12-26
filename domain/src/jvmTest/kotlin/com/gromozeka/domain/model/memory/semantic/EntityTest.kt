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
    fun `name versions can start on different bank revisions without changing the identity`() {
        val entity = Entity(namespace, id, createdInRevision = 1)
        val old = version().copy(toRevision = 3)
        val current = version(canonicalName = "Atlas Lab").copy(fromRevision = 3)

        assertEquals(entity.id, old.entityId)
        assertEquals(entity.id, current.entityId)
        assertEquals(old.toRevision, current.fromRevision)
    }

    @Test
    fun `name visibility cannot be empty or reversed`() {
        assertFailsWith<IllegalArgumentException> { version().copy(fromRevision = 0) }
        assertFailsWith<IllegalArgumentException> { version().copy(toRevision = 1) }
        assertFailsWith<IllegalArgumentException> { version().copy(toRevision = 0) }
    }

    @Test
    fun `rejects aliases that repeat canonical name ignoring case`() {
        assertFailsWith<IllegalArgumentException> { version(aliases = setOf("ATLAS")) }
    }

    @Test
    fun `rejects duplicate aliases ignoring case`() {
        assertFailsWith<IllegalArgumentException> { version(aliases = setOf("Atlas Lab", "ATLAS LAB")) }
    }

    @Test
    fun `rejects blank and untrimmed lookup names`() {
        assertFailsWith<IllegalArgumentException> { version(canonicalName = " ") }
        assertFailsWith<IllegalArgumentException> { version(canonicalName = " Atlas") }
        assertFailsWith<IllegalArgumentException> { version(canonicalName = "Atlas  Lab") }
        assertFailsWith<IllegalArgumentException> { version(aliases = setOf("Lab ")) }
    }

    @Test
    fun `name keys use full default folding without changing the saved label`() {
        val name = "Straße\u00A0ΟΣ\u202F\uD801\uDC00"
        assertEquals(name, version(canonicalName = name).canonicalName)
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

    private fun version(canonicalName: String = "Atlas", aliases: Set<String> = emptySet()) =
        Entity.Version(namespace, id, canonicalName, aliases, fromRevision = 1)
}
