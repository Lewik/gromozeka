package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import com.gromozeka.presentation.services.ThreadVoicePhase
import com.gromozeka.presentation.services.translation.LocalizedText
import com.gromozeka.presentation.ui.AgentMentionCandidate
import com.gromozeka.presentation.ui.GromozekaTheme
import com.gromozeka.presentation.ui.LocalTranslation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class ThreadVoiceControlsLayoutTest {
    private val conversation = Conversation(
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

    @Test
    fun compactControlsWrapWithoutLeavingTheViewport() = runComposeUiTest {
        setContent {
            GromozekaTheme {
                Column(Modifier.width(393.dp)) {
                    MessageTranslationControl(
                        settings = UserDeviceSettings.MessageTranslationSettings(enabled = true),
                        threadId = "thread",
                        interfaceLanguage = "ru",
                        onChange = {},
                    )
                    ThreadVoiceControl(
                        conversation = conversation,
                        conversationTitle = "Long planning conversation",
                        candidates = listOf(AgentMentionCandidate(
                            AgentDefinition.Id("agent"), "Long Agent Display Name", "@agent", connected = true,
                        )),
                        selectedAgentId = AgentDefinition.Id("agent"),
                        onSelectAgent = {},
                        state = ThreadVoiceControllerState(audioInputs = listOf(AudioInput(
                            AudioInput.Id("mic"), "Very Long External Conference Microphone", isDefault = true,
                        ))),
                        selectedAudioInputId = AudioInput.Id("mic"),
                        onSelectAudioInput = {},
                        onStart = {},
                    )
                }
            }
        }

        for (text in listOf("Translate", "Long Agent Display Name", "Very Long External Conference Microphone")) {
            val bounds = onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.left >= 0f && bounds.right <= 393f, "$text leaves compact viewport: $bounds")
        }
    }

    @Test
    fun availabilityAndActionFailuresAreVisible() = runComposeUiTest {
        val state = mutableStateOf(ThreadVoiceControllerState(
            audioInputs = listOf(AudioInput.SystemDefault),
            unavailableReason = LocalizedText.Literal("Soniox is unavailable"),
        ))
        setContent {
            GromozekaTheme {
                ThreadVoiceControl(
                    conversation = conversation,
                    conversationTitle = "Planning",
                    candidates = listOf(AgentMentionCandidate(
                        AgentDefinition.Id("agent"), "Luna", "@luna", connected = true,
                    )),
                    selectedAgentId = AgentDefinition.Id("agent"),
                    onSelectAgent = {},
                    state = state.value,
                    actionError = state.value.error?.resolve(LocalTranslation.current),
                    selectedAudioInputId = AudioInput.SystemDefault.id,
                    onSelectAudioInput = {},
                    onStart = {},
                )
            }
        }

        onNodeWithText("Soniox is unavailable").assertIsDisplayed()
        onNodeWithTag("thread-voice-start").assertIsNotEnabled()

        runOnIdle {
            state.value = state.value.copy(
                unavailableReason = null,
                error = LocalizedText.Literal("Microphone failed"),
            )
        }
        waitForIdle()
        onNodeWithText("Microphone failed").assertIsDisplayed()
        onNodeWithTag("thread-voice-start").assertIsEnabled()
    }

    @Test
    fun panelCanCloseWithoutResettingTheAgentOrHidingTheHeaderStop() = runComposeUiTest {
        val first = AgentMentionCandidate(AgentDefinition.Id("agent"), "First agent", "@first", connected = true)
        val second = AgentMentionCandidate(AgentDefinition.Id("second"), "Second agent", "@second", connected = true)
        val candidates = listOf(first, second)
        val visible = mutableStateOf(true)
        val idle = ThreadVoiceControllerState(audioInputs = listOf(AudioInput.SystemDefault), unavailableReason = null)
        val voice = mutableStateOf(idle)
        var stopCount = 0
        setContent {
            GromozekaTheme {
                var selected by rememberThreadVoiceAgentSelection(conversation.id, candidates)
                Column {
                    voice.value.recordingControl {
                        stopCount++
                        voice.value = idle
                    }?.let { ThreadVoiceGlobalIndicator(it) }
                    TextButton(onClick = { visible.value = !visible.value }) { Text("Toggle panel") }
                    if (visible.value) {
                        ThreadVoiceControl(
                            conversation = conversation,
                            conversationTitle = "Planning",
                            candidates = candidates,
                            selectedAgentId = selected,
                            onSelectAgent = { selected = it },
                            state = voice.value,
                            selectedAudioInputId = AudioInput.SystemDefault.id,
                            onSelectAudioInput = {},
                            onStart = { voice.value = idle.copy(phase = ThreadVoicePhase.ACTIVE, target = it) },
                        )
                    }
                }
            }
        }

        onNodeWithText("First agent").performClick()
        onNodeWithText("Second agent").performClick()
        onNodeWithText("Toggle panel").performClick()
        onNodeWithTag("thread-voice-start").assertDoesNotExist()
        onNodeWithText("Toggle panel").performClick()
        onNodeWithText("Second agent").assertIsDisplayed()
        onNodeWithTag("thread-voice-start").performClick().assertIsNotEnabled()
        onNodeWithText("Stop").assertDoesNotExist()

        onNodeWithText("Toggle panel").performClick()
        runOnIdle {
            assertEquals(second.agentDefinitionId, voice.value.target?.agentDefinitionId)
            assertEquals(ThreadVoicePhase.ACTIVE, voice.value.phase)
            assertEquals(0, stopCount)
        }
        onNodeWithText("Voice · Second agent").assertIsDisplayed().performTouchInput { click() }
        onNodeWithText("Voice · Second agent").assertDoesNotExist()
        runOnIdle { assertEquals(1, stopCount) }
    }
}
