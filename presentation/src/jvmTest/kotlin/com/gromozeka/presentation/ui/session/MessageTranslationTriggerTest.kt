package com.gromozeka.presentation.ui.session

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.UserDeviceSettings
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class MessageTranslationTriggerTest {
    @Test
    fun contextRevisionRequestsAnUnchangedVisibleMessageAgain() = runDesktopComposeUiTest {
        val revision = mutableStateOf("prefix-1")
        var requests = 0
        val message = activityTestMessage(
            "translation-target",
            Conversation.Message.ContentItem.UserMessage("She approved it."),
        ).copy(role = Conversation.Message.Role.USER)

        setContent {
            val entry = rememberConversationTimeline(listOf(message), emptyMap(), emptyMap())
                .filterIsInstance<ConversationTimelineItem.Message>().single().entry
            MaterialTheme {
                MessageItem(
                    entry = entry,
                    translationSettings = UserDeviceSettings.MessageTranslationSettings.Resolved(
                        enabled = true,
                        targetLanguage = "ru",
                        displayMode = UserDeviceSettings.MessageTranslationSettings.DisplayMode.BELOW,
                    ),
                    translationContextRevision = revision.value,
                    onRequestTranslation = { _, _ -> requests += 1 },
                    loadArtifactContent = { byteArrayOf() },
                )
            }
        }

        waitForIdle()
        runOnIdle {
            assertEquals(1, requests)
            revision.value = "prefix-2"
        }
        waitForIdle()
        runOnIdle { assertEquals(2, requests) }
    }
}
