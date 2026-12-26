package com.gromozeka.domain.model

fun requireVoiceConversationTarget(
    conversation: Conversation,
    userId: User.Id,
    agentDefinitionId: AgentDefinition.Id,
) {
    require(conversation.externalChannel == null) {
        "Voice input cannot write through an externally managed conversation"
    }
    require(Conversation.Participant.User(userId) in conversation.participants) {
        "Voice input user is not connected to the conversation"
    }
    require(Conversation.Participant.Agent(agentDefinitionId) in conversation.participants) {
        "Voice input agent is not connected to the conversation"
    }
}

fun requireThreadVoiceTarget(
    conversation: Conversation,
    thread: Conversation.Thread,
    userId: User.Id,
    agentDefinitionId: AgentDefinition.Id,
) {
    requireVoiceConversationTarget(conversation, userId, agentDefinitionId)
    require(thread.conversationId == conversation.id) {
        "Voice input thread belongs to another conversation"
    }
    require(conversation.currentThread == thread.id) {
        "Voice input conversation thread changed"
    }
}
