package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.presentation.services.ThreadVoiceControllerState
import com.gromozeka.presentation.ui.AgentMentionCandidate
import com.gromozeka.presentation.ui.GromozekaTheme
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Instant

class ThreadVoiceControlsLayoutTest {
    @Test
    fun compactControlsWrapWithoutLeavingTheViewport() = runComposeUiTest {
        val conversation = Conversation(
            id = Conversation.Id("conversation"),
            projectId = Project.Id("project"),
            participants = setOf(
                Conversation.Participant.User(com.gromozeka.domain.model.User.Id("user")),
                Conversation.Participant.Agent(AgentDefinition.Id("agent")),
            ),
            currentThread = Conversation.Thread.Id("thread"),
            createdAt = Instant.parse("2026-12-21T18:00:00Z"),
            updatedAt = Instant.parse("2026-12-21T18:00:00Z"),
        )
        setContent {
            GromozekaTheme {
                Column(Modifier.width(393.dp)) {
                    MessageTranslationControl(
                        settings = UserDeviceSettings.MessageTranslationSettings(enabled = true),
                        threadId = "thread",
                        interfaceLanguage = "ru",
                        onChange = {},
                    )
                    ThreadVoiceComposerControl(
                        conversation = conversation,
                        conversationTitle = "Long planning conversation",
                        candidates = listOf(AgentMentionCandidate(
                            AgentDefinition.Id("agent"), "Long Agent Display Name", "@agent", connected = true,
                        )),
                        state = ThreadVoiceControllerState(audioInputs = listOf(AudioInput(
                            AudioInput.Id("mic"), "Very Long External Conference Microphone", isDefault = true,
                        ))),
                        selectedAudioInputId = AudioInput.Id("mic"),
                        onSelectAudioInput = {},
                        onStart = {},
                        onStop = {},
                    )
                }
            }
        }

        for (text in listOf("Translate", "Long Agent Display Name", "Very Long External Conference Microphone")) {
            val bounds = onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.left >= 0f && bounds.right <= 393f, "$text leaves compact viewport: $bounds")
        }
    }
}
