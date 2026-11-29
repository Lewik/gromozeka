package com.gromozeka.application.service

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationTabLayout
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.repository.ConversationTabLayoutRepository
import com.gromozeka.statesync.observe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConversationTabLayoutApplicationServiceTest {
    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val projectId = Project.Id("project-1")
    private val userId = User.Id("user-1")

    @Test
    fun `open and close preserve order and only advance revision on changes`() = runBlocking {
        val first = conversation("conversation-1")
        val second = conversation("conversation-2")
        val repository = TestConversationTabLayoutRepository()
        val stateSyncService = ConversationTabLayoutStateSyncApplicationService(repository, this)
        val service = ConversationTabLayoutApplicationService(
            repository = repository,
            conversationRepository = TestConversationRepository(first, second),
            stateSyncService = stateSyncService,
        )

        val opened = service.open(userId, first.id)
        assertEquals(listOf(first.id), opened.conversationIds)
        assertEquals(1, opened.revision)
        assertEquals(opened, service.snapshot(userId))
        assertEquals(1, service.open(userId, first.id).revision)
        assertEquals(listOf(first.id, second.id), service.open(userId, second.id).conversationIds)

        val closed = service.close(userId, first.id)
        assertEquals(listOf(second.id), closed.conversationIds)
        assertEquals(3, closed.revision)
        assertEquals(3, service.close(userId, first.id).revision)
    }

    @Test
    fun `move changes one open tab position and only advances revision on change`() = runBlocking {
        val first = conversation("conversation-1")
        val second = conversation("conversation-2")
        val third = conversation("conversation-3")
        val repository = TestConversationTabLayoutRepository()
        val service = ConversationTabLayoutApplicationService(
            repository = repository,
            conversationRepository = TestConversationRepository(first, second, third),
            stateSyncService = ConversationTabLayoutStateSyncApplicationService(repository, this),
        )

        service.open(userId, first.id)
        service.open(userId, second.id)
        val opened = service.open(userId, third.id)

        val moved = service.move(userId, first.id, 2)
        assertEquals(listOf(second.id, third.id, first.id), moved.conversationIds)
        assertEquals(opened.revision + 1, moved.revision)
        assertEquals(moved, service.move(userId, first.id, 2))
        assertFailsWith<IllegalArgumentException> { service.move(userId, Conversation.Id("closed"), 0) }
        assertFailsWith<IllegalArgumentException> { service.move(userId, first.id, 3) }
        assertEquals(moved, service.snapshot(userId))
    }

    @Test
    fun `cannot open a missing conversation`() = runBlocking {
        val repository = TestConversationTabLayoutRepository()
        val service = ConversationTabLayoutApplicationService(
            repository = repository,
            conversationRepository = TestConversationRepository(),
            stateSyncService = ConversationTabLayoutStateSyncApplicationService(repository, this),
        )

        assertFailsWith<IllegalArgumentException> {
            service.open(userId, Conversation.Id("missing"))
        }
        Unit
    }

    @Test
    fun `layouts are isolated by user and conversation removal updates all owners`() = runBlocking {
        val conversation = conversation("conversation-1")
        val repository = TestConversationTabLayoutRepository()
        val service = ConversationTabLayoutApplicationService(
            repository = repository,
            conversationRepository = TestConversationRepository(conversation),
            stateSyncService = ConversationTabLayoutStateSyncApplicationService(repository, this),
        )
        val secondUserId = User.Id("user-2")

        service.open(userId, conversation.id)
        service.open(secondUserId, conversation.id)
        service.close(userId, conversation.id)

        assertEquals(emptyList(), service.snapshot(userId).conversationIds)
        assertEquals(listOf(conversation.id), service.snapshot(secondUserId).conversationIds)

        service.removeConversation(conversation.id)

        assertEquals(emptyList(), service.snapshot(secondUserId).conversationIds)
    }

    @Test
    fun `state sync emits initial and updated layouts`() = runBlocking {
        val conversation = conversation("conversation-1")
        val repository = TestConversationTabLayoutRepository()
        val stateSyncService = ConversationTabLayoutStateSyncApplicationService(repository, this)
        val service = ConversationTabLayoutApplicationService(
            repository = repository,
            conversationRepository = TestConversationRepository(conversation),
            stateSyncService = stateSyncService,
        )
        val initialSnapshotReceived = CompletableDeferred<Unit>()
        val revisions = async(start = CoroutineStart.UNDISPATCHED) {
            stateSyncService.observe(userId)
                .map { it.value.revision }
                .onEach { initialSnapshotReceived.complete(Unit) }
                .take(2)
                .toList()
        }

        initialSnapshotReceived.await()
        service.open(userId, conversation.id)

        assertEquals(listOf(0L, 1L), revisions.await())
    }

    private fun conversation(id: String): Conversation = Conversation(
        id = Conversation.Id(id),
        projectId = projectId,
        participants = setOf(
            Conversation.Participant.User(userId),
            Conversation.Participant.Agent(AgentDefinition.Id("agent-1")),
        ),
        currentThread = Conversation.Thread.Id("thread-$id"),
        createdAt = now,
        updatedAt = now,
    )
}

private class TestConversationTabLayoutRepository : ConversationTabLayoutRepository {
    private val layouts = mutableMapOf<User.Id, ConversationTabLayout>()

    override suspend fun load(userId: User.Id): ConversationTabLayout =
        layouts[userId] ?: ConversationTabLayout()

    override suspend fun loadAll(): Map<User.Id, ConversationTabLayout> = layouts.toMap()

    override suspend fun save(userId: User.Id, layout: ConversationTabLayout): ConversationTabLayout =
        layout.also { layouts[userId] = it }
}

private class TestConversationRepository(
    vararg conversations: Conversation,
) : ConversationRepository {
    private val conversations = conversations.associateBy(Conversation::id).toMutableMap()

    override suspend fun create(conversation: Conversation): Conversation =
        conversation.also { conversations[it.id] = it }

    override suspend fun findById(id: Conversation.Id): Conversation? = conversations[id]

    override suspend fun findByProject(projectId: Project.Id): List<Conversation> =
        conversations.values.filter { it.projectId == projectId }

    override suspend fun delete(id: Conversation.Id) {
        conversations.remove(id)
    }

    override suspend fun updateCurrentThread(id: Conversation.Id, threadId: Conversation.Thread.Id) {
        conversations.computeIfPresent(id) { _, conversation -> conversation.copy(currentThread = threadId) }
    }

    override suspend fun updateDisplayName(id: Conversation.Id, displayName: String) {
        conversations.computeIfPresent(id) { _, conversation -> conversation.copy(displayName = displayName) }
    }

    override suspend fun updateParticipantSettings(id: Conversation.Id, update: (Conversation) -> Conversation): Conversation? =
        conversations.computeIfPresent(id) { _, conversation -> update(conversation) }

    override suspend fun touch(id: Conversation.Id) = Unit
}
