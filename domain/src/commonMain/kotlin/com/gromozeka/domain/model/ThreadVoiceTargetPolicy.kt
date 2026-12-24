package com.gromozeka.domain.model

fun requireThreadVoiceTarget(
    conversation: Conversation,
    thread: Conversation.Thread,
    userId: User.Id,
    agentDefinitionId: AgentDefinition.Id,
) {
    require(conversation.externalChannel == null) {
        "Thread voice cannot write through an externally managed conversation"
    }
    require(Conversation.Participant.User(userId) in conversation.participants) {
        "Thread voice user is not connected to the conversation"
    }
    require(Conversation.Participant.Agent(agentDefinitionId) in conversation.participants) {
        "Thread voice agent is not connected to the conversation"
    }
    require(thread.conversationId == conversation.id) {
        "Thread voice thread belongs to another conversation"
    }
    require(conversation.currentThread == thread.id) {
        "Thread voice conversation thread changed"
    }
}
