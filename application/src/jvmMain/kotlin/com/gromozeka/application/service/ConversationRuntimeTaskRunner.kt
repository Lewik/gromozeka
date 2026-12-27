package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.service.ConversationRuntimeExecutorIdentity
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ConversationRuntimeTaskOutcome

interface ConversationRuntimeTaskRunner {
    sealed interface Emission {
        data class Message(val message: Conversation.Message) : Emission
        data object ResponseCompleted : Emission
    }

    suspend fun runRuntimeTask(
        task: ConversationRuntimeTask,
        executor: ConversationRuntimeExecutorIdentity,
        emit: suspend (Emission) -> Unit,
    ): ConversationRuntimeTaskOutcome
}
