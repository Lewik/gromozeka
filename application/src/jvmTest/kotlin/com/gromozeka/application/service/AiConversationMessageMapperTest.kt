package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiCallException
import com.gromozeka.domain.model.ai.AiCallFailure
import kotlin.test.Test
import kotlin.test.assertEquals

class AiConversationMessageMapperTest {
    @Test
    fun `provider error code is preserved for presentation`() {
        val error = AiCallException(
            AiCallFailure(
                kind = AiCallFailure.Kind.RATE_LIMITED,
                outcome = AiCallFailure.Outcome.REJECTED,
                attempts = 1,
                httpStatus = 429,
                providerErrorCode = "subscription_sharing_usage_limit_exceeded",
            ),
        )

        val message = AiConversationMessageMapper.createErrorMessage(Conversation.Id("conversation"), error)

        assertEquals("subscription_sharing_usage_limit_exceeded", message.error?.type)
    }
}
