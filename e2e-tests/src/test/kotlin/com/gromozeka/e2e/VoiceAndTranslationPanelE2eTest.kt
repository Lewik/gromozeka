package com.gromozeka.e2e

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.gromozeka.presentation.ui.ClientPlatform
import com.gromozeka.presentation.ui.UiTestTag
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test

class VoiceAndTranslationPanelE2eTest {
    @Test
    fun settingsAreInTheWideSidePanel() = verifyPanel(compact = false)

    @Test
    fun settingsAreInTheCompactSidePanel() = verifyPanel(compact = true)

    private fun verifyPanel(compact: Boolean) {
        val scenario = if (compact) "voice-and-translation-compact" else "voice-and-translation-wide"
        runGromozekaUiTest(
            scenarioName = scenario,
            forceCompactLayout = compact,
            clientPlatform = if (compact) ClientPlatform.WEB_TOUCH else ClientPlatform.DESKTOP,
            viewportWidth = if (compact) 390 else 1280,
            viewportHeight = 844,
            isolatedServer = true,
        ) { client ->
            val project = runBlocking {
                client.components.projectService.create(
                    name = "Voice and translation ${UUID.randomUUID().toString().take(8)}",
                    description = "Project for side panel verification",
                )
            }
            val newConversation = UiTestTag.NewSessionButton(project.id.value)
            waitForTag(newConversation)
            onNodeWithTag(newConversation.value).performClick()
            waitForTag(UiTestTag.MessageInput)
            onNodeWithTag("thread-voice-start").assertDoesNotExist()
            onNodeWithTag("message-translation-controls").assertDoesNotExist()

            val toggle = onNodeWithTag("side-panel-toggle")
            val menu = onNodeWithTag("side-panel-section-menu")
            val section = onNodeWithTag("side-panel-section-voice_and_translation")
            if (compact) toggle.performTouchInput { click() }
            menu.assertIsDisplayed().performTouchInput { click() }
            waitUntil(timeoutMillis = 30_000) {
                onAllNodesWithTag("side-panel-section-voice_and_translation").fetchSemanticsNodes().isNotEmpty()
            }
            section.performTouchInput { click() }.assertDoesNotExist()
            onNodeWithTag("thread-voice-start").assertIsDisplayed()
            onNodeWithTag("message-translation-controls").assertIsDisplayed()
            saveScreenshot(scenario)

            toggle.performTouchInput { click() }
            onNodeWithTag("thread-voice-start").assertDoesNotExist()
            onNodeWithTag("message-translation-controls").assertDoesNotExist()
            waitForTag(UiTestTag.MessageInput)
            toggle.performTouchInput { click() }
            onNodeWithTag("thread-voice-start").assertIsDisplayed()
            onNodeWithTag("message-translation-controls").assertIsDisplayed()
        }
    }
}
