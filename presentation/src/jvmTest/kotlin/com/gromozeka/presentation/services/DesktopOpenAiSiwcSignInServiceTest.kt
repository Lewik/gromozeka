package com.gromozeka.presentation.services

import com.gromozeka.remote.protocol.OpenAiSiwcAuthorizationResponse
import com.gromozeka.remote.protocol.OpenAiSiwcConnectionStatus
import com.gromozeka.remote.protocol.OpenAiSiwcSessionResponse
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopOpenAiSiwcSignInServiceTest {
    private val provider = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val providerBase = "http://127.0.0.1:${provider.address.port}"
    private val tokenRequests = AtomicInteger()
    private var tokenStatus = 200
    private var tokenBodyRelease: CountDownLatch? = null
    private var tokenHeadersSent: CountDownLatch? = null

    init {
        provider.createContext("/oauth/token", ::token)
        provider.start()
    }

    @AfterTest
    fun close() {
        provider.stop(0)
    }

    @Test
    fun `desktop receives loopback callback exchanges code locally and imports credentials`() = runBlocking {
        val gateway = RecordingGateway("$providerBase/oauth/token")
        val browserClient = HttpClient.newHttpClient()
        val service = DesktopOpenAiSiwcSignInService(
            remote = gateway,
            openBrowser = {
                val response = browserClient.send(
                    HttpRequest.newBuilder(URI.create(
                        "${gateway.redirectUri}?code=authorization-code&state=${gateway.state}&client_id=issued-client",
                    )).GET().build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(200, response.statusCode())
                assertTrue(response.body().contains("Sign-In Received"))
            },
            providerHttpClient = HttpClient.newHttpClient(),
        )

        val connected = service.signIn()

        assertEquals(OpenAiSiwcConnectionStatus.CONNECTED, connected.status)
        assertEquals("issued-client", gateway.checkpointedClientId)
        assertTrue(gateway.importedTokenResponse?.contains("access-secret") == true)
        assertTrue(gateway.redirectUri.startsWith("http://127.0.0.1:"))
        assertTrue(gateway.redirectUri.endsWith("/auth/callback"))
    }

    @Test
    fun `desktop checkpoints issued client before a failed code exchange`() = runBlocking {
        tokenStatus = 400
        val gateway = RecordingGateway("$providerBase/oauth/token")
        val service = DesktopOpenAiSiwcSignInService(
            remote = gateway,
            openBrowser = { callback(gateway, "issued-client") },
            providerHttpClient = HttpClient.newHttpClient(),
        )

        assertFailsWith<IllegalStateException> { service.signIn() }

        assertEquals("issued-client", gateway.checkpointedClientId)
        assertEquals(null, gateway.importedTokenResponse)
        assertEquals(1, tokenRequests.get())
    }

    @Test
    fun `desktop rejects a returning registration mismatch before token exchange`() = runBlocking {
        val gateway = RecordingGateway("$providerBase/oauth/token", existingClientId = "saved-client")
        val service = DesktopOpenAiSiwcSignInService(
            remote = gateway,
            openBrowser = { callback(gateway, "different-client") },
            providerHttpClient = HttpClient.newHttpClient(),
        )

        val error = assertFailsWith<IllegalStateException> { service.signIn() }

        assertTrue(error.message.orEmpty().contains("different app registration"))
        assertEquals(0, tokenRequests.get())
        assertEquals(null, gateway.importedTokenResponse)
    }

    @Test
    fun `token response body cannot outlive the desktop exchange deadline`() = runBlocking {
        val release = CountDownLatch(1)
        val headersSent = CountDownLatch(1)
        tokenBodyRelease = release
        tokenHeadersSent = headersSent
        val gateway = RecordingGateway("$providerBase/oauth/token")
        val service = DesktopOpenAiSiwcSignInService(
            remote = gateway,
            openBrowser = { callback(gateway, "issued-client") },
            providerHttpClient = HttpClient.newHttpClient(),
            tokenExchangeTimeout = Duration.ofMillis(300),
        )
        val started = System.nanoTime()

        try {
            assertFailsWith<kotlinx.coroutines.TimeoutCancellationException> {
                withTimeout(3_000) { service.signIn() }
            }
        } finally {
            release.countDown()
        }
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertEquals(0L, headersSent.count, "The provider must have sent headers before the timeout")
        assertTrue(elapsedMillis < 2_000, "Token response exceeded its deadline: ${elapsedMillis}ms")
        assertEquals(1, tokenRequests.get())
        assertEquals(null, gateway.importedTokenResponse)
    }

    private fun token(exchange: HttpExchange) {
        tokenRequests.incrementAndGet()
        val form = parseQuery(exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8))
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("issued-client", form["client_id"])
        assertEquals("authorization-code", form["code"])
        assertEquals("https://api.openai.com/v1", form["resource"])
        assertEquals("S256", form["code_verifier"]?.let { verifier ->
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)),
            )
            if (challenge == RecordingGateway.lastChallenge) "S256" else null
        })
        if (tokenStatus != 200) {
            exchange.json(tokenStatus, """{"error":"invalid_grant"}""")
            return
        }
        val response = """{
            "token_type":"Bearer","access_token":"access-secret","refresh_token":"refresh-secret",
            "expires_in":3600,"scope":"openid chatgpt.tokens.use.direct","id_token":"identity"
        }"""
        val release = tokenBodyRelease
        if (release != null) exchange.stalledJson(response, release)
        else exchange.json(200, response)
    }

    private fun parseQuery(value: String): Map<String, String> = value.split('&').associate {
        URLDecoder.decode(it.substringBefore('='), StandardCharsets.UTF_8) to
            URLDecoder.decode(it.substringAfter('=', ""), StandardCharsets.UTF_8)
    }

    private fun HttpExchange.json(status: Int, value: String) {
        val body = value.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(status, body.size.toLong())
        responseBody.use { it.write(body) }
        close()
    }

    private fun HttpExchange.stalledJson(value: String, release: CountDownLatch) {
        val body = value.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(200, body.size.toLong())
        responseBody.write(body, 0, 1)
        responseBody.flush()
        tokenHeadersSent?.countDown()
        release.await(5, TimeUnit.SECONDS)
        runCatching { responseBody.write(body, 1, body.size - 1) }
        runCatching { responseBody.close() }
        close()
    }

    private fun callback(gateway: RecordingGateway, clientId: String) {
        val response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create(
                "${gateway.redirectUri}?code=authorization-code&state=${gateway.state}&client_id=$clientId",
            )).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(200, response.statusCode())
    }

    private class RecordingGateway(
        private val tokenEndpoint: String,
        private val existingClientId: String? = null,
    ) : OpenAiSiwcRemoteGateway {
        lateinit var redirectUri: String
        val state = "expected-state"
        var checkpointedClientId: String? = null
        var importedTokenResponse: String? = null

        override suspend fun session() = OpenAiSiwcSessionResponse(OpenAiSiwcConnectionStatus.DISCONNECTED)

        override suspend fun acknowledgePlanUsageNotice() = OpenAiSiwcSessionResponse(
            status = OpenAiSiwcConnectionStatus.CONNECTED,
            planUsageNoticeAcknowledged = true,
        )

        override suspend fun resumePlanUsage() = OpenAiSiwcSessionResponse(
            status = OpenAiSiwcConnectionStatus.CONNECTED,
            usageLimitPaused = false,
        )

        override suspend fun prepareAuthorization(
            redirectUri: String,
            codeChallenge: String,
        ): OpenAiSiwcAuthorizationResponse {
            this.redirectUri = redirectUri
            lastChallenge = codeChallenge
            return OpenAiSiwcAuthorizationResponse(
                attemptId = "attempt-1",
                authorizationUrl = "https://auth.openai.test/authorize?redirect_uri=${encoded(redirectUri)}",
                state = state,
                tokenEndpoint = tokenEndpoint,
                resource = "https://api.openai.com/v1",
                existingClientId = existingClientId,
                expiresAtEpochMillis = System.currentTimeMillis() + 60_000,
            )
        }

        override suspend fun checkpointRegistration(attemptId: String, returnedClientId: String?): String {
            assertEquals("attempt-1", attemptId)
            if (existingClientId != null && returnedClientId != null && existingClientId != returnedClientId) {
                throw IllegalStateException("ChatGPT returned a different app registration")
            }
            return (returnedClientId ?: existingClientId ?: error("Missing client ID"))
                .also { checkpointedClientId = it }
        }

        override suspend fun importAuthorization(
            attemptId: String,
            tokenResponse: String,
        ): OpenAiSiwcSessionResponse {
            assertEquals("attempt-1", attemptId)
            importedTokenResponse = tokenResponse
            return OpenAiSiwcSessionResponse(
                status = OpenAiSiwcConnectionStatus.CONNECTED,
                displayName = "Lev",
                email = "lev@example.test",
            )
        }

        private fun encoded(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

        companion object {
            var lastChallenge: String? = null
        }
    }
}
