package com.gromozeka.client

import com.gromozeka.remote.protocol.LiveTextTranslatedResponse
import com.gromozeka.remote.protocol.TranslateLiveTextRequest
import kotlinx.coroutines.withTimeout

interface LiveTranslationClient {
    suspend fun translate(request: TranslateLiveTextRequest): LiveTextTranslatedResponse
}

class RemoteLiveTranslationService internal constructor(
    private val client: GromozekaWsClient,
) : LiveTranslationClient {
    override suspend fun translate(request: TranslateLiveTextRequest): LiveTextTranslatedResponse =
        withTimeout(200_000) {
            client.requestTyped<TranslateLiveTextRequest, LiveTextTranslatedResponse>(request)
        }
}
