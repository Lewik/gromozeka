package com.gromozeka.client

import com.gromozeka.remote.protocol.OpenAiSiwcAuthorizationPrepareRequest
import com.gromozeka.remote.protocol.OpenAiSiwcAuthorizationResponse
import com.gromozeka.remote.protocol.OpenAiSiwcErrorResponse
import com.gromozeka.remote.protocol.OpenAiSiwcRegistrationCheckpointRequest
import com.gromozeka.remote.protocol.OpenAiSiwcRegistrationCheckpointResponse
import com.gromozeka.remote.protocol.OpenAiSiwcSessionResponse
import com.gromozeka.remote.protocol.OpenAiSiwcTokenImportRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class RemoteOpenAiSiwcClient internal constructor(client: GromozekaWsClient) {
    private val httpClient: HttpClient = client.httpClient
    private val baseUrl: String = client.serverHttpBaseUrl
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun session(): OpenAiSiwcSessionResponse = get("/api/openai-siwc/session")

    suspend fun acknowledgePlanUsageNotice(): OpenAiSiwcSessionResponse =
        post("/api/openai-siwc/session/plan-usage-notice/acknowledgement")

    suspend fun resumePlanUsage(): OpenAiSiwcSessionResponse =
        post("/api/openai-siwc/session/plan-usage/resume")

    suspend fun prepareAuthorization(
        redirectUri: String,
        codeChallenge: String,
    ): OpenAiSiwcAuthorizationResponse = post(
        path = "/api/openai-siwc/authorizations",
        payload = OpenAiSiwcAuthorizationPrepareRequest(redirectUri, codeChallenge),
    )

    suspend fun checkpointRegistration(
        attemptId: String,
        returnedClientId: String?,
    ): String = post<OpenAiSiwcRegistrationCheckpointRequest, OpenAiSiwcRegistrationCheckpointResponse>(
        path = "/api/openai-siwc/authorizations/registration",
        payload = OpenAiSiwcRegistrationCheckpointRequest(attemptId, returnedClientId),
    ).clientId

    suspend fun importAuthorization(
        attemptId: String,
        tokenResponse: String,
    ): OpenAiSiwcSessionResponse = post(
        path = "/api/openai-siwc/authorizations/import",
        payload = OpenAiSiwcTokenImportRequest(attemptId, tokenResponse),
    )

    private suspend inline fun <reified TResponse> get(path: String): TResponse {
        val response = httpClient.get("$baseUrl$path")
        return decode(response.status.value, response.bodyAsText())
    }

    private suspend inline fun <reified TResponse> post(path: String): TResponse {
        val response = httpClient.post("$baseUrl$path")
        return decode(response.status.value, response.bodyAsText())
    }

    private suspend inline fun <reified TRequest, reified TResponse> post(
        path: String,
        payload: TRequest,
    ): TResponse {
        val response = httpClient.post("$baseUrl$path") {
            contentType(ContentType.Application.Json)
            setBody(payload)
        }
        return decode(response.status.value, response.bodyAsText())
    }

    private inline fun <reified T> decode(status: Int, body: String): T {
        if (status in 200..299) return json.decodeFromString(body)
        val error = runCatching { json.decodeFromString<OpenAiSiwcErrorResponse>(body) }.getOrNull()
        val fallback = runCatching {
            json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content
        }.getOrNull()
        throw RemoteOpenAiSiwcException(
            code = error?.code ?: "request_failed",
            diagnosticMessage = error?.message ?: fallback ?: body.takeIf(String::isNotBlank) ?: "ChatGPT sign-in request failed.",
            retryable = error?.retryable ?: (status >= 500),
            httpStatus = status,
        )
    }
}

class RemoteOpenAiSiwcException(
    val code: String,
    val diagnosticMessage: String,
    val retryable: Boolean,
    val httpStatus: Int,
) : IllegalStateException(diagnosticMessage)
