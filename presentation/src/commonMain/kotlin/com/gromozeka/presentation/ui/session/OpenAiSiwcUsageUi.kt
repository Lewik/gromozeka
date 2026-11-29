package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ai.AiCatalog
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.presentation.ui.LocalTranslation

internal const val OPENAI_SIWC_USAGE_LIMIT_ERROR_CODE = "subscription_sharing_usage_limit_exceeded"
internal const val CHATGPT_USAGE_SETTINGS_URL = "https://chatgpt.com/settings/usage"

internal fun AgentDefinition.usesChatGptPlan(aiCatalog: AiCatalog): Boolean {
    val configuration = aiCatalog.modelConfigurations.firstOrNull {
        it.id == runtimeSelection.modelConfigurationId
    } ?: return false
    val connection = aiCatalog.connectionFor(configuration)
    return configuration.enabled &&
        connection?.enabled == true &&
        connection.kind == AiConnection.Kind.OPENAI_SIWC
}

internal fun Conversation.Message.isChatGptUsageLimitError(): Boolean =
    error?.type == OPENAI_SIWC_USAGE_LIMIT_ERROR_CODE

@Composable
internal fun ChatGptPlanUsageIndicator(modifier: Modifier = Modifier) {
    val translation = LocalTranslation.current
    val uriHandler = LocalUriHandler.current
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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
internal fun ChatGptUsageLimitMessage(modifier: Modifier = Modifier) {
    val translation = LocalTranslation.current
    val uriHandler = LocalUriHandler.current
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
            Text("ChatGPT", style = MaterialTheme.typography.labelSmall)
            Text(
                translation.text("ai.siwc.plan_usage.limit_title"),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                translation.text("ai.siwc.plan_usage.limit_body"),
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = { uriHandler.openUri(CHATGPT_USAGE_SETTINGS_URL) }) {
                Text(translation.text("ai.siwc.plan_usage.manage"))
            }
        }
    }
}
