package com.gromozeka.infrastructure.ai.openai.siwc

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Service
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

enum class OpenAiSiwcConnectionStatus {
    DISCONNECTED,
    CONNECTED,
    REAUTH_REQUIRED,
}

data class OpenAiSiwcConnectionSession(
    val status: OpenAiSiwcConnectionStatus,
    val displayName: String? = null,
    val email: String? = null,
    val savedAt: String? = null,
    val planUsageNoticeAcknowledged: Boolean = false,
    val usageLimitPaused: Boolean = false,
)

data class OpenAiSiwcPreparedAuthorization(
    val attemptId: String,
    val authorizationUrl: String,
    val state: String,
    val tokenEndpoint: String,
    val resource: String,
    val existingClientId: String?,
    val expiresAtEpochMillis: Long,
)

class OpenAiSiwcConnectionException(
    val code: String,
    val retryable: Boolean,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

interface OpenAiSiwcConnectionManager {
    fun session(): OpenAiSiwcConnectionSession

    fun prepareAuthorization(redirectUri: String, codeChallenge: String): OpenAiSiwcPreparedAuthorization

    fun checkpointRegistration(attemptId: String, returnedClientId: String?): String

    fun importAuthorization(attemptId: String, tokenResponse: String): OpenAiSiwcConnectionSession

    fun acknowledgePlanUsageNotice(): OpenAiSiwcConnectionSession

    fun resumePlanUsage(): OpenAiSiwcConnectionSession
}

@Service
@Primary
@ConditionalOnProperty(
    name = ["gromozeka.runtime.server.enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
internal class OpenAiSiwcConnectionService(
    private val authService: OpenAiSiwcAuthService,
) : OpenAiSiwcAccessTokenProvider, OpenAiSiwcConnectionManager {
    private val random = SecureRandom()

    @Volatile
    private var pending: Pending? = null

    override suspend fun validAccessToken(deadlineNanos: Long): String =
        authService.validAccessToken(deadlineNanos)

    override fun resourceFailure(
        credentialFingerprint: String,
        error: OpenAiSiwcResourceError,
        deadlineNanos: Long,
    ) = authService.resourceFailure(credentialFingerprint, error, deadlineNanos)

    override fun session(): OpenAiSiwcConnectionSession = authService.session().toConnectionSession()

    override fun prepareAuthorization(
        redirectUri: String,
        codeChallenge: String,
    ): OpenAiSiwcPreparedAuthorization = connectionOperation {
        val createdAt = System.currentTimeMillis()
        val authorization = authService.prepareAuthorization(redirectUri, codeChallenge)
        val created = Pending(
            id = randomValue(),
            authorization = authorization,
            clientId = authorization.existingClientId,
            expiresAtEpochMillis = Math.addExact(createdAt, AUTHORIZATION_TTL_MILLIS),
        )
        synchronized(this) {
            pending = created
        }
        created.prepared()
    }

    override fun checkpointRegistration(
        attemptId: String,
        returnedClientId: String?,
    ): String = synchronized(this) {
        val current = activePending(attemptId)
        try {
            authService.checkpointRegistration(current.authorization, returnedClientId).also { clientId ->
                pending = current.copy(clientId = clientId)
            }
        } catch (error: OpenAiSiwcException) {
            if (!error.retryable) pending = null
            throw error.toConnectionException()
        } catch (error: IllegalArgumentException) {
            pending = null
            throw OpenAiSiwcConnectionException(
                code = "invalid_authorization",
                retryable = false,
                message = error.message ?: "The ChatGPT registration could not be saved.",
                cause = error,
            )
        }
    }

    override fun importAuthorization(
        attemptId: String,
        tokenResponse: String,
    ): OpenAiSiwcConnectionSession = synchronized(this) {
        val current = activePending(attemptId)
        val clientId = current.clientId ?: run {
            pending = null
            throw OpenAiSiwcConnectionException(
                code = "registration_not_checkpointed",
                retryable = false,
                message = "The ChatGPT registration was not saved before import.",
            )
        }
        try {
            authService.importAuthorization(current.authorization, clientId, tokenResponse)
                .toConnectionSession()
                .also { pending = null }
        } catch (error: OpenAiSiwcException) {
            if (!error.retryable) pending = null
            throw error.toConnectionException()
        } catch (error: IllegalArgumentException) {
            pending = null
            throw OpenAiSiwcConnectionException(
                code = "invalid_authorization",
                retryable = false,
                message = error.message ?: "The ChatGPT sign-in could not be imported.",
                cause = error,
            )
        }
    }

    override fun acknowledgePlanUsageNotice(): OpenAiSiwcConnectionSession = connectionOperation {
        authService.acknowledgePlanUsageNotice().toConnectionSession()
    }

    override fun resumePlanUsage(): OpenAiSiwcConnectionSession = connectionOperation {
        authService.resumePlanUsage().toConnectionSession()
    }

    private fun activePending(attemptId: String): Pending {
        val current = pending
            ?.takeIf { it.id == attemptId }
            ?: throw OpenAiSiwcConnectionException(
                code = "authorization_not_found",
                retryable = false,
                message = "The ChatGPT sign-in attempt is no longer active.",
            )
        if (System.currentTimeMillis() > current.expiresAtEpochMillis) {
            pending = null
            throw OpenAiSiwcConnectionException(
                code = "authorization_expired",
                retryable = false,
                message = "The ChatGPT sign-in attempt expired. Start it again.",
            )
        }
        return current
    }

    private fun OpenAiSiwcStoredState?.toConnectionSession(): OpenAiSiwcConnectionSession =
        OpenAiSiwcConnectionSession(
            status = when (this?.status) {
                OpenAiSiwcStoredState.Status.CONNECTED -> OpenAiSiwcConnectionStatus.CONNECTED
                OpenAiSiwcStoredState.Status.REAUTH_REQUIRED -> OpenAiSiwcConnectionStatus.REAUTH_REQUIRED
                OpenAiSiwcStoredState.Status.DISCONNECTED, null -> OpenAiSiwcConnectionStatus.DISCONNECTED
            },
            displayName = this?.identity?.name,
            email = this?.identity?.email,
            savedAt = this?.savedAt,
            planUsageNoticeAcknowledged = this?.planUsageNoticeAcknowledged == true,
            usageLimitPaused = this?.usageLimitPause != null,
        )

    private fun Pending.prepared() = OpenAiSiwcPreparedAuthorization(
        attemptId = id,
        authorizationUrl = authorization.url,
        state = authorization.state,
        tokenEndpoint = authorization.tokenEndpoint,
        resource = OPENAI_RESOURCE,
        existingClientId = authorization.existingClientId,
        expiresAtEpochMillis = expiresAtEpochMillis,
    )

    private fun randomValue(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(random::nextBytes))

    private inline fun <T> connectionOperation(operation: () -> T): T = try {
        operation()
    } catch (error: OpenAiSiwcException) {
        throw error.toConnectionException()
    } catch (error: IllegalArgumentException) {
        throw OpenAiSiwcConnectionException(
            code = "invalid_authorization",
            retryable = false,
            message = error.message ?: "The ChatGPT sign-in could not be prepared.",
            cause = error,
        )
    }

    private fun OpenAiSiwcException.toConnectionException() = OpenAiSiwcConnectionException(
        code = code,
        retryable = retryable,
        message = message ?: "ChatGPT sign-in failed.",
        cause = this,
    )

    private data class Pending(
        val id: String,
        val authorization: OpenAiSiwcAuthService.Authorization,
        val clientId: String?,
        val expiresAtEpochMillis: Long,
    )

    private companion object {
        const val OPENAI_RESOURCE = "https://api.openai.com/v1"
        val AUTHORIZATION_TTL_MILLIS = TimeUnit.MINUTES.toMillis(10)
    }
}
