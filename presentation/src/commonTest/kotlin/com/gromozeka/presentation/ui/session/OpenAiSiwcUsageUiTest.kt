package com.gromozeka.presentation.ui.session

import com.gromozeka.domain.model.Conversation
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

class OpenAiSiwcUsageUiTest {
    @Test
    fun `only the SIWC usage limit code selects the managed usage message`() {
        assertTrue(message(OPENAI_SIWC_USAGE_LIMIT_ERROR_CODE).isChatGptUsageLimitError())
        assertFalse(message("rate_limit_exceeded").isChatGptUsageLimitError())
        assertFalse(message(null).isChatGptUsageLimitError())
    }

    private fun message(type: String?) = Conversation.Message(
        id = Conversation.Message.Id("message"),
        conversationId = Conversation.Id("conversation"),
        role = Conversation.Message.Role.SYSTEM,
        content = emptyList(),
        createdAt = Clock.System.now(),
        error = Conversation.Message.GenerationError("failure", type),
    )
}
