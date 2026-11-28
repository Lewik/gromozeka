package com.gromozeka.remote.protocol

import kotlinx.serialization.Serializable

@Serializable
enum class OpenAiSiwcConnectionStatus {
    DISCONNECTED,
    CONNECTED,
    REAUTH_REQUIRED,
}

@Serializable
data class OpenAiSiwcSessionResponse(
    val status: OpenAiSiwcConnectionStatus,
    val displayName: String? = null,
    val email: String? = null,
    val savedAt: String? = null,
)

@Serializable
data class OpenAiSiwcAuthorizationPrepareRequest(
    val redirectUri: String,
    val codeChallenge: String,
)

@Serializable
data class OpenAiSiwcAuthorizationResponse(
    val attemptId: String,
    val authorizationUrl: String,
    val state: String,
    val tokenEndpoint: String,
    val resource: String,
    val existingClientId: String? = null,
    val expiresAtEpochMillis: Long,
)

@Serializable
data class OpenAiSiwcTokenImportRequest(
    val attemptId: String,
    val clientId: String? = null,
    val tokenResponse: String,
)

@Serializable
data class OpenAiSiwcErrorResponse(
    val code: String,
    val message: String,
    val retryable: Boolean = false,
)
