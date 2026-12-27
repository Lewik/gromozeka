package com.gromozeka.client

import com.gromozeka.remote.protocol.ConversationMessageTranslatedResponse
import com.gromozeka.remote.protocol.TextTranslationTimeouts
import com.gromozeka.remote.protocol.TranslateConversationMessageRequest
import kotlinx.coroutines.withTimeout

interface TextTranslationClient {
    suspend fun translate(request: TranslateConversationMessageRequest): ConversationMessageTranslatedResponse
}

class RemoteTextTranslationService internal constructor(
    private val client: GromozekaWsClient,
) : TextTranslationClient {
    override suspend fun translate(
        request: TranslateConversationMessageRequest,
    ): ConversationMessageTranslatedResponse = withTimeout(TextTranslationTimeouts.CLIENT_REQUEST_MILLIS) {
        client.requestTyped<TranslateConversationMessageRequest, ConversationMessageTranslatedResponse>(request)
    }
}
