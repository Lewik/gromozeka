package com.gromozeka.server

import com.gromozeka.domain.model.User
import com.gromozeka.domain.service.AuthenticationService
import com.gromozeka.infrastructure.ai.openai.siwc.OpenAiSiwcConnectionException
import com.gromozeka.infrastructure.ai.openai.siwc.OpenAiSiwcConnectionManager
import com.gromozeka.infrastructure.ai.openai.siwc.OpenAiSiwcConnectionSession
import com.gromozeka.infrastructure.ai.openai.siwc.OpenAiSiwcPreparedAuthorization
import com.gromozeka.remote.protocol.OpenAiSiwcAuthorizationPrepareRequest
import com.gromozeka.remote.protocol.OpenAiSiwcAuthorizationResponse
import com.gromozeka.remote.protocol.OpenAiSiwcConnectionStatus
import com.gromozeka.remote.protocol.OpenAiSiwcErrorResponse
import com.gromozeka.remote.protocol.OpenAiSiwcRegistrationCheckpointRequest
import com.gromozeka.remote.protocol.OpenAiSiwcRegistrationCheckpointResponse
import com.gromozeka.remote.protocol.OpenAiSiwcSessionResponse
import com.gromozeka.remote.protocol.OpenAiSiwcTokenImportRequest
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/openai-siwc")
internal class GromozekaOpenAiSiwcHttp(
    private val connections: OpenAiSiwcConnectionManager,
    private val authentication: AuthenticationService,
    private val settings: ServerHttpSettings,
) {
    @GetMapping("/session")
    suspend fun session(request: HttpServletRequest, response: HttpServletResponse) {
        request.requireOwner()
        response.noStore()
        response.writeJson(connections.session().toProtocol())
    }

    @PostMapping("/session/plan-usage-notice/acknowledgement")
    suspend fun acknowledgePlanUsageNotice(request: HttpServletRequest, response: HttpServletResponse) {
        request.requireOwner()
        val session = try {
            withContext(Dispatchers.IO) {
                connections.acknowledgePlanUsageNotice()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OpenAiSiwcConnectionException) {
            response.writeConnectionError(error)
            return
        }
        response.noStore()
        response.writeJson(session.toProtocol())
    }

    @PostMapping("/session/plan-usage/resume")
    suspend fun resumePlanUsage(request: HttpServletRequest, response: HttpServletResponse) {
        request.requireOwner()
        val session = try {
            withContext(Dispatchers.IO) {
                connections.resumePlanUsage()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OpenAiSiwcConnectionException) {
            response.writeConnectionError(error)
            return
        }
        response.noStore()
        response.writeJson(session.toProtocol())
    }

    @PostMapping("/authorizations")
    suspend fun prepare(request: HttpServletRequest, response: HttpServletResponse) {
        request.requireOwner()
        if (!request.isSecureTransport(settings)) {
            response.writeHttpError(HttpStatus.UPGRADE_REQUIRED, "ChatGPT credential transfer requires HTTPS")
            return
        }
        val payload = request.receive<OpenAiSiwcAuthorizationPrepareRequest>(response) ?: return
        val prepared = try {
            withContext(Dispatchers.IO) {
                connections.prepareAuthorization(payload.redirectUri, payload.codeChallenge)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OpenAiSiwcConnectionException) {
            response.writeConnectionError(error)
            return
        }
        response.noStore()
        response.writeJson(prepared.toProtocol(), HttpStatus.CREATED)
    }

    @PostMapping("/authorizations/registration")
    suspend fun checkpointRegistration(request: HttpServletRequest, response: HttpServletResponse) {
        request.requireOwner()
        if (!request.isSecureTransport(settings)) {
            response.writeHttpError(HttpStatus.UPGRADE_REQUIRED, "ChatGPT credential transfer requires HTTPS")
            return
        }
        val payload = request.receive<OpenAiSiwcRegistrationCheckpointRequest>(response) ?: return
        val clientId = try {
            withContext(Dispatchers.IO) {
                connections.checkpointRegistration(payload.attemptId, payload.returnedClientId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OpenAiSiwcConnectionException) {
            response.writeConnectionError(error)
            return
        }
        response.noStore()
        response.writeJson(OpenAiSiwcRegistrationCheckpointResponse(clientId))
    }

    @PostMapping("/authorizations/import")
    suspend fun importAuthorization(request: HttpServletRequest, response: HttpServletResponse) {
        request.requireOwner()
        if (!request.isSecureTransport(settings)) {
            response.writeHttpError(HttpStatus.UPGRADE_REQUIRED, "ChatGPT credential transfer requires HTTPS")
            return
        }
        val payload = request.receive<OpenAiSiwcTokenImportRequest>(response) ?: return
        val session = try {
            withContext(Dispatchers.IO) {
                connections.importAuthorization(payload.attemptId, payload.tokenResponse)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OpenAiSiwcConnectionException) {
            response.writeConnectionError(error)
            return
        }
        response.noStore()
        response.writeJson(session.toProtocol())
    }

    private suspend fun HttpServletRequest.requireOwner() {
        val user = requireAuthenticated(authentication).principal.user
        if (user.role != User.Role.OWNER) {
            throw HttpAuthenticationException(HttpStatus.FORBIDDEN, "Server owner permission is required")
        }
    }

    private suspend inline fun <reified T> HttpServletRequest.receive(response: HttpServletResponse): T? {
        val body = try {
            readBoundedBody(MAX_REQUEST_BYTES).decodeToString(throwOnInvalidSequence = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: HttpRequestBodyTooLarge) {
            response.writeHttpError(HttpStatus.PAYLOAD_TOO_LARGE, "ChatGPT sign-in request is too large")
            return null
        } catch (_: Exception) {
            response.writeHttpError(HttpStatus.BAD_REQUEST, "ChatGPT sign-in request could not be read")
            return null
        }
        return try {
            httpJson.decodeFromString<T>(body)
        } catch (_: IllegalArgumentException) {
            response.writeHttpError(HttpStatus.BAD_REQUEST, "ChatGPT sign-in request is invalid")
            null
        }
    }

    private fun HttpServletResponse.writeConnectionError(error: OpenAiSiwcConnectionException) {
        val status = when (error.code) {
            "sharing_not_enabled" -> HttpStatus.FORBIDDEN
            "authorization_expired" -> HttpStatus.GONE
            "authorization_not_found", "account_mismatch", "registration_mismatch" -> HttpStatus.CONFLICT
            else -> if (error.retryable) HttpStatus.BAD_GATEWAY else HttpStatus.BAD_REQUEST
        }
        noStore()
        writeJson(OpenAiSiwcErrorResponse(error.code, error.message ?: "ChatGPT sign-in failed.", error.retryable), status)
    }

    private fun HttpServletResponse.noStore() {
        setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
    }

    private fun OpenAiSiwcConnectionSession.toProtocol() = OpenAiSiwcSessionResponse(
        status = OpenAiSiwcConnectionStatus.valueOf(status.name),
        displayName = displayName,
        email = email,
        savedAt = savedAt,
        planUsageNoticeAcknowledged = planUsageNoticeAcknowledged,
        usageLimitPaused = usageLimitPaused,
    )

    private fun OpenAiSiwcPreparedAuthorization.toProtocol() = OpenAiSiwcAuthorizationResponse(
        attemptId = attemptId,
        authorizationUrl = authorizationUrl,
        state = state,
        tokenEndpoint = tokenEndpoint,
        resource = resource,
        existingClientId = existingClientId,
        expiresAtEpochMillis = expiresAtEpochMillis,
    )

    private companion object {
        const val MAX_REQUEST_BYTES = 2 * 1024 * 1024
    }
}
