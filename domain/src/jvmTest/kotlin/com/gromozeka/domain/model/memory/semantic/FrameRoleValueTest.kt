package com.gromozeka.domain.model.memory.semantic

import com.gromozeka.domain.model.memory.MemoryNamespace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FrameRoleValueTest {
    @Test
    fun `only Entity references are reported as participants`() {
        val id = Entity.Id("entity:server")
        val withLiterals = frame(Frame.RoleValue.EntityReference(id), Frame.RoleValue.Text(id.value), Frame.RoleValue.Integer(0))
        assertEquals(setOf(id), withLiterals.referencedEntityIds)
        assertFailsWith<IllegalArgumentException> { frame(Frame.RoleValue.Text(id.value), Frame.RoleValue.Integer(0)) }
    }

    @Test
    fun `text keeps its original spelling and measures the advertised Unicode length`() {
        val original = " localhost\n"
        assertEquals(original, Frame.RoleValue.Text(original).value)
        val pin = "\uD83D\uDCCC"
        val longest = pin.repeat(Frame.RoleValue.Text.MAX_CODE_POINTS)
        assertEquals(longest, Frame.RoleValue.Text(longest).value)
        assertFailsWith<IllegalArgumentException> { Frame.RoleValue.Text(longest + pin) }
        assertFailsWith<IllegalArgumentException> { Frame.RoleValue.Text("bad\uD800") }
        assertFailsWith<IllegalArgumentException> { Frame.RoleValue.Text("bad\u0000") }
    }

    private fun frame(vararg values: Frame.RoleValue) = Frame(
        MemoryNamespace("project:test"), Frame.Id("frame:test"), FrameDefinition.Id("definition:test"),
        mapOf(FrameDefinition.Role.Id("values") to values.toList()), 1,
    )
}
