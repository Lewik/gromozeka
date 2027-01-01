package com.gromozeka.e2e

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import com.gromozeka.client.ThreadVoiceClient
import com.gromozeka.client.ThreadVoiceClientSession
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationInitiator
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.presentation.AppComponents
import com.gromozeka.presentation.services.ClientPcmAudioStreamer
import com.gromozeka.presentation.services.ClientPcmAudioStreamingSession
import com.gromozeka.presentation.services.PTTEvent
import com.gromozeka.presentation.services.PttEventHandler
import com.gromozeka.presentation.services.PttPressToken
import com.gromozeka.presentation.ui.ClientPlatform
import com.gromozeka.presentation.ui.UiTestTag
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.ThreadVoiceSessionAvailabilityResponse
import com.gromozeka.remote.protocol.ThreadVoiceSessionEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionStateEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock

class ThreadVoiceRecordingE2eTest {
    @Test
    fun composerAndBothCornersStopThreadVoiceWithThePanelClosed() {
        val voice = RecordingFixture()
        runCompact("thread-voice-stop", voice) { client ->
            client.setCorners(UserDeviceSettings.CornerControlsPlacement.BOTH)
            client.openVoiceConversations(1)
            waitForTag(UiTestTag.MessageInput)
            onNodeWithTag(UiTestTag.SettingsTab.value).assertIsDisplayed()
            val stops = listOf(UiTestTag.PttButton.value, "corner-controls-left-ptt", "corner-controls-right-ptt")
            for ((index, stop) in stops.withIndex()) {
                openVoicePanel()
                startVoice()
                tap("side-panel-toggle")
                onNodeWithTag("conversation-side-panel").assertDoesNotExist()
                waitUntil(timeoutMillis = 30_000) { hasNode("ptt-recording-indicator") }
                for (side in listOf("left", "right")) {
                    onNodeWithTag("corner-controls-$side-recording-indicator", useUnmergedTree = true).assertIsDisplayed()
                }
                onNodeWithTag("thread-voice-global-stop").assertDoesNotExist()
                if (index == 0) saveScreenshot("thread-voice-compact-recording")
                onNodeWithTag(stop).assertIsDisplayed().performTouchInput {
                    if (index == 1) longClick() else click()
                }
                waitUntil(timeoutMillis = 30_000) {
                    voice.stops.get() == index + 1 && !hasNode("ptt-recording-indicator")
                }
                onNodeWithTag("composer-voice-error").assertDoesNotExist()
                assertEquals(0, voice.dictationCalls.get(), "Thread Voice Stop must not start a dictation gesture")
            }
            tap(UiTestTag.PttButton.value)
            waitUntil(timeoutMillis = 30_000) { voice.dictationCalls.get() > 0 }
        }
    }

    @Test
    fun headerStopRemainsAvailableAndMicrophoneFailureIsShownOnlyInItsConversation() {
        val voice = RecordingFixture()
        runCompact("thread-voice-error", voice) { client ->
            client.setCorners(UserDeviceSettings.CornerControlsPlacement.OFF)
            val (other, origin) = client.openVoiceConversations(2)
            waitForTag(UiTestTag.MessageInput)
            openVoicePanel()
            startVoice()
            onNodeWithTag("thread-voice-global-stop").assertIsDisplayed()
            tap("thread-voice-global-stop")
            waitUntil(timeoutMillis = 30_000) { voice.stops.get() == 1 && !hasNode("thread-voice-global-stop") }
            startVoice()
            tap("side-panel-toggle")
            onNodeWithTag("conversation-side-panel").assertDoesNotExist()
            client.selectConversation(other)
            waitUntil(timeoutMillis = 30_000) { hasNode("ptt-recording-indicator") }
            voice.failMicrophone()
            waitUntil(timeoutMillis = 30_000) { !hasNode("ptt-recording-indicator") }
            onNodeWithTag("composer-voice-error").assertDoesNotExist()

            client.selectConversation(origin)
            onNodeWithTag("conversation-side-panel").assertDoesNotExist()
            onNodeWithTag("composer-voice-error").assertIsDisplayed().assertTextContains("Fixture microphone disconnected")
            assertEquals(1, voice.stops.get(), "A failure is not a normal Stop")
            saveScreenshot("thread-voice-compact-error")
        }
    }

    private fun runCompact(name: String, voice: RecordingFixture, block: ComposeUiTest.(E2eClient) -> Unit) =
        runGromozekaUiTest(
            name, forceCompactLayout = true, clientPlatform = ClientPlatform.WEB_TOUCH,
            viewportWidth = 390, viewportHeight = 844, isolatedServer = true,
            configureComponents = voice::install, block = block,
        )

    private fun E2eClient.setCorners(placement: UserDeviceSettings.CornerControlsPlacement) {
        components.settingsService.saveSettings {
            val desktop = userDeviceSettings as UserDeviceSettings.Desktop
            copy(
                userDeviceSettings = desktop.copy(uiSettings = desktop.uiSettings.copy(
                    showTabsAtBottom = false, cornerControlsPlacement = placement,
                )),
                userProfile = userProfile.copy(speechSettings = userProfile.speechSettings.copy(
                    speechToText = userProfile.speechSettings.speechToText.copy(enabled = false),
                )),
            )
        }
    }

    private fun E2eClient.openVoiceConversations(count: Int): List<Conversation.Id> = runBlocking {
        val project = components.projectService.create("Voice recording", "Thread Voice control regression")
        val agent = components.aiConfigurationService.catalog.defaultAgentId
        List(count) { index ->
            val conversation = components.conversationService.create(
                projectId = project.id,
                participants = setOf(Conversation.Participant.User(components.authenticatedUser.id), Conversation.Participant.Agent(agent)),
                displayName = "Voice test ${index + 1}",
            )
            components.appViewModel.createTab(
                projectId = project.id, conversationId = conversation.id,
                setAsCurrent = true, initiator = ConversationInitiator.User,
            )
            conversation.id
        }
    }

    private fun E2eClient.selectConversation(id: Conversation.Id) = runBlocking {
        val app = components.appViewModel
        val index = app.tabState.value.tabs.indexOfFirst { it.conversationId == id }
        check(index >= 0)
        app.selectTab(index)
    }

    private fun ComposeUiTest.openVoicePanel() {
        tap("side-panel-toggle")
        tap("side-panel-section-menu")
        tap("side-panel-section-voice_and_translation")
    }

    private fun ComposeUiTest.startVoice() {
        val tag = "thread-voice-start"
        waitUntil(timeoutMillis = 30_000) {
            onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()?.config
                ?.let { SemanticsProperties.Disabled !in it } == true
        }
        tap(tag)
        waitUntil(timeoutMillis = 30_000) { hasNode("ptt-recording-indicator") }
    }

    private fun ComposeUiTest.tap(tag: String) = onNodeWithTag(tag).assertIsDisplayed().performTouchInput { click() }
    private fun ComposeUiTest.hasNode(tag: String) = onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private class RecordingFixture : ThreadVoiceClient, ClientPcmAudioStreamer {
        val stops = AtomicInteger()
        val dictationCalls = AtomicInteger()
        @Volatile private var captureFailure: CompletableDeferred<Throwable>? = null
        private var owner: User.Id? = null
        override val unavailableReason = null
        private val dictation = object : PttEventHandler {
            override val microphonePermissionRequired = true
            override fun initialize() = Unit
            override suspend fun requestMicrophonePermission() { dictationCalls.incrementAndGet() }
            override suspend fun handlePTTPress(token: PttPressToken) { dictationCalls.incrementAndGet() }
            override suspend fun handlePTTEvent(event: PTTEvent) { dictationCalls.incrementAndGet() }
            override suspend fun handlePTTRelease() { dictationCalls.incrementAndGet() }
        }

        fun install(components: AppComponents): AppComponents {
            owner = components.authenticatedUser.id
            return components.copy(threadVoiceService = this, pcmAudioStreamer = this, pttEventRouter = dictation)
        }

        override suspend fun availability() = ThreadVoiceSessionAvailabilityResponse(unavailableReason = null)

        override suspend fun start(request: StartThreadVoiceSessionRequest): ThreadVoiceClientSession {
            val updates = Channel<ThreadVoiceSessionEvent>(Channel.UNLIMITED)
            val now = Clock.System.now()
            val initial = ThreadVoiceSession(
                request.sessionId, request.conversationId, request.threadId, request.agentDefinitionId, checkNotNull(owner),
                ThreadVoiceSession.Status.PREPARING, revision = 0, createdAt = now, updatedAt = now,
            )
            updates.trySend(ThreadVoiceSessionStateEvent(initial.copy(status = ThreadVoiceSession.Status.ACTIVE, revision = 1))).getOrThrow()
            return object : ThreadVoiceClientSession {
                override val initialState = initial
                override val events = updates.receiveAsFlow()
                override suspend fun send(chunk: PcmAudioChunk) = Unit
                override suspend fun stop() {
                    stops.incrementAndGet()
                    updates.send(ThreadVoiceSessionStateEvent(initial.copy(status = ThreadVoiceSession.Status.STOPPED, revision = 2)))
                }
                override suspend fun cancel() { updates.close() }
                override suspend fun close() { updates.close() }
            }
        }

        override suspend fun start(scope: CoroutineScope, onChunk: suspend (PcmAudioChunk) -> Unit): ClientPcmAudioStreamingSession {
            val error = CompletableDeferred<Throwable>()
            captureFailure = error
            return object : ClientPcmAudioStreamingSession {
                override val failure = error
                override suspend fun stop() = Unit
                override suspend fun cancel() = Unit
            }
        }

        fun failMicrophone() { check(checkNotNull(captureFailure).complete(IllegalStateException("Fixture microphone disconnected"))) }
    }
}
