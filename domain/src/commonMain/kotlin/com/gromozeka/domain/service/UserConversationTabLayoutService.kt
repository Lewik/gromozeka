package com.gromozeka.domain.service

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationTabLayout
import com.gromozeka.domain.model.User

interface UserConversationTabLayoutService {
    suspend fun snapshot(userId: User.Id): ConversationTabLayout

    suspend fun open(userId: User.Id, conversationId: Conversation.Id): ConversationTabLayout

    suspend fun close(userId: User.Id, conversationId: Conversation.Id): ConversationTabLayout

    suspend fun move(userId: User.Id, conversationId: Conversation.Id, targetIndex: Int): ConversationTabLayout

    suspend fun removeConversation(conversationId: Conversation.Id)
}
