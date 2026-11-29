package com.gromozeka.presentation.services

import com.gromozeka.client.RemoteOpenAiSiwcClient
import com.gromozeka.remote.protocol.OpenAiSiwcAuthorizationResponse
import com.gromozeka.remote.protocol.OpenAiSiwcSessionResponse
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.awt.Desktop
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class DesktopOpenAiSiwcSignInService internal constructor(
    private val remote: OpenAiSiwcRemoteGateway,
    private val openBrowser: (URI) -> Unit,
    private val providerHttpClient: HttpClient,
) : OpenAiSiwcSignInService {
    constructor(remote: RemoteOpenAiSiwcClient) : this(
        remote = RemoteOpenAiSiwcGateway(remote),
        openBrowser = { uri ->
            check(Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                "This desktop cannot open the ChatGPT sign-in page"
            }
            Desktop.getDesktop().browse(uri)
        },
        providerHttpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(15))
            .build(),
    )

    override val interactiveSignInAvailable: Boolean = true

    override suspend fun session(): OpenAiSiwcSessionResponse = remote.session()

    override suspend fun signIn(): OpenAiSiwcSessionResponse {
        val callbackExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "openai-siwc-desktop-callback").apply { isDaemon = true }
        }
        val callbackServer = HttpServer.create(
            InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0),
            0,
        )
        callbackServer.executor = callbackExecutor
        val callbackUri = "http://127.0.0.1:${callbackServer.address.port}$CALLBACK_PATH"
        val verifier = randomValue()
        val challenge = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)))
        val prepared = try {
            remote.prepareAuthorization(callbackUri, challenge)
        } catch (error: Throwable) {
            callbackServer.stop(0)
            callbackExecutor.shutdownNow()
            throw error
        }
        val callback = CompletableFuture<AuthorizationCallback>()
        callbackServer.createContext(CALLBACK_PATH) { exchange ->
            handleCallback(exchange, callbackServer.address.port, prepared.state, callback)
        }
        callbackServer.start()
        try {
            openBrowser(URI.create(prepared.authorizationUrl))
            val waitMillis = (prepared.expiresAtEpochMillis - System.currentTimeMillis()).coerceAtLeast(1L)
            val result = withTimeout(waitMillis) { callback.await() }
            val clientId = remote.checkpointRegistration(prepared.attemptId, result.clientId)
            val tokenResponse = exchangeCode(
                prepared = prepared,
                clientId = clientId,
                code = result.code,
                verifier = verifier,
                redirectUri = callbackUri,
            )
            return remote.importAuthorization(prepared.attemptId, tokenResponse)
        } finally {
            callbackServer.stop(0)
            callbackExecutor.shutdownNow()
        }
    }

    private suspend fun exchangeCode(
        prepared: OpenAiSiwcAuthorizationResponse,
        clientId: String,
        code: String,
        verifier: String,
        redirectUri: String,
    ): String = runInterruptible(Dispatchers.IO) {
        val parameters = linkedMapOf(
            "grant_type" to "authorization_code",
            "client_id" to clientId,
            "code" to code,
            "code_verifier" to verifier,
            "redirect_uri" to redirectUri,
            "resource" to prepared.resource,
        )
        val request = HttpRequest.newBuilder(URI.create(prepared.tokenEndpoint))
            .timeout(Duration.ofSeconds(60))
            .header("Accept", "application/json")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(parameters.entries.joinToString("&") { (name, value) ->
                "${encoded(name)}=${encoded(value)}"
            }))
            .build()
        val response = providerHttpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
        val bytes = response.body().use { it.readNBytes(MAX_TOKEN_RESPONSE_BYTES + 1) }
        if (bytes.size > MAX_TOKEN_RESPONSE_BYTES) error("ChatGPT returned an oversized token response")
        val body = bytes.toString(StandardCharsets.UTF_8)
        if (response.statusCode() !in 200..299) {
            throw IllegalStateException(providerError(body, response.statusCode()))
        }
        body
    }

    private fun handleCallback(
        exchange: HttpExchange,
        port: Int,
        expectedState: String,
        result: CompletableFuture<AuthorizationCallback>,
    ) {
        try {
            if (exchange.requestMethod != "GET" || exchange.requestURI.path != CALLBACK_PATH ||
                exchange.requestHeaders.getFirst("Host") != "127.0.0.1:$port") {
                exchange.respond(404, "Not Found", "No matching ChatGPT sign-in was found.")
                return
            }
            val parameters = parseQuery(exchange.requestURI.rawQuery)
            val returnedState = parameters.singleValue("state")
            if (returnedState == null || !MessageDigest.isEqual(
                    returnedState.toByteArray(StandardCharsets.UTF_8),
                    expectedState.toByteArray(StandardCharsets.UTF_8),
                )) {
                result.completeExceptionally(IllegalStateException("The ChatGPT sign-in state did not match"))
                exchange.respond(400, "Invalid Sign-In", "The ChatGPT sign-in state did not match.")
                return
            }
            parameters.singleValue("error")?.let { providerError ->
                val description = parameters.singleValue("error_description")
                result.completeExceptionally(IllegalStateException(
                    description?.take(256) ?: "ChatGPT rejected sign-in: ${providerError.take(120)}",
                ))
                exchange.respond(400, "Sign-In Failed", "ChatGPT rejected the sign-in. Return to Gromozeka for details.")
                return
            }
            val code = parameters.singleValue("code")?.takeIf(String::isNotBlank)
            if (code == null || code.length > MAX_CALLBACK_VALUE_CHARS) {
                result.completeExceptionally(IllegalStateException("ChatGPT did not return a valid authorization code"))
                exchange.respond(400, "Sign-In Failed", "ChatGPT did not return a valid authorization code.")
                return
            }
            val clientId = parameters["client_id"]?.let { values ->
                values.singleOrNull()?.takeIf { it.isNotBlank() && it.length <= MAX_CLIENT_ID_CHARS }
                    ?: throw IllegalArgumentException("ChatGPT returned an invalid app registration")
            }
            result.complete(AuthorizationCallback(code, clientId))
            exchange.respond(
                200,
                "Sign-In Received",
                "Gromozeka received the ChatGPT sign-in. Return to the desktop app to see the result.",
            )
        } catch (error: Throwable) {
            result.completeExceptionally(error)
            runCatching { exchange.respond(400, "Sign-In Failed", "The ChatGPT callback was invalid.") }
        } finally {
            exchange.close()
        }
    }

    private fun providerError(body: String, status: Int): String {
        val code = runCatching {
            val payload = json.parseToJsonElement(body) as? JsonObject
            val error = payload?.get("error")
            when (error) {
                is JsonObject -> (error["code"] as? JsonPrimitive)?.contentOrNull
                is JsonPrimitive -> error.contentOrNull
                else -> null
            }
        }.getOrNull()
        return code?.take(128)?.let { "ChatGPT authentication failed ($it)." }
            ?: "ChatGPT authentication failed (HTTP $status)."
    }

    private fun parseQuery(raw: String?): Map<String, List<String>> {
        require(raw != null && raw.length <= MAX_CALLBACK_QUERY_CHARS) { "Invalid ChatGPT callback" }
        return raw.split('&').filter(String::isNotBlank).groupBy(
            keySelector = { URLDecoder.decode(it.substringBefore('='), StandardCharsets.UTF_8) },
            valueTransform = { URLDecoder.decode(it.substringAfter('=', ""), StandardCharsets.UTF_8) },
        )
    }

    private fun Map<String, List<String>>.singleValue(name: String): String? = get(name)?.singleOrNull()

    private fun HttpExchange.respond(status: Int, title: String, message: String) {
        val body = """
            <!doctype html><html lang="en"><meta charset="utf-8"><title>${html(title)}</title>
            <style>body{font:17px system-ui;max-width:36rem;margin:18vh auto;padding:24px;color:#202123}h1{font-size:26px}</style>
            <h1>${html(title)}</h1><p>${html(message)}</p></html>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "text/html; charset=utf-8")
        responseHeaders.set("Cache-Control", "no-store")
        responseHeaders.set("Referrer-Policy", "no-referrer")
        responseHeaders.set(
            "Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'",
        )
        sendResponseHeaders(status, body.size.toLong())
        responseBody.use { it.write(body) }
    }

    private fun html(value: String): String = buildString(value.length) {
        value.forEach { character ->
            append(when (character) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&#39;"
                else -> character
            })
        }
    }

    private suspend fun <T> CompletableFuture<T>.await(): T = suspendCancellableCoroutine { continuation ->
        whenComplete { value, error ->
            if (!continuation.isActive) return@whenComplete
            if (error == null) continuation.resume(value)
            else continuation.resumeWithException(error.cause ?: error)
        }
        continuation.invokeOnCancellation { cancel(true) }
    }

    private fun randomValue(): String = base64Url(ByteArray(32).also(random::nextBytes))
    private fun base64Url(value: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(value)
    private fun encoded(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    private data class AuthorizationCallback(val code: String, val clientId: String?)

    private companion object {
        const val CALLBACK_PATH = "/auth/callback"
        const val MAX_CALLBACK_QUERY_CHARS = 16 * 1024
        const val MAX_CALLBACK_VALUE_CHARS = 8 * 1024
        const val MAX_CLIENT_ID_CHARS = 2 * 1024
        const val MAX_TOKEN_RESPONSE_BYTES = 1024 * 1024
        val random = SecureRandom()
        val json = Json { ignoreUnknownKeys = true }
    }
}

internal interface OpenAiSiwcRemoteGateway {
    suspend fun session(): OpenAiSiwcSessionResponse
    suspend fun prepareAuthorization(redirectUri: String, codeChallenge: String): OpenAiSiwcAuthorizationResponse
    suspend fun checkpointRegistration(attemptId: String, returnedClientId: String?): String
    suspend fun importAuthorization(attemptId: String, tokenResponse: String): OpenAiSiwcSessionResponse
}

private class RemoteOpenAiSiwcGateway(
    private val remote: RemoteOpenAiSiwcClient,
) : OpenAiSiwcRemoteGateway {
    override suspend fun session(): OpenAiSiwcSessionResponse = remote.session()

    override suspend fun prepareAuthorization(
        redirectUri: String,
        codeChallenge: String,
    ): OpenAiSiwcAuthorizationResponse = remote.prepareAuthorization(redirectUri, codeChallenge)

    override suspend fun checkpointRegistration(attemptId: String, returnedClientId: String?): String =
        remote.checkpointRegistration(attemptId, returnedClientId)

    override suspend fun importAuthorization(
        attemptId: String,
        tokenResponse: String,
    ): OpenAiSiwcSessionResponse = remote.importAuthorization(attemptId, tokenResponse)
}
