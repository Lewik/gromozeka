package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiCatalog
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.presentation.ui.AgentMentionCandidate
import com.gromozeka.presentation.ui.AgentMentionResolution
import com.gromozeka.presentation.ui.ChatGptLogo
import com.gromozeka.presentation.ui.LocalTranslation
import com.gromozeka.presentation.ui.resolveAgentMention
import com.gromozeka.remote.protocol.OpenAiSiwcConnectionStatus
import com.gromozeka.remote.protocol.OpenAiSiwcSessionResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal const val OPENAI_SIWC_USAGE_LIMIT_ERROR_CODE = "subscription_sharing_usage_limit_exceeded"
internal const val CHATGPT_USAGE_SETTINGS_URL = "https://chatgpt.com/settings/usage"

internal fun AgentDefinition.isConfiguredForChatGptPlan(aiCatalog: AiCatalog): Boolean {
    val configuration = aiCatalog.modelConfigurations.firstOrNull {
        it.id == runtimeSelection.modelConfigurationId
    } ?: return false
    val connection = aiCatalog.connectionFor(configuration)
    return configuration.enabled &&
        connection?.enabled == true &&
        connection.kind == AiConnection.Kind.OPENAI_SIWC
}

internal fun OpenAiSiwcSessionResponse?.canUseChatGptPlan(): Boolean =
    this?.status == OpenAiSiwcConnectionStatus.CONNECTED && !usageLimitPaused

internal fun isChatGptPlanConfiguredForComposer(
    input: String,
    candidates: List<AgentMentionCandidate>,
    agents: List<AgentDefinition>,
    aiCatalog: AiCatalog,
): Boolean {
    val respondingAgentIds = when (val mention = resolveAgentMention(input, candidates)) {
        is AgentMentionResolution.Target -> setOf(mention.candidate.agentDefinitionId)
        is AgentMentionResolution.Invalid -> emptySet()
        AgentMentionResolution.None -> candidates.asSequence()
            .filter { it.connected && it.autoRespond }
            .mapTo(linkedSetOf()) { it.agentDefinitionId }
    }
    return agents.any { it.id in respondingAgentIds && it.isConfiguredForChatGptPlan(aiCatalog) }
}

internal fun Conversation.Message.isChatGptUsageLimitError(): Boolean =
    error?.type == OPENAI_SIWC_USAGE_LIMIT_ERROR_CODE

@Composable
internal fun ChatGptPlanUsageIndicator(modifier: Modifier = Modifier) {
    val translation = LocalTranslation.current
    val uriHandler = LocalUriHandler.current
    Row(
        modifier = modifier.fillMaxWidth().testTag("chatgpt-plan-usage"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChatGptLogo()
        Spacer(Modifier.width(8.dp))
        Text(
            translation.text("ai.siwc.plan_usage.active"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { uriHandler.openUri(CHATGPT_USAGE_SETTINGS_URL) }) {
            Text(translation.text("ai.siwc.plan_usage.manage"))
        }
    }
}

@Composable
internal fun ChatGptUsageLimitMessage(
    modifier: Modifier = Modifier,
    onResume: (suspend () -> Unit)? = null,
) {
    val translation = LocalTranslation.current
    val uriHandler = LocalUriHandler.current
    val coroutineScope = rememberCoroutineScope()
    var resuming by remember { mutableStateOf(false) }
    var resumeError by remember { mutableStateOf<String?>(null) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.small,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChatGptLogo()
                Spacer(Modifier.width(8.dp))
                Text("ChatGPT", style = MaterialTheme.typography.labelSmall)
            }
            Text(
                translation.text("ai.siwc.plan_usage.limit_title"),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                translation.text("ai.siwc.plan_usage.limit_body"),
                style = MaterialTheme.typography.bodySmall,
            )
            resumeError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { uriHandler.openUri(CHATGPT_USAGE_SETTINGS_URL) }) {
                    Text(translation.text("ai.siwc.plan_usage.manage"))
                }
                if (onResume != null) {
                    TextButton(
                        enabled = !resuming,
                        onClick = {
                            coroutineScope.launch {
                                resuming = true
                                resumeError = null
                                try {
                                    onResume()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    resumeError = error.message ?: error::class.simpleName
                                } finally {
                                    resuming = false
                                }
                            }
                        },
                    ) {
                        Text(translation.text("ai.siwc.plan_usage.resume"))
                    }
                }
            }
        }
    }
}
