package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.User
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalTestApi::class)
class MessageAuthorLineTest {
    private val sentAt = LocalDateTime(2026, 12, 25, 12, 3, 4).toInstant(TimeZone.currentSystemDefault())

    @Test
    fun userAndAgentEachHaveOneTimestampEvenWhenTheMessageHasMultipleBlocks() =
        runDesktopComposeUiTest(width = 393, height = 620) {
            val now = mutableStateOf(sentAt + 17.minutes)
            val userMessage = activityTestMessage("question", Conversation.Message.ContentItem.UserMessage("Question"))
                .copy(role = Conversation.Message.Role.USER, author = Conversation.Message.Author.User(User.Id("user"), "Lev"),
                    createdAt = sentAt)
            val agentMessage = activityTestMessage("answer", Conversation.Message.ContentItem.AssistantMessage(
                Conversation.Message.StructuredText("First paragraph.\n\nSecond paragraph."),
            )).copy(author = Conversation.Message.Author.Agent(AgentDefinition.Id("agent"), "Agent"), createdAt = sentAt)

            setContent {
                MaterialTheme {
                    Column {
                        val entries = rememberConversationTimeline(listOf(userMessage, agentMessage), emptyMap(), emptyMap())
                        entries.filterIsInstance<ConversationTimelineItem.Message>().forEach { item ->
                            key(item.key) {
                                MessageItem(item.entry, isCompactLayout = true, timestampNow = { now.value },
                                    loadArtifactContent = { byteArrayOf() })
                            }
                        }
                    }
                }
            }

            onNodeWithText("Lev").assertIsDisplayed()
            onNodeWithText("Agent").assertIsDisplayed()
            onAllNodes(hasText("12:03"), useUnmergedTree = true).assertCountEquals(2)
            onAllNodes(hasText("17 minutes ago", substring = true), useUnmergedTree = true).assertCountEquals(2)
            runOnIdle { now.value += 1.minutes }
            onAllNodes(hasText("18 minutes ago", substring = true), useUnmergedTree = true).assertCountEquals(2)
            onAllNodes(hasText("12:03"), useUnmergedTree = true).assertCountEquals(2)
        }

    @Test
    fun aLongAuthorCannotPushTheTimeOffItsLineAndTapRevealsTheHiddenAge() =
        runDesktopComposeUiTest(width = 260, height = 220) {
            val author = "A very long author name with extra voice metadata · RU · 00:27–00:33"
            setContent {
                MaterialTheme { MessageAuthorLine(author, sentAt, { sentAt + 17.minutes }, detailsEnabled = true) }
            }

            val authorBounds = onNodeWithText(author, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val clockBounds = onNodeWithText("12:03", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(abs(authorBounds.top - clockBounds.top) <= 1f, "Local time must stay in the author line")
            onAllNodes(hasText("17 minutes ago", substring = true), useUnmergedTree = true).assertCountEquals(0)

            onNode(hasText("12:03") and hasClickAction()).performTouchInput { click() }
            onNodeWithText("2026-12-25 12:03:04", substring = true, useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("17 minutes ago", useUnmergedTree = true).assertIsDisplayed()
        }

    @Test
    fun timestampDoesNotAddACompetingClickTargetInThreadSelectionMode() =
        runDesktopComposeUiTest(width = 393, height = 160) {
            val message = activityTestMessage("selectable", Conversation.Message.ContentItem.UserMessage("Select me"))
                .copy(role = Conversation.Message.Role.USER, author = Conversation.Message.Author.User(User.Id("user"), "Lev"),
                    createdAt = sentAt)
            setContent {
                MaterialTheme {
                    val entry = rememberConversationTimeline(listOf(message), emptyMap(), emptyMap())
                        .filterIsInstance<ConversationTimelineItem.Message>().single().entry
                    MessageItem(entry, messageSelectionEnabled = true, timestampNow = { sentAt },
                        loadArtifactContent = { byteArrayOf() })
                }
            }
            onNodeWithText("12:03", useUnmergedTree = true).assertIsDisplayed()
            onAllNodes(hasText("12:03") and hasClickAction()).assertCountEquals(0)
        }
}
