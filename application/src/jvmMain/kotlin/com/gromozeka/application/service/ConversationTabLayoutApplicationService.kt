package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationTabLayout
import com.gromozeka.domain.model.User
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.repository.ConversationTabLayoutRepository
import com.gromozeka.domain.service.ConversationTabLayoutStateSyncService
import com.gromozeka.domain.service.UserConversationTabLayoutService
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import org.springframework.stereotype.Service

@Service
class ConversationTabLayoutApplicationService(
    private val repository: ConversationTabLayoutRepository,
    private val conversationRepository: ConversationRepository,
    private val stateSyncService: ConversationTabLayoutStateSyncService,
) : UserConversationTabLayoutService {
    private val mutex = Mutex()

    override suspend fun snapshot(userId: User.Id): ConversationTabLayout = repository.load(userId)

    override suspend fun open(userId: User.Id, conversationId: Conversation.Id): ConversationTabLayout =
        mutate(userId) { current ->
            require(conversationRepository.findById(conversationId) != null) {
                "Conversation not found: ${conversationId.value}"
            }
            if (conversationId in current.conversationIds) {
                current
            } else {
                current.next(current.conversationIds + conversationId)
            }
        }

    override suspend fun close(userId: User.Id, conversationId: Conversation.Id): ConversationTabLayout =
        mutate(userId) { current ->
            if (conversationId !in current.conversationIds) {
                current
            } else {
                current.next(current.conversationIds - conversationId)
            }
        }

    override suspend fun move(
        userId: User.Id,
        conversationId: Conversation.Id,
        targetIndex: Int,
    ): ConversationTabLayout = mutate(userId) { current ->
        val sourceIndex = current.conversationIds.indexOf(conversationId)
        require(sourceIndex >= 0) { "Conversation tab is not open: ${conversationId.value}" }
        require(targetIndex in current.conversationIds.indices) {
            "Conversation tab index $targetIndex is outside 0..${current.conversationIds.lastIndex}"
        }
        if (sourceIndex == targetIndex) {
            current
        } else {
            current.next(current.conversationIds.toMutableList().apply {
                add(targetIndex, removeAt(sourceIndex))
            })
        }
    }

    override suspend fun removeConversation(conversationId: Conversation.Id) {
        mutex.withLock {
            repository.loadAll().forEach { (userId, current) ->
                if (conversationId !in current.conversationIds) {
                    return@forEach
                }
                val updated = current.next(current.conversationIds - conversationId)
                repository.save(userId, updated)
                stateSyncService.invalidate(userId)
            }
        }
    }

    private suspend fun mutate(
        userId: User.Id,
        transform: suspend (ConversationTabLayout) -> ConversationTabLayout,
    ): ConversationTabLayout = mutex.withLock {
        val current = repository.load(userId)
        val updated = transform(current)
        if (updated == current) {
            return@withLock current
        }
        repository.save(userId, updated).also { stateSyncService.invalidate(userId) }
    }

    private fun ConversationTabLayout.next(
        conversationIds: List<Conversation.Id>,
    ): ConversationTabLayout =
        ConversationTabLayout(
            conversationIds = conversationIds,
            revision = revision + 1,
            updatedAt = Clock.System.now(),
        )
}
