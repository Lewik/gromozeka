package com.gromozeka.server

import com.gromozeka.domain.model.AuthenticatedUser
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserSession
import com.gromozeka.domain.service.AuthenticationService
import com.gromozeka.infrastructure.ai.openai.siwc.OpenAiSiwcConnectionManager
import com.gromozeka.infrastructure.ai.openai.siwc.OpenAiSiwcConnectionSession
import com.gromozeka.infrastructure.ai.openai.siwc.OpenAiSiwcConnectionStatus
import com.gromozeka.infrastructure.ai.openai.siwc.OpenAiSiwcPreparedAuthorization
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.mockito.Mockito
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class GromozekaOpenAiSiwcHttpTest {
    @Test
    fun `owner prepares and imports desktop credentials without reflecting tokens`() = runBlocking<Unit> {
        val owner = testControlMcpCaller().user
        val authentication = authentication("owner-session", owner)
        val manager = RecordingManager()
        val settings = ServerHttpSettings()
        SpringHttpTestFixture(
            GromozekaOpenAiSiwcHttp(manager, authentication, settings),
            authentication = authentication,
            settings = settings,
        ).use { http ->
            val initial = http.perform(get("/api/openai-siwc/session").secureTestRequest("owner-session"))
            assertEquals(200, initial.status)
            assertEquals("no-store", initial.getHeader(HttpHeaders.CACHE_CONTROL))
            assertEquals("DISCONNECTED", initial.json().getValue("status").jsonPrimitive.content)

            val prepared = http.perform(
                post("/api/openai-siwc/authorizations")
                    .secureTestRequest("owner-session")
                    .contentType("application/json")
                    .content(buildJsonObject {
                        put("redirectUri", "http://127.0.0.1:49152/auth/callback")
                        put("codeChallenge", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
                    }.toString()),
            )
            assertEquals(201, prepared.status, prepared.contentAsString)
            assertEquals("attempt-1", prepared.json().getValue("attemptId").jsonPrimitive.content)
            assertFalse(prepared.contentAsString.contains("access-secret"))

            val checkpointed = http.perform(
                post("/api/openai-siwc/authorizations/registration")
                    .secureTestRequest("owner-session")
                    .contentType("application/json")
                    .content(buildJsonObject {
                        put("attemptId", "attempt-1")
                        put("returnedClientId", "issued-client")
                    }.toString()),
            )
            assertEquals(200, checkpointed.status, checkpointed.contentAsString)
            assertEquals("issued-client", checkpointed.json().getValue("clientId").jsonPrimitive.content)

            val imported = http.perform(
                post("/api/openai-siwc/authorizations/import")
                    .secureTestRequest("owner-session")
                    .contentType("application/json")
                    .content(buildJsonObject {
                        put("attemptId", "attempt-1")
                        put("tokenResponse", "{\"access_token\":\"access-secret\"}")
                    }.toString()),
            )
            assertEquals(200, imported.status, imported.contentAsString)
            assertEquals("CONNECTED", imported.json().getValue("status").jsonPrimitive.content)
            assertFalse(imported.contentAsString.contains("access-secret"))
            assertEquals("issued-client", manager.clientId)
            assertEquals("{\"access_token\":\"access-secret\"}", manager.tokenResponse)

            val acknowledged = http.perform(
                post("/api/openai-siwc/session/plan-usage-notice/acknowledgement")
                    .secureTestRequest("owner-session"),
            )
            assertEquals(200, acknowledged.status, acknowledged.contentAsString)
            assertEquals("true", acknowledged.json().getValue("planUsageNoticeAcknowledged").jsonPrimitive.content)
            assertEquals(1, manager.acknowledgementCalls)

            val resumed = http.perform(
                post("/api/openai-siwc/session/plan-usage/resume")
                    .secureTestRequest("owner-session"),
            )
            assertEquals(200, resumed.status, resumed.contentAsString)
            assertEquals("false", resumed.json().getValue("usageLimitPaused").jsonPrimitive.content)
            assertEquals(1, manager.resumeCalls)
        }
    }

    @Test
    fun `member is denied and credential import requires secure transport`() = runBlocking<Unit> {
        val member = testControlMcpCaller(User.Role.MEMBER).user
        val authentication = authentication("member-session", member)
        val manager = RecordingManager()
        val settings = ServerHttpSettings()
        SpringHttpTestFixture(
            GromozekaOpenAiSiwcHttp(manager, authentication, settings),
            authentication = authentication,
            settings = settings,
        ).use { http ->
            val denied = http.perform(get("/api/openai-siwc/session").secureTestRequest("member-session"))
            assertEquals(403, denied.status)

            val owner = testControlMcpCaller().user
            Mockito.`when`(authentication.authenticate("owner-session"))
                .thenReturn(AuthenticatedUser(owner, UserSession.Id("owner-session")))
            val insecure = http.perform(
                post("/api/openai-siwc/authorizations")
                    .secureTestRequest("owner-session")
                    .secure(false)
                    .with { request ->
                        request.scheme = "http"
                        request.serverPort = 80
                        request
                    }
                    .contentType("application/json")
                    .content("{}"),
            )
            assertEquals(426, insecure.status)
            assertEquals(0, manager.prepareCalls)
        }
    }

    private suspend fun authentication(token: String, user: User): AuthenticationService =
        Mockito.mock(AuthenticationService::class.java).also {
            Mockito.`when`(it.authenticate(token)).thenReturn(AuthenticatedUser(user, UserSession.Id(token)))
        }

    private fun org.springframework.mock.web.MockHttpServletResponse.json() =
        serverToolJson.parseToJsonElement(contentAsString).jsonObject

    private class RecordingManager : OpenAiSiwcConnectionManager {
        var prepareCalls = 0
        var clientId: String? = null
        var tokenResponse: String? = null
        var acknowledgementCalls = 0
        var resumeCalls = 0

        override fun session() = OpenAiSiwcConnectionSession(OpenAiSiwcConnectionStatus.DISCONNECTED)

        override fun prepareAuthorization(redirectUri: String, codeChallenge: String): OpenAiSiwcPreparedAuthorization {
            prepareCalls++
            return OpenAiSiwcPreparedAuthorization(
                attemptId = "attempt-1",
                authorizationUrl = "https://auth.openai.test/authorize",
                state = "state-1",
                tokenEndpoint = "https://auth.openai.test/token",
                resource = "https://api.openai.com/v1",
                existingClientId = null,
                expiresAtEpochMillis = 1_900_000_000_000L,
            )
        }

        override fun checkpointRegistration(attemptId: String, returnedClientId: String?): String {
            assertEquals("attempt-1", attemptId)
            return requireNotNull(returnedClientId).also { clientId = it }
        }

        override fun importAuthorization(
            attemptId: String,
            tokenResponse: String,
        ): OpenAiSiwcConnectionSession {
            assertEquals("attempt-1", attemptId)
            this.tokenResponse = tokenResponse
            return OpenAiSiwcConnectionSession(
                status = OpenAiSiwcConnectionStatus.CONNECTED,
                displayName = "Lev",
                email = "lev@example.test",
            )
        }

        override fun acknowledgePlanUsageNotice(): OpenAiSiwcConnectionSession {
            acknowledgementCalls++
            return OpenAiSiwcConnectionSession(
                status = OpenAiSiwcConnectionStatus.CONNECTED,
                displayName = "Lev",
                email = "lev@example.test",
                planUsageNoticeAcknowledged = true,
            )
        }

        override fun resumePlanUsage(): OpenAiSiwcConnectionSession {
            resumeCalls++
            return OpenAiSiwcConnectionSession(
                status = OpenAiSiwcConnectionStatus.CONNECTED,
                usageLimitPaused = false,
            )
        }
    }
}
