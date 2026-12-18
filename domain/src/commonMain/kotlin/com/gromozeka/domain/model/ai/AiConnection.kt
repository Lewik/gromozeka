package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.SecretRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlin.jvm.JvmInline

@Serializable
@JsonClassDiscriminator("executionTargetKind")
sealed interface AiExecutionTarget {
    @Serializable
    @SerialName("server")
    data object Server : AiExecutionTarget

    @Serializable
    @SerialName("worker")
    data class Worker(
        val workerId: String,
    ) : AiExecutionTarget {
        init {
            require(workerId.isNotBlank()) { "AI execution target Worker id must not be blank" }
        }
    }
}

/**
 * Concrete way to reach an AI provider.
 *
 * A connection is account/endpoint/protocol and execution-location configuration,
 * not a model choice.
 * Concrete subclasses intentionally encode provider-specific auth and endpoint
 * shape, so impossible combinations fail at compile time instead of leaking into
 * runtime validation.
 */
@Serializable
@JsonClassDiscriminator("connectionKind")
sealed interface AiConnection {
    val id: Id
    val displayName: String
    val enabled: Boolean
    val kind: Kind
    val executionTarget: AiExecutionTarget

    @Serializable
    @JvmInline
    value class Id(val value: String) {
        init {
            require(value.isNotBlank()) { "AI connection id must not be blank" }
        }
    }

    /**
     * Hard-coded way Gromozeka knows how to connect to an AI provider.
     *
     * A kind is compile-time because each value implies adapter code, auth shape,
     * SDK behavior, and supported runtime features. Concrete [AiConnection]
     * values are runtime configuration instances of these kinds.
     */
    @Serializable
    enum class Kind(val provider: AiProvider) {
        OPENAI_API(AiProvider.OPENAI),
        OPENAI_SUBSCRIPTION(AiProvider.OPENAI),
        OPENAI_SIWC(AiProvider.OPENAI),
        GITHUB_COPILOT(AiProvider.OPENAI),
        OPENAI_COMPATIBLE(AiProvider.CUSTOM),
        ZAI_API(AiProvider.ZAI),
        SONIOX_API(AiProvider.SONIOX),
        ANTHROPIC_API(AiProvider.ANTHROPIC),
        ANTHROPIC_BEDROCK(AiProvider.ANTHROPIC),
        CLAUDE_CODE(AiProvider.ANTHROPIC),
        GEMINI_API(AiProvider.GOOGLE),
        OLLAMA(AiProvider.OLLAMA),
    }

    @Serializable
    @SerialName("openai_subscription")
    data class OpenAiSubscription(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = false,
        val webSearchEnabled: Boolean = true,
        override val quotaPacing: AiSubscriptionQuotaPacingPolicy = AiSubscriptionQuotaPacingPolicy(),
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
    ) : AiConnection, AiSubscriptionConnection {
        override val kind = Kind.OPENAI_SUBSCRIPTION

        init {
            validateDisplayName(displayName)
        }
    }

    @Serializable
    @SerialName("openai_siwc")
    data class OpenAiSiwc(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = false,
        val webSearchEnabled: Boolean = true,
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
    ) : AiConnection {
        override val kind = Kind.OPENAI_SIWC

        init {
            validateDisplayName(displayName)
            require(executionTarget == AiExecutionTarget.Server) {
                "ChatGPT SIWC currently requires Server execution"
            }
        }
    }

    @Serializable
    enum class GitHubCopilotAuthMode {
        SERVER_CLI,
        PER_USER_TOKEN,
    }

    @Serializable
    @SerialName("github_copilot")
    data class GitHubCopilot(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = false,
        val executablePath: String = "copilot",
        val copilotHomePath: String? = null,
        val authMode: GitHubCopilotAuthMode = GitHubCopilotAuthMode.SERVER_CLI,
        val requestTimeoutSeconds: Int = DEFAULT_REQUEST_TIMEOUT_SECONDS,
        val sessionIdleTimeoutSeconds: Int = DEFAULT_SESSION_IDLE_TIMEOUT_SECONDS,
        override val quotaPacing: AiSubscriptionQuotaPacingPolicy = AiSubscriptionQuotaPacingPolicy(),
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
    ) : AiConnection, AiSubscriptionConnection {
        override val kind = Kind.GITHUB_COPILOT

        init {
            validateDisplayName(displayName)
            require(executablePath.isNotBlank()) { "GitHub Copilot executable path must not be blank" }
            require(copilotHomePath == null || copilotHomePath.isNotBlank()) {
                "GitHub Copilot home path must not be blank"
            }
            require(requestTimeoutSeconds > 0) { "GitHub Copilot request timeout must be positive" }
            require(sessionIdleTimeoutSeconds > 0) { "GitHub Copilot session idle timeout must be positive" }
            require(
                executionTarget is AiExecutionTarget.Server ||
                    authMode == GitHubCopilotAuthMode.SERVER_CLI
            ) {
                "GitHub Copilot per-user token authentication requires the Server execution target"
            }
        }

        companion object {
            const val DEFAULT_REQUEST_TIMEOUT_SECONDS = 1_200
            const val DEFAULT_SESSION_IDLE_TIMEOUT_SECONDS = 300
        }
    }

    @Serializable
    @SerialName("openai_api")
    data class OpenAiApi(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = false,
        override val baseUrl: String? = null,
        override val apiKey: SecretRef? = null,
        val webSearchEnabled: Boolean = true,
        val responsesStreamingEnabled: Boolean = false,
        val responsesStoredContinuationEnabled: Boolean = false,
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
        override val httpSettings: AiHttpSettings = AiHttpSettings(),
        val responsesInputTokenCountEnabled: Boolean = true,
    ) : AiConnection, ConfigurableHttpAiConnection {
        override val kind = Kind.OPENAI_API

        init {
            validateDisplayName(displayName)
            AiHttpSettings.validateBaseUrl(baseUrl)
            validateOptionalBaseUrl(baseUrl)
        }
    }

    @Serializable
    @SerialName("openai_compatible")
    data class OpenAiCompatible(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = true,
        override val baseUrl: String,
        override val apiKey: SecretRef? = null,
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
        override val httpSettings: AiHttpSettings = AiHttpSettings(),
    ) : AiConnection, ConfigurableHttpAiConnection {
        override val kind = Kind.OPENAI_COMPATIBLE

        init {
            validateDisplayName(displayName)
            AiHttpSettings.validateBaseUrl(baseUrl)
            require(baseUrl.isNotBlank()) { "OpenAI-compatible base URL must not be blank" }
        }
    }

    @Serializable
    @SerialName("zai_api")
    data class ZaiApi(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = true,
        override val baseUrl: String = DEFAULT_BASE_URL,
        override val apiKey: SecretRef? = null,
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
        override val httpSettings: AiHttpSettings = AiHttpSettings(),
    ) : AiConnection, ConfigurableHttpAiConnection {
        override val kind = Kind.ZAI_API

        init {
            validateDisplayName(displayName)
            AiHttpSettings.validateBaseUrl(baseUrl)
            require(baseUrl.isNotBlank()) { "Z.AI API base URL must not be blank" }
        }

        companion object {
            const val DEFAULT_BASE_URL = "https://api.z.ai/api/paas/v4/"
        }
    }

    @Serializable
    @SerialName("soniox_api")
    data class SonioxApi(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = false,
        override val baseUrl: String? = null,
        override val apiKey: SecretRef? = null,
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
        override val httpSettings: AiHttpSettings = AiHttpSettings(),
    ) : AiConnection, ConfigurableHttpAiConnection {
        override val kind = Kind.SONIOX_API

        init {
            validateDisplayName(displayName)
            AiHttpSettings.validateBaseUrl(baseUrl)
            validateOptionalBaseUrl(baseUrl)
        }
    }

    @Serializable
    @SerialName("anthropic_api")
    data class AnthropicApi(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = true,
        override val baseUrl: String? = null,
        override val apiKey: SecretRef? = null,
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
        override val httpSettings: AiHttpSettings = AiHttpSettings(),
    ) : AiConnection, ConfigurableHttpAiConnection {
        override val kind = Kind.ANTHROPIC_API

        init {
            validateDisplayName(displayName)
            AiHttpSettings.validateBaseUrl(baseUrl)
            validateOptionalBaseUrl(baseUrl)
        }
    }

    @Serializable
    @SerialName("anthropic_bedrock")
    data class AnthropicBedrock(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = true,
        override val baseUrl: String? = null,
        override val awsRegion: String? = null,
        override val awsProfile: String? = null,
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
    ) : AiConnection, HttpAiConnection, AwsAiConnection {
        override val kind = Kind.ANTHROPIC_BEDROCK

        init {
            validateDisplayName(displayName)
            validateOptionalBaseUrl(baseUrl)
            validateOptionalAwsValue("region", awsRegion)
            validateOptionalAwsValue("profile", awsProfile)
        }
    }

    @Serializable
    @SerialName("claude_code")
    data class ClaudeCode(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = true,
        val executablePath: String = "claude",
        val maxCachedProcesses: Int = DEFAULT_MAX_CACHED_PROCESSES,
        val processIdleTtlMinutes: Int = DEFAULT_PROCESS_IDLE_TTL_MINUTES,
        override val quotaPacing: AiSubscriptionQuotaPacingPolicy = AiSubscriptionQuotaPacingPolicy(),
        override val executionTarget: AiExecutionTarget,
    ) : AiConnection, AiSubscriptionConnection {
        override val kind = Kind.CLAUDE_CODE

        init {
            validateDisplayName(displayName)
            require(executablePath.isNotBlank()) { "Claude Code executable path must not be blank" }
            require(maxCachedProcesses > 0) { "Claude Code cached process limit must be positive" }
            require(processIdleTtlMinutes > 0) { "Claude Code process idle TTL must be positive" }
            require(executionTarget is AiExecutionTarget.Worker) {
                "Claude Code execution target must be a Worker"
            }
        }

        companion object {
            const val DEFAULT_MAX_CACHED_PROCESSES = 10
            const val DEFAULT_PROCESS_IDLE_TTL_MINUTES = 60
        }
    }

    @Serializable
    @SerialName("gemini_api")
    data class GeminiApi(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = true,
        override val baseUrl: String? = null,
        override val apiKey: SecretRef? = null,
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
    ) : AiConnection, HttpAiConnection, ApiKeyAiConnection {
        override val kind = Kind.GEMINI_API

        init {
            validateDisplayName(displayName)
            validateOptionalBaseUrl(baseUrl)
        }
    }

    @Serializable
    @SerialName("ollama")
    data class Ollama(
        override val id: Id,
        override val displayName: String,
        override val enabled: Boolean = true,
        override val baseUrl: String,
        override val executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
    ) : AiConnection, HttpAiConnection {
        override val kind = Kind.OLLAMA

        init {
            validateDisplayName(displayName)
            require(baseUrl.isNotBlank()) { "Ollama base URL must not be blank" }
        }
    }

    interface HttpAiConnection {
        val baseUrl: String?
    }

    interface ApiKeyAiConnection {
        val apiKey: SecretRef?
    }

    interface ConfigurableHttpAiConnection : HttpAiConnection, ApiKeyAiConnection {
        val httpSettings: AiHttpSettings
    }

    interface AwsAiConnection {
        val awsRegion: String?
        val awsProfile: String?
    }

    companion object {
        private fun validateDisplayName(displayName: String) {
            require(displayName.isNotBlank()) { "AI connection display name must not be blank" }
        }

        private fun validateOptionalBaseUrl(baseUrl: String?) {
            require(baseUrl == null || baseUrl.isNotBlank()) { "AI connection base URL must not be blank" }
        }

        private fun validateOptionalAwsValue(name: String, value: String?) {
            require(value == null || value.isNotBlank()) { "AI connection AWS $name must not be blank" }
        }
    }
}
