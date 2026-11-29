package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.gromozeka.domain.model.Conversation
import com.gromozeka.presentation.services.translation.data.EnglishTranslation
import com.gromozeka.presentation.ui.GromozekaTheme
import com.gromozeka.presentation.ui.TranslationProvider
import kotlin.test.Test
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class OpenAiSiwcUsageRenderingTest {
    @Test
    fun `usage limit renders one managed card without the generic technical diagnostic`() =
        runDesktopComposeUiTest {
            val technicalDiagnostic = "status=200 attempts=1 provider_code=subscription_sharing_usage_limit_exceeded"
            val message = Conversation.Message(
                id = Conversation.Message.Id("usage-limit"),
                conversationId = Conversation.Id("conversation"),
                role = Conversation.Message.Role.SYSTEM,
                content = listOf(
                    Conversation.Message.ContentItem.System(
                        level = Conversation.Message.ContentItem.System.SystemLevel.ERROR,
                        content = technicalDiagnostic,
                    ),
                    Conversation.Message.ContentItem.System(
                        level = Conversation.Message.ContentItem.System.SystemLevel.ERROR,
                        content = "Separate diagnostic",
                    ),
                ),
                createdAt = Instant.fromEpochMilliseconds(0),
                error = Conversation.Message.GenerationError(
                    message = technicalDiagnostic,
                    type = OPENAI_SIWC_USAGE_LIMIT_ERROR_CODE,
                ),
            )
            val translation = EnglishTranslation()

            setContent {
                TranslationProvider(translation) {
                    GromozekaTheme {
                        Column {
                            rememberConversationTimeline(listOf(message), emptyMap(), emptyMap())
                                .filterIsInstance<ConversationTimelineItem.Message>()
                                .forEach { item ->
                                    MessageItem(item.entry, loadArtifactContent = { byteArrayOf() })
                                }
                        }
                    }
                }
            }

            onNodeWithText(translation.text("ai.siwc.plan_usage.limit_title")).assertExists()
            onNodeWithText(translation.text("ai.siwc.plan_usage.manage")).assertExists()
            onNodeWithText(technicalDiagnostic, substring = true).assertDoesNotExist()
            onNodeWithText("Separate diagnostic").assertExists()
        }
}
