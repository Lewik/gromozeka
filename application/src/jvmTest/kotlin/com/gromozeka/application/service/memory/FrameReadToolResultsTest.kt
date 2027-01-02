package com.gromozeka.application.service.memory

import com.gromozeka.application.service.memory.semantic.FrameReadApplicationService
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.Assertion
import com.gromozeka.domain.model.memory.semantic.Entity
import com.gromozeka.domain.model.memory.semantic.Frame
import com.gromozeka.domain.model.memory.semantic.FrameDefinition
import com.gromozeka.domain.model.memory.semantic.FrameReadRepository
import com.gromozeka.domain.model.memory.semantic.MemorySnapshot
import com.gromozeka.domain.model.memory.semantic.Source
import kotlinx.serialization.json.*
import kotlin.test.*

class FrameReadToolResultsTest {
    private val project = Project.Id("fixture")
    private val namespace = MemoryNamespace.forProject(project)
    private val values = FrameDefinition.Role.Id("values")
    private val entity = FrameDefinition.Role.Id("subject")
    private val definition = FrameDefinition(namespace, FrameDefinition.Id("definition:test"), "fixture", "Fixture definition.",
        listOf(entity, values).associateWith { FrameDefinition.Role(it, "Fixture role.") }, 1)
    private val snapshot = MemorySnapshot(namespace, 100)

    @Test
    fun `a short search page continues after the last returned Frame not the last fetched one`() {
        val frames = (1..31).map { entry(it, valueCount = 12) }
        val page = FrameReadApplicationService.SearchPage(FrameReadRepository.Exact(definition.id), FrameReadRepository.Result(snapshot, frames))
        val result = framePageJson(project, 30, page)
        val cards = result.getValue("frames").jsonArray
        assertTrue(cards.size in 1..29)
        assertTrue(cards.all { it.jsonObject["role_values_truncated"] == JsonPrimitive(true) })
        val last = cards.last().jsonObject.getValue("frame_id")
        assertEquals(JsonPrimitive(frames[cards.lastIndex].frame.id.value), last)
        assertEquals(last, result.getValue("next_cursor").jsonObject["after_frame_id"])
        assertTrue(result.fitsToolPreview())
    }

    @Test
    fun `get keeps complete Frames and reports unreturned quotes when they exceed the result budget`() {
        val frames = (1..7).map { entry(it, valueCount = 12, withQuotes = true) }
        val result = frameBatchJson(frames.map { it.frame.id }, FrameReadRepository.Result(snapshot, frames))
        val returned = result.getValue("frames").jsonArray.map { it.jsonObject }
        assertEquals(frames.map { it.frame.toToolJson() }, returned.map { it.getValue("frame") })
        val expectedQuotes = frames.flatMap { it.quotes!!.evidence.map(Assertion.Evidence::quote) }.toSet()
        val returnedQuotes = returned.flatMap { item -> item.getValue("quotes").jsonArray.map { it.jsonObject.getValue("quote").jsonPrimitive.content } }
        assertTrue(returnedQuotes.size in 1 until expectedQuotes.size)
        assertTrue(returnedQuotes.all { it in expectedQuotes })
        assertTrue(returned.any { it["has_more_quotes"] == JsonPrimitive(true) })
        assertTrue(result.fitsToolPreview())
    }

    @Test
    fun `definition search reports results omitted by the tool budget`() {
        val roles = (1..FrameDefinition.MAX_ROLES).associate { index ->
            val id = FrameDefinition.Role.Id("role_$index")
            id to FrameDefinition.Role(id, "x".repeat(FrameDefinition.MAX_DESCRIPTION_LENGTH))
        }
        val definitions = (1..8).map { number ->
            definition.copy(id = FrameDefinition.Id("definition:fixture-$number"), roles = roles)
        }
        val result = frameDefinitionSearchJson(FrameReadRepository.DefinitionSearchResult(snapshot, definitions), limit = 20)
        val returned = result.getValue("definitions").jsonArray
        assertTrue(returned.size in 1 until definitions.size)
        assertEquals(definitions.take(returned.size).map { it.toToolJson() }, returned.toList())
        assertEquals(JsonPrimitive(true), result["has_more"])
        assertTrue(result.fitsToolPreview())
    }

    private fun entry(number: Int, valueCount: Int, withQuotes: Boolean = false): FrameReadRepository.Entry {
        val frame = Frame(namespace, Frame.Id("frame:fixture-$number"), definition.id,
            mapOf(entity to listOf(Frame.RoleValue.EntityReference(Entity.Id("entity:fixture"))),
                values to List(valueCount) { index -> Frame.RoleValue.Text("$index " + "x".repeat(500)) }),
            number.toLong() + 1)
        val quotes = if (withQuotes) FrameReadRepository.QuoteSample(List(3) { i ->
            val sourceId = Source.Id("source:fixture-$number-$i")
            val text = "$number $i " + "x".repeat(4_000)
            val anchor = Source.Anchor(sourceId, 0, text.length)
            Assertion.Evidence(Assertion(namespace, Assertion.Id("assertion:fixture-$number-$i"), frame.id, anchor, frame.createdInRevision),
                frame, definition, Source.Metadata(namespace, sourceId, null, null, frame.createdInRevision), text)
        }, hasMore = false) else null
        return FrameReadRepository.Entry(frame, definition, quotes)
    }
}
