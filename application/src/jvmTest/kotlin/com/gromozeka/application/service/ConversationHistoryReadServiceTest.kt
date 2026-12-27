package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationHistoryCursor
import com.gromozeka.domain.model.ConversationHistoryPageRequest
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.model.ConversationUserActivity
import com.gromozeka.domain.model.ai.AI_PROVIDER_MANAGED_TOOL_METADATA_KEY
import com.gromozeka.domain.repository.ConversationHistoryRepository
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.repository.PositionedConversationMessage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ConversationHistoryReadServiceTest {
    private val conversationId = Conversation.Id("conversation")
    private val threadId = Conversation.Thread.Id("current-thread")
    private val readerId = User.Id("reader")
    private val now = Instant.parse("2026-09-16T00:00:00Z")
    private val json = Json { encodeDefaults = true }

    @Test
    fun byteBoundedPagesCoverEveryMessageWithoutGapsInEitherDirection() = runBlocking {
        val service = service(140)
        val visited = mutableListOf<Int>()
        var page = service.page(conversationId, ConversationHistoryPageRequest(), readerId)
        while (true) {
            assertTrue(json.encodeToString(page).encodeToByteArray().size <= ConversationHistoryReadService.MAX_PAGE_BYTES)
            visited += page.messages.map { it.position }
            val older = page.older ?: break
            page = service.page(conversationId, ConversationHistoryPageRequest(before = older), readerId)
        }
        assertEquals((0 until 140).toList(), visited.sorted())
        val forward = mutableListOf<Int>()
        page = service.page(conversationId, ConversationHistoryPageRequest(around = Conversation.Message.Id("message-0")), readerId)
        while (true) {
            forward += page.messages.map { it.position }
            val newer = page.newer ?: break
            page = service.page(conversationId, ConversationHistoryPageRequest(after = newer), readerId)
        }
        assertEquals((0 until 140).toList(), forward)
    }

    @Test
    fun boundedSearchWindowIncludesTheRequestedMessage() = runBlocking {
        val page = service(140).page(conversationId, ConversationHistoryPageRequest(around = Conversation.Message.Id("message-60")), readerId)
        assertTrue(page.messages.any { it.position == 60 })
        assertNotNull(page.older)
        assertNotNull(page.newer)
        assertTrue(page.messages.size < 50)
    }

    @Test
    fun cursorFromReplacedThreadResetsToLatestPage() = runBlocking {
        val page = service(140).page(conversationId, ConversationHistoryPageRequest(before = ConversationHistoryCursor(Conversation.Thread.Id("old-thread"), 10)), readerId)
        assertTrue(page.reset)
        assertEquals(threadId, page.threadId)
        assertEquals(139, page.messages.last().position)
    }

    @Test
    fun removedScrollAnchorUsesItsPositionInTheNewThread() = runBlocking {
        val page = service(140).page(conversationId, ConversationHistoryPageRequest(around = Conversation.Message.Id("removed-message"), positionHint = 60), readerId)
        assertFalse(page.reset)
        assertTrue(page.messages.any { it.position == 60 })
    }

    @Test
    fun lastUserActivityBelongsToReaderAndIsIndependentOfVisiblePage() = runBlocking {
        val activity = ConversationUserActivity(139, now)
        val service = service(140, activity)
        val latest = service.page(conversationId, ConversationHistoryPageRequest(), readerId)
        val oldest = service.page(conversationId, ConversationHistoryPageRequest(around = Conversation.Message.Id("message-0")), readerId)
        assertEquals(activity, latest.lastUserActivity)
        assertEquals(activity, oldest.lastUserActivity)
        assertTrue(oldest.messages.none { it.position == activity.position })
        kotlin.test.assertNull(service(140).page(conversationId, ConversationHistoryPageRequest(), readerId).lastUserActivity)
    }

    @Test
    fun threadVoicePresentationMetadataMatchesBetweenLiveEventAndHistoryReload() = runBlocking {
        val identity = UserIdentity.VoiceSpeaker("voice-session", "speaker-1")
        val stored = message(
            "voice-message",
            Conversation.Message.Role.USER,
            Conversation.Message.ContentItem.UserMessage("Spoken message"),
        ).copy(
            author = Conversation.Message.Author.User(User.Id("speaker-user"), "Speaker 1", identity.key),
            providerMetadata = buildJsonObject {
                put(ThreadVoiceSession.METADATA_SESSION_ID, identity.voiceSessionId)
                put(ThreadVoiceSession.METADATA_SEGMENT_ID, "segment-1")
                put(ThreadVoiceSession.METADATA_SPEAKER_ID, identity.speakerId)
                put(ThreadVoiceSession.METADATA_SEQUENCE_NUMBER, 1)
                put(ThreadVoiceSession.METADATA_LANGUAGE, "en")
                put(ThreadVoiceSession.METADATA_START_MILLIS, 100)
                put(ThreadVoiceSession.METADATA_END_MILLIS, 900)
                put("providerReplay", "private-replay")
            },
        )
        val service = service(listOf(PositionedConversationMessage(0, stored)))

        val reloaded = service.page(conversationId, ConversationHistoryPageRequest(), readerId)
            .messages.single().message
        val live = requireNotNull(service.eventMessage(conversationId, stored)).second.message

        assertEquals(live, reloaded)
        assertEquals(
            setOf(
                ThreadVoiceSession.METADATA_SESSION_ID,
                ThreadVoiceSession.METADATA_SEGMENT_ID,
                ThreadVoiceSession.METADATA_SPEAKER_ID,
                ThreadVoiceSession.METADATA_SEQUENCE_NUMBER,
                ThreadVoiceSession.METADATA_LANGUAGE,
                ThreadVoiceSession.METADATA_START_MILLIS,
                ThreadVoiceSession.METADATA_END_MILLIS,
            ),
            reloaded.providerMetadata.keys,
        )
        assertFalse(Json.encodeToString(reloaded).contains("private-replay"))
    }

    @Test
    fun ordinaryBoundaryToolResultComesFromTheAdjacentRow() = runBlocking {
        val callId = Conversation.Message.ContentItem.ToolCall.Id("ordinary-call")
        val call = message("call", Conversation.Message.Role.ASSISTANT, Conversation.Message.ContentItem.ToolCall(
            callId, Conversation.Message.ContentItem.ToolCall.Data("tool", JsonObject(emptyMap()))))
        val result = message("result", Conversation.Message.Role.USER, Conversation.Message.ContentItem.ToolResult(
            callId, "tool", listOf(Conversation.Message.ContentItem.ToolResult.Data.Text("large result"))))
        var providerResultLookups = 0
        val service = service(listOf(PositionedConversationMessage(0, call), PositionedConversationMessage(1, result))) {
            providerResultLookups++
            emptyList()
        }

        val page = service.page(conversationId, ConversationHistoryPageRequest(around = call.id, limit = 1), readerId)

        assertEquals(listOf(call.id), page.messages.map { it.message.id })
        assertEquals(listOf(result.id), page.relatedMessages.map { it.message.id })
        val related = page.relatedMessages.single()
        assertTrue(related.hasMoreContent)
        assertEquals(emptyList(), related.message.content.filterIsInstance<Conversation.Message.ContentItem.ToolResult>().single().result)
        assertEquals(0, providerResultLookups)
    }

    @Test
    fun providerManagedToolResultCanRemainNonAdjacent() = runBlocking {
        val callId = Conversation.Message.ContentItem.ToolCall.Id("provider-call")
        val call = message("call", Conversation.Message.Role.ASSISTANT, Conversation.Message.ContentItem.ToolCall(
            callId, Conversation.Message.ContentItem.ToolCall.Data("web.run", JsonObject(emptyMap())))).copy(
                providerMetadata = JsonObject(mapOf(AI_PROVIDER_MANAGED_TOOL_METADATA_KEY to JsonPrimitive(true))))
        val middle = message("middle", Conversation.Message.Role.ASSISTANT,
            Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText("Working")))
        val result = message("result", Conversation.Message.Role.ASSISTANT, Conversation.Message.ContentItem.ToolResult(
            callId, "web.run", listOf(Conversation.Message.ContentItem.ToolResult.Data.Text("source"))))
        val entries = listOf(call, middle, result).mapIndexed(::PositionedConversationMessage)
        var requestedIds = emptySet<String>()
        val service = service(entries) { callIds ->
            requestedIds = callIds
            listOf(entries.last())
        }

        val page = service.page(conversationId, ConversationHistoryPageRequest(around = call.id, limit = 1), readerId)

        assertEquals(setOf(callId.value), requestedIds)
        assertEquals(listOf(result.id), page.relatedMessages.map { it.message.id })
    }

    @Test
    fun pointReadsKeepCanonicalRuntimeStateInternalWithoutScanningHistory() = runBlocking {
        val oldThread = Conversation.Thread.Id("old-thread")
        var conversation: Conversation? = Conversation(conversationId, Project.Id("project"),
            setOf(Conversation.Participant.User(com.gromozeka.domain.model.User.Id("user"))),
            currentThread = threadId, createdAt = now, updatedAt = now)
        var stored = Conversation.Message(Conversation.Message.Id("target"), conversationId,
            role = Conversation.Message.Role.ASSISTANT, content = listOf(
                Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText("x".repeat(80_000)))),
            providerMetadata = kotlinx.serialization.json.buildJsonObject {
                put("replay", kotlinx.serialization.json.JsonPrimitive("synthetic-opaque-state"))
            }, createdAt = now)
        val calls = mutableListOf<String>()
        val repository = stub<ConversationHistoryRepository> { method, args ->
            val name = method.substringBefore('-')
            calls += name
            val matches = args[0] == threadId.value && args[1] == stored.id.value
            when (name) {
                "message" -> if (matches) PositionedConversationMessage(0, stored) else null
                "clientMessage" -> if (matches) PositionedConversationMessage(
                    0,
                    ConversationMessageProjection.projectEvent(stored),
                ) else null
                "position" -> if (matches) 0 else null
                else -> error("Point reads must not scan history: $name")
            }
        }
        val service = ConversationHistoryReadService(
            stub<ConversationRepository> { method, _ -> check(method.startsWith("findById")); conversation },
            repository, InMemoryConversationRuntimeCoordinator(),
        )
        assertTrue(service.containsMessage(conversationId, stored.id))
        assertEquals(listOf("position"), calls)
        assertEquals(stored, service.findMessage(conversationId, stored.id))
        assertEquals(stored, service.message(conversationId, stored.id))
        stored = stored.copy(
            role = Conversation.Message.Role.RUNTIME,
            author = Conversation.Message.Author.Runtime(),
            content = listOf(Conversation.Message.ContentItem.RuntimeJson(
                kotlinx.serialization.json.JsonPrimitive("RUNTIME_STATE"),
            )),
        )
        assertEquals(stored, service.findMessage(conversationId, stored.id))
        assertEquals(ConversationMessageProjection.projectEvent(stored), service.message(conversationId, stored.id))
        conversation = conversation!!.copy(currentThread = oldThread)
        assertFalse(service.containsMessage(conversationId, stored.id))
        kotlin.test.assertNull(service.findMessage(conversationId, stored.id))
        kotlin.test.assertFailsWith<IllegalArgumentException> { service.message(conversationId, stored.id) }
        conversation = null
        val before = calls.size
        kotlin.test.assertFailsWith<IllegalArgumentException> { service.findMessage(conversationId, stored.id) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { service.containsMessage(conversationId, stored.id) }
        assertEquals(before, calls.size)
    }

    private fun service(size: Int, activity: ConversationUserActivity? = null): ConversationHistoryReadService {
        val entries = (0 until size).map { position -> PositionedConversationMessage(position, Conversation.Message(
            id = Conversation.Message.Id("message-$position"), conversationId = conversationId,
            role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage("x".repeat(20_000))), createdAt = now,
        )) }
        return service(entries, activity = activity)
    }

    private fun service(
        entries: List<PositionedConversationMessage>,
        activity: ConversationUserActivity? = null,
        providerManagedResults: (Set<String>) -> List<PositionedConversationMessage> = { emptyList() },
    ): ConversationHistoryReadService {
        val conversation = Conversation(
            id = conversationId, projectId = Project.Id("project"),
            participants = setOf(Conversation.Participant.User(com.gromozeka.domain.model.User.Id("user"))),
            currentThread = threadId, createdAt = now, updatedAt = now,
        )
        val repository = stub<ConversationHistoryRepository> { method, args -> when {
            method.startsWith("position") -> entries.firstOrNull { it.message.id.value == args[1] }?.position
            method.startsWith("page") -> {
                val before = args[1] as Int?
                val after = args[2] as Int?
                val limit = args[3] as Int
                val matching = entries.filter { (before == null || it.position < before) && (after == null || it.position > after) }
                if (after == null) matching.takeLast(limit) else matching.take(limit)
            }
            method.startsWith("latestUserActivity") -> {
                assertEquals(threadId.value, args[0])
                assertEquals(readerId.value, args[1])
                activity
            }
            method.startsWith("providerManagedToolResults") -> providerManagedResults(args[1] as Set<String>)
            else -> error("Unexpected history call $method")
        } }
        return ConversationHistoryReadService(
            stub<ConversationRepository> { method, _ ->
                check(method.startsWith("findById"))
                conversation
            },
            repository,
            InMemoryConversationRuntimeCoordinator(),
        )
    }

    private fun message(
        id: String,
        role: Conversation.Message.Role,
        content: Conversation.Message.ContentItem,
    ) = Conversation.Message(
        id = Conversation.Message.Id(id),
        conversationId = conversationId,
        role = role,
        content = listOf(content),
        createdAt = now,
    )

    private inline fun <reified T> stub(crossinline handler: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            handler(method.name, args ?: emptyArray())
        } as T
}
