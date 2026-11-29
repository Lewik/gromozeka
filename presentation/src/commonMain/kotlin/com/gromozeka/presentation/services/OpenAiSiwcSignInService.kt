package com.gromozeka.presentation.services

import com.gromozeka.client.RemoteOpenAiSiwcClient
import com.gromozeka.remote.protocol.OpenAiSiwcSessionResponse

interface OpenAiSiwcSignInService {
    val interactiveSignInAvailable: Boolean

    suspend fun session(): OpenAiSiwcSessionResponse

    suspend fun signIn(): OpenAiSiwcSessionResponse

    suspend fun acknowledgePlanUsageNotice(): OpenAiSiwcSessionResponse

    suspend fun resumePlanUsage(): OpenAiSiwcSessionResponse
}

internal class RemoteOpenAiSiwcSignInService(
    private val remote: RemoteOpenAiSiwcClient,
) : OpenAiSiwcSignInService {
    override val interactiveSignInAvailable: Boolean = false

    override suspend fun session(): OpenAiSiwcSessionResponse = remote.session()

    override suspend fun signIn(): OpenAiSiwcSessionResponse =
        error("ChatGPT sign-in must be completed from the desktop app")

    override suspend fun acknowledgePlanUsageNotice(): OpenAiSiwcSessionResponse =
        remote.acknowledgePlanUsageNotice()

    override suspend fun resumePlanUsage(): OpenAiSiwcSessionResponse =
        remote.resumePlanUsage()
}
