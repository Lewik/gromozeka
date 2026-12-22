package com.gromozeka.client

import com.gromozeka.remote.protocol.TextTranslatedResponse
import com.gromozeka.remote.protocol.TranslateTextRequest
import kotlinx.coroutines.withTimeout

interface TextTranslationClient {
    suspend fun translate(request: TranslateTextRequest): TextTranslatedResponse
}

class RemoteTextTranslationService internal constructor(
    private val client: GromozekaWsClient,
) : TextTranslationClient {
    override suspend fun translate(request: TranslateTextRequest): TextTranslatedResponse =
        withTimeout(200_000) {
            client.requestTyped<TranslateTextRequest, TextTranslatedResponse>(request)
        }
}
