package com.gromozeka.presentation.services

import com.gromozeka.client.RealtimeTranscriptionClient
import com.gromozeka.client.RealtimeTranscriptionRemoteSession
import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.MessageInputContext
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.SpeechAudioSource
import com.gromozeka.domain.model.TtsTask
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.presentation.services.translation.localizedText
import com.gromozeka.remote.protocol.LiveInterpreterStatusEvent
import com.gromozeka.remote.protocol.LiveInterpreterStoppedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionCompletedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import com.gromozeka.remote.protocol.ServerPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RemotePttRoutingTest {
    @Test fun `draft stays in the recording tab when selection changes during recognition`() = routing(false, SwitchPoint.RECOGNITION)
    @Test fun `auto send stays in the recording tab when selection changes during recognition`() = routing(true, SwitchPoint.RECOGNITION)
    @Test fun `draft stays in the recording tab when selection changes during recording`() = routing(false, SwitchPoint.RECORDING)
    @Test fun `auto send stays in the recording tab when selection changes during recording`() = routing(true, SwitchPoint.RECORDING)
    @Test fun `draft target survives slow microphone preparation and early release`() = routing(false, SwitchPoint.PREPARING)
    @Test fun `auto send target survives slow microphone preparation and early release`() = routing(true, SwitchPoint.PREPARING)
    @Test fun `worker draft target is captured when recording starts`() = routing(false, SwitchPoint.WORKER_RECORDING)
    @Test fun `worker auto send target is captured when recording starts`() = routing(true, SwitchPoint.WORKER_RECORDING)
    @Test fun `closing the target never redirects a draft to its neighbor`() = routing(false, SwitchPoint.CLOSED)
    @Test fun `closing the target never redirects auto send to its neighbor`() = routing(true, SwitchPoint.CLOSED)
    @Test fun `recording without a target never attaches to a later selection`() = missingTarget(false)
    @Test fun `recording without a target never sends to a later selection`() = missingTarget(true)
    @Test fun `cancelled preparation cannot replace the next recording draft target`() = cancelledPreparation(false)
    @Test fun `cancelled preparation cannot replace the next recording auto send target`() = cancelledPreparation(true)
    @Test fun `draft target is captured on raw press before the hold threshold`() = speculativeTarget(false)
    @Test fun `auto send target is captured on raw press before the hold threshold`() = speculativeTarget(true)

    @Test
    fun `missing target on raw press cannot attach to a tab opened during the hold threshold`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        val capture = fixture.streaming.captures.receive()
        fixture.open("later")
        runCurrent()
        advanceTimeBy(150)
        runCurrent()
        detector.onGestureUp()
        runCurrent()

        assertEquals(1, capture.cancellations)
        assertTrue(fixture.streaming.sessions.tryReceive().isFailure)
        assertEquals("", fixture.app.tabState.value.tabs.single().userInput)
        assertNotNull(controller.statusMessage.value)
    }

    @Test
    fun `raw press suppresses output before capture and hold transfers ownership`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val tts = TrackingTtsQueue()
        val systemAudio = TrackingSystemAudioMuteService()
        val controller = fixture.controller(backgroundScope, tts, systemAudio)
        runCurrent()
        fixture.streaming.onStartCapture = {
            assertEquals(1, tts.blocks)
            assertEquals(1, systemAudio.mutes)
            assertEquals(0, tts.allows)
            assertEquals(0, systemAudio.restores)
        }
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        fixture.streaming.captures.receive()
        advanceTimeBy(150)
        runCurrent()
        val session = fixture.streaming.sessions.receive()
        assertEquals(0, tts.allows)
        assertEquals(0, systemAudio.restores)

        detector.onGestureUp()
        runCurrent()
        session.complete("Dictated text")
        runCurrent()

        assertEquals(1, tts.allows)
        assertEquals(1, systemAudio.restores)
    }

    @Test
    fun `speculative capture setup is bounded and releases output suppression`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val tts = TrackingTtsQueue()
        val streaming = HangingStartStreamingDictation()
        val controller = fixture.controller(
            backgroundScope,
            ttsQueue = tts,
            streamingDictationService = streaming,
        )
        runCurrent()
        val token = PttPressToken()

        val start = launch { controller.handlePTTPress(token) }
        runCurrent()
        assertTrue(streaming.started.isCompleted)
        assertEquals(1, tts.blocks)

        advanceTimeBy(15_001)
        runCurrent()

        assertTrue(start.isCompleted)
        assertTrue(streaming.cancelled.isCompleted)
        assertEquals(1, tts.allows)
        assertFalse(controller.handlePTTHold(token))
        assertTrue(controller.canRecord)
        assertNotNull(controller.statusMessage.value)
    }

    @Test
    fun `gesture cancellation interrupts unfinished output suppression`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val tts = BlockingTtsQueue()
        val controller = fixture.controller(backgroundScope, ttsQueue = tts)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        assertTrue(tts.blockStarted.isCompleted)
        detector.cancelGesture()
        runCurrent()

        assertTrue(tts.blockCancelled.isCompleted)
        assertEquals(1, tts.allows)
        assertTrue(fixture.streaming.captures.tryReceive().isFailure)
        assertTrue(controller.canRecord)
    }

    @Test
    fun `short click releases speculative output suppression`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val tts = TrackingTtsQueue()
        val systemAudio = TrackingSystemAudioMuteService()
        val controller = fixture.controller(backgroundScope, tts, systemAudio)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        val capture = fixture.streaming.captures.receive()
        detector.onGestureUp()
        runCurrent()

        assertEquals(1, capture.cancellations)
        assertEquals(1, tts.blocks)
        assertEquals(1, tts.allows)
        assertEquals(1, systemAudio.mutes)
        assertEquals(1, systemAudio.restores)
    }

    @Test
    fun `speculative click keeps capture ownership until microphone release`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        val first = fixture.streaming.captures.receive()
        first.cancelGate = CompletableDeferred()
        detector.onGestureUp()
        runCurrent()
        assertTrue(first.cancelStarted.isCompleted)

        controller.handlePTTPress(PttPressToken())
        runCurrent()
        assertTrue(fixture.streaming.captures.tryReceive().isFailure)

        first.cancelGate.complete(Unit)
        runCurrent()
        val nextToken = PttPressToken()
        controller.handlePTTPress(nextToken)
        runCurrent()
        val second = fixture.streaming.captures.receive()
        controller.cancelPTTPress(nextToken)
        assertEquals(1, second.cancellations)
    }

    @Test
    fun `double click releases suppression for both speculative captures`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val tts = TrackingTtsQueue()
        val systemAudio = TrackingSystemAudioMuteService()
        val controller = fixture.controller(backgroundScope, tts, systemAudio)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        repeat(2) {
            detector.onGestureDown()
            runCurrent()
            fixture.streaming.captures.receive()
            detector.onGestureUp()
            runCurrent()
        }

        assertEquals(2, tts.blocks)
        assertEquals(2, tts.allows)
        assertEquals(2, systemAudio.mutes)
        assertEquals(2, systemAudio.restores)
    }

    @Test
    fun `cancelled press releases speculative output suppression`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val tts = TrackingTtsQueue()
        val systemAudio = TrackingSystemAudioMuteService()
        val controller = fixture.controller(backgroundScope, tts, systemAudio)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        val capture = fixture.streaming.captures.receive()
        detector.cancelGesture()
        runCurrent()

        assertEquals(1, capture.cancellations)
        assertEquals(1, tts.blocks)
        assertEquals(1, tts.allows)
        assertEquals(1, systemAudio.mutes)
        assertEquals(1, systemAudio.restores)
    }

    @Test
    fun `permission press grants access without entering PTT lifecycle`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.streaming.microphonePermissionGranted = false
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        assertTrue(controller.microphonePermissionRequired)
        assertFalse(controller.canRecord)
        detector.onGestureDown()
        advanceTimeBy(500)
        detector.onGestureUp()
        runCurrent()

        assertEquals(1, fixture.streaming.permissionRequests)
        assertFalse(controller.microphonePermissionRequired)
        assertTrue(controller.canRecord)
        assertTrue(fixture.streaming.captures.tryReceive().isFailure)
        assertTrue(fixture.streaming.sessions.tryReceive().isFailure)
    }

    @Test
    fun `denied permission press remains outside PTT lifecycle`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.streaming.microphonePermissionGranted = false
        fixture.streaming.permissionRequestResult = false
        fixture.open("a")
        runCurrent()
        val tts = TrackingTtsQueue()
        val controller = fixture.controller(backgroundScope, ttsQueue = tts)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        detector.onGestureUp()
        runCurrent()

        assertEquals(1, fixture.streaming.permissionRequests)
        assertEquals(1, tts.stops)
        assertTrue(controller.microphonePermissionRequired)
        assertFalse(controller.canRecord)
        assertTrue(fixture.streaming.captures.tryReceive().isFailure)
    }

    @Test
    fun `realtime preflight disables current-client PTT before capture`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        val unavailable = localizedText("voice.sttDisabled")
        fixture.streaming.serverUnavailableReason = unavailable
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()

        assertEquals(unavailable, controller.unavailableReason.value)
        assertFalse(controller.canRecord)
        controller.handlePTTPress(PttPressToken())
        runCurrent()
        assertTrue(fixture.streaming.captures.tryReceive().isFailure)
    }

    @Test
    fun `short click discards speculative capture without opening realtime`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        detector.onGestureUp()
        runCurrent()

        assertEquals(1, fixture.streaming.captures.receive().cancellations)
        assertEquals(true, fixture.streaming.sessions.tryReceive().isFailure)
    }

    @Test
    fun `double click discards both speculative captures without opening realtime`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        detector.onGestureUp()
        runCurrent()
        advanceTimeBy(100)
        detector.onGestureDown()
        detector.onGestureUp()
        runCurrent()

        assertEquals(1, fixture.streaming.captures.receive().cancellations)
        assertEquals(1, fixture.streaming.captures.receive().cancellations)
        assertEquals(true, fixture.streaming.sessions.tryReceive().isFailure)
    }

    @Test
    fun `confirmed hold reuses speculative capture`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        val capture = fixture.streaming.captures.receive()
        assertEquals(true, fixture.streaming.sessions.tryReceive().isFailure)
        advanceTimeBy(150)
        runCurrent()
        val session = fixture.streaming.sessions.receive()
        assertEquals(false, capture.stopped)

        detector.onGestureUp()
        runCurrent()
        assertEquals(true, capture.stopped)
        session.complete("Held phrase")
        runCurrent()
        assertEquals("Held phrase", fixture.app.tabState.value.tabs.single().userInput)
    }

    @Test
    fun `release before remote readiness stops capture and later drains the phrase`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.streaming.preparation = CompletableDeferred()
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        val capture = fixture.streaming.captures.receive()
        advanceTimeBy(150)
        runCurrent()
        detector.onGestureUp()
        runCurrent()

        assertEquals(true, capture.stopped)
        assertEquals(true, fixture.streaming.sessions.tryReceive().isFailure)
        fixture.streaming.preparation.complete(Unit)
        runCurrent()
        val session = fixture.streaming.sessions.receive()
        session.complete("Buffered phrase")
        runCurrent()
        assertEquals(PttState.IDLE, controller.state.value)
        assertEquals("Buffered phrase", fixture.app.tabState.value.tabs.single().userInput)
    }

    @Test
    fun `cancel before remote readiness discards capture and never delivers`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.streaming.preparation = CompletableDeferred()
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        val capture = fixture.streaming.captures.receive()
        advanceTimeBy(150)
        runCurrent()
        detector.cancelGesture()
        runCurrent()

        assertEquals(1, capture.cancellations)
        fixture.streaming.preparation.complete(Unit)
        runCurrent()
        assertEquals(true, fixture.streaming.sessions.tryReceive().isFailure)
        assertEquals("", fixture.app.tabState.value.tabs.single().userInput)
    }

    @Test
    fun `a competing gesture cannot release another gesture recording`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val owner = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }
        val competitor = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        owner.onGestureDown()
        runCurrent()
        val capture = fixture.streaming.captures.receive()
        competitor.onGestureDown()
        runCurrent()
        advanceTimeBy(150)
        runCurrent()
        val session = fixture.streaming.sessions.receive()

        competitor.onGestureUp()
        runCurrent()
        assertEquals(false, capture.stopped)
        assertEquals(PttState.RECORDING, controller.state.value)

        owner.onGestureUp()
        runCurrent()
        assertEquals(true, capture.stopped)
        session.complete("Owned phrase")
        runCurrent()
        assertEquals("Owned phrase", fixture.app.tabState.value.tabs.single().userInput)
    }

    @Test
    fun `cancel interrupts finalizing capture and restores idle`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()

        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        val session = fixture.streaming.sessions.receive()
        session.stopAndTranscribeGate = CompletableDeferred()
        val release = launch { controller.handlePTTRelease() }
        runCurrent()
        assertEquals(PttState.FINALIZING, controller.state.value)

        controller.handlePTTCancel()
        runCurrent()

        assertEquals(PttState.IDLE, controller.state.value)
        assertEquals(true, controller.canRecord)
        assertEquals(1, session.cancellations)
        assertEquals(true, release.isCompleted)
        assertEquals("", fixture.app.tabState.value.tabs.single().userInput)
    }

    @Test
    fun `finalization handoff timeout restores idle and reports failure`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()

        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        val session = fixture.streaming.sessions.receive()
        session.stopAndTranscribeGate = CompletableDeferred()
        val release = launch { controller.handlePTTRelease() }
        runCurrent()
        assertEquals(PttState.FINALIZING, controller.state.value)

        advanceTimeBy(40_001)
        runCurrent()

        assertEquals(PttState.IDLE, controller.state.value)
        assertEquals(true, controller.canRecord)
        assertEquals(1, session.cancellations)
        assertEquals(true, release.isCompleted)
        assertNotNull(controller.statusMessage.value)
    }

    @Test
    fun `next recording starts while the previous transcription is still pending`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        fixture.open("b")
        fixture.app.selectTab(0)
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()

        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        val first = fixture.streaming.sessions.receive()
        controller.handlePTTRelease()
        runCurrent()
        assertEquals(PttState.IDLE, controller.state.value)
        assertEquals(true, controller.canRecord)

        fixture.app.selectTab(1)
        runCurrent()
        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        val second = fixture.streaming.sessions.receive()
        controller.handlePTTRelease()
        runCurrent()
        assertEquals(PttState.IDLE, controller.state.value)
        assertEquals(true, controller.canRecord)

        first.complete("First phrase")
        runCurrent()
        second.complete("Second phrase")
        runCurrent()

        assertEquals("First phrase", fixture.app.tabState.value.tabs[0].userInput)
        assertEquals("Second phrase", fixture.app.tabState.value.tabs[1].userInput)
    }

    @Test
    fun `next recording waits for the previous microphone release but not provider completion`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val microphone = ExclusivePcmStreamer()
        val realtime = PendingRealtimeClient()
        val streaming = ClientStreamingDictationService(realtime, microphone)
        val controller = fixture.controller(backgroundScope, streamingDictationService = streaming)
        runCurrent()

        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        assertEquals(PttState.RECORDING, controller.state.value)
        val firstCapture = microphone.sessions.single()
        val firstRemote = realtime.remotes.single()

        controller.handlePTTRelease()
        runCurrent()
        assertTrue(firstCapture.stopStarted.isCompleted)
        assertEquals(PttState.FINALIZING, controller.state.value)
        assertFalse(controller.canRecord)

        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        assertEquals(1, microphone.sessions.size)

        firstCapture.stopGate.complete(Unit)
        runCurrent()
        assertTrue(firstRemote.stopStarted.isCompleted)
        assertFalse(firstRemote.completed)
        assertEquals(PttState.IDLE, controller.state.value)
        assertTrue(controller.canRecord)

        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        assertEquals(2, microphone.sessions.size)
        assertEquals(PttState.RECORDING, controller.state.value)

        controller.handlePTTCancel()
        firstRemote.complete()
        runCurrent()
    }

    @Test
    fun `streaming connection failure returns to idle and remains visible`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()

        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        val session = fixture.streaming.sessions.receive()
        session.failure.complete(IllegalStateException("synthetic failure"))
        runCurrent()

        assertEquals(PttState.IDLE, controller.state.value)
        assertEquals(true, controller.canRecord)
        assertNotNull(controller.statusMessage.value)
        assertEquals(1, session.cancellations)
        assertEquals(true, fixture.transcription.requests.tryReceive().isFailure)
    }

    @Test
    fun `automatic language selection omits realtime language hints`() = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend = false)
        fixture.settings.saveSettings {
            copy(userProfile = userProfile.copy(
                speechSettings = userProfile.speechSettings.copy(
                    speechToText = userProfile.speechSettings.speechToText.copy(mainLanguageCode = "auto"),
                ),
            ))
        }
        fixture.open("a")
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()

        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        val session = fixture.streaming.sessions.receive()

        assertEquals(emptyList(), session.languages)
        controller.handlePTTCancel()
        runCurrent()
        assertEquals(1, session.cancellations)
    }

    private fun missingTarget(autoSend: Boolean) = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend)
        fixture.open("a")
        fixture.app.selectTab(-1)
        runCurrent()
        val controller = fixture.controller(backgroundScope)
        runCurrent()

        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        fixture.app.selectTab(0)
        runCurrent()

        assertEquals(PttState.IDLE, controller.state.value)
        assertEquals("", fixture.app.tabState.value.tabs.single().userInput)
        assertEquals(emptyList(), fixture.submitted)
        assertNotNull(controller.statusMessage.value)
    }

    private fun cancelledPreparation(autoSend: Boolean) = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend)
        fixture.open("a")
        fixture.open("b")
        fixture.app.selectTab(0)
        runCurrent()
        val cancelled = CompletableDeferred<Unit>()
        fixture.streaming.preparation = cancelled
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        controller.handlePTTCancel()
        runCurrent()
        fixture.app.selectTab(1)
        runCurrent()
        fixture.streaming.preparation = CompletableDeferred(Unit)
        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        cancelled.complete(Unit)
        runCurrent()
        val session = fixture.streaming.sessions.receive()
        controller.handlePTTRelease()
        runCurrent()
        session.complete("New recording")
        runCurrent()
        val tabs = fixture.app.tabState.value.tabs
        assertEquals("", tabs[0].userInput)
        if (autoSend) assertEquals(tabs[1].conversationId, fixture.submitted.single().conversationId)
        else assertEquals("New recording", tabs[1].userInput)
    }

    private fun speculativeTarget(autoSend: Boolean) = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend)
        fixture.open("a")
        fixture.open("b")
        fixture.app.selectTab(0)
        runCurrent()
        val original = fixture.app.tabState.value.tabs[0]
        val other = fixture.app.tabState.value.tabs[1]
        original.updateUserInput("Original draft")
        other.updateUserInput("Other draft")
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        val detector = UnifiedGestureDetector(controller, backgroundScope) { testScheduler.currentTime }

        detector.onGestureDown()
        runCurrent()
        fixture.streaming.captures.receive()
        fixture.app.selectTab(1)
        runCurrent()
        advanceTimeBy(150)
        runCurrent()
        val session = fixture.streaming.sessions.receive()
        detector.onGestureUp()
        runCurrent()
        session.complete("Dictated text")
        runCurrent()

        assertEquals("Other draft", other.userInput)
        if (autoSend) {
            assertEquals(original.conversationId, fixture.submitted.single().conversationId)
        } else {
            assertEquals("Original draft Dictated text", original.userInput)
            assertEquals(emptyList(), fixture.submitted)
        }
    }

    private fun routing(autoSend: Boolean, switchPoint: SwitchPoint) = runTest {
        val fixture = VoiceInputTestFixture(backgroundScope, autoSend)
        if (switchPoint == SwitchPoint.WORKER_RECORDING) fixture.settings.saveSettings { copy(userProfile = userProfile.copy(
            speechSettings = userProfile.speechSettings.copy(speechToText = userProfile.speechSettings.speechToText.copy(
                audioSource = SpeechAudioSource.WorkerInput(ConversationRuntimeWorkerId("worker"), AudioInput.SystemDefault.id),
            )),
        )) }
        fixture.open("a")
        fixture.open("b")
        fixture.app.selectTab(0)
        runCurrent()
        val original = fixture.app.tabState.value.tabs[0]
        val other = fixture.app.tabState.value.tabs[1]
        original.updateUserInput("Original draft")
        other.updateUserInput("Other draft")
        val controller = fixture.controller(backgroundScope)
        runCurrent()
        if (switchPoint == SwitchPoint.PREPARING) fixture.streaming.preparation = CompletableDeferred()
        controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
        runCurrent()
        if (switchPoint in setOf(SwitchPoint.PREPARING, SwitchPoint.RECORDING, SwitchPoint.WORKER_RECORDING)) {
            fixture.app.selectTab(1)
            runCurrent()
        }
        if (switchPoint == SwitchPoint.WORKER_RECORDING) {
            controller.handlePTTEvent(PTTEvent.SINGLE_PUSH)
            runCurrent()
        }
        val release = launch { controller.handlePTTRelease() }
        runCurrent()
        fixture.streaming.preparation.complete(Unit)
        runCurrent()
        val completeRecognition: (String) -> Unit = if (switchPoint == SwitchPoint.WORKER_RECORDING) {
            fixture.transcription.requests.receive()::complete
        } else {
            fixture.streaming.sessions.receive()::complete
        }
        if (switchPoint == SwitchPoint.RECOGNITION) { fixture.app.selectTab(1); runCurrent() }
        if (switchPoint == SwitchPoint.CLOSED) { fixture.app.closeTab(0); fixture.app.selectTab(0); runCurrent() }
        completeRecognition("Dictated text")
        release.join()
        runCurrent()

        assertEquals("Other draft", other.userInput)
        if (switchPoint == SwitchPoint.CLOSED) {
            assertEquals("Original draft", original.userInput)
            assertEquals(emptyList(), fixture.submitted)
            return@runTest
        }
        if (autoSend) {
            assertEquals(original.conversationId, fixture.submitted.single().conversationId)
        } else {
            assertEquals("Original draft Dictated text", original.userInput)
            assertEquals(emptyList(), fixture.submitted)
            assertEquals(MessageInputContext.Source.PUSH_TO_TALK, original.uiState.value.composerMessageInputContext?.source)
        }
    }

    private enum class SwitchPoint { PREPARING, RECORDING, RECOGNITION, WORKER_RECORDING, CLOSED }

    private class HangingStartStreamingDictation : StreamingDictationService {
        override val unavailableReason = null
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()

        override suspend fun startCapture(scope: CoroutineScope): ClientStreamingDictationCapture {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
    }

    private class ExclusivePcmStreamer : ClientPcmAudioStreamer {
        override val unavailableReason = null
        val sessions = mutableListOf<ExclusivePcmSession>()
        private var active: ExclusivePcmSession? = null

        override suspend fun start(
            scope: CoroutineScope,
            onChunk: suspend (PcmAudioChunk) -> Unit,
        ): ClientPcmAudioStreamingSession {
            check(active == null) { "Exclusive microphone is already active" }
            return ExclusivePcmSession { session ->
                if (active === session) active = null
            }.also { session ->
                active = session
                sessions += session
            }
        }
    }

    private class ExclusivePcmSession(
        private val release: (ExclusivePcmSession) -> Unit,
    ) : ClientPcmAudioStreamingSession {
        override val failure = CompletableDeferred<Throwable>()
        val stopStarted = CompletableDeferred<Unit>()
        val stopGate = CompletableDeferred<Unit>()
        private var released = false

        override suspend fun stop() {
            stopStarted.complete(Unit)
            stopGate.await()
            releaseOnce()
        }

        override suspend fun cancel() {
            stopGate.complete(Unit)
            releaseOnce()
        }

        private fun releaseOnce() {
            if (!released) {
                released = true
                release(this)
            }
        }
    }

    private class PendingRealtimeClient : RealtimeTranscriptionClient {
        val remotes = mutableListOf<PendingRealtimeSession>()

        override suspend fun unavailableReason() = null

        override suspend fun start(
            languages: List<String>,
            selection: AiRuntimeSelection?,
            nativeTranslationLanguage: String?,
            sonioxEndpointDetectionEnabled: Boolean,
            resultMode: RealtimeTranscriptionResultMode,
            sessionId: String,
        ): RealtimeTranscriptionRemoteSession = PendingRealtimeSession(sessionId).also { remote ->
            remotes += remote
            remote.output.trySend(LiveInterpreterStatusEvent(sessionId, "interpreter.status.listening"))
        }
    }

    private class PendingRealtimeSession(
        override val sessionId: String,
    ) : RealtimeTranscriptionRemoteSession {
        val output = Channel<ServerPayload>(Channel.UNLIMITED)
        override val events = output.receiveAsFlow()
        val stopStarted = CompletableDeferred<Unit>()
        var completed = false
            private set

        override suspend fun sendAudioChunk(chunk: PcmAudioChunk) = Unit

        override suspend fun stop() {
            stopStarted.complete(Unit)
        }

        override suspend fun cancel() {
            output.close()
        }

        override suspend fun close() {
            output.close()
        }

        suspend fun complete() {
            completed = true
            output.send(RealtimeTranscriptionCompletedEvent(sessionId, "Completed $sessionId"))
            output.send(LiveInterpreterStoppedEvent(sessionId))
            output.close()
        }
    }

    private class BlockingTtsQueue : TtsQueue {
        override val isPlaying: StateFlow<Boolean> = MutableStateFlow(false)
        val blockStarted = CompletableDeferred<Unit>()
        val blockCancelled = CompletableDeferred<Unit>()
        var allows = 0

        override fun start() = Unit
        override suspend fun enqueue(task: TtsTask) = Unit
        override suspend fun stopAndClear() = Unit
        override suspend fun blockAndClear() {
            blockStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                blockCancelled.complete(Unit)
            }
        }
        override suspend fun allowPlayback() { allows += 1 }
        override fun shutdown() = Unit
    }

    private class TrackingTtsQueue : TtsQueue {
        override val isPlaying: StateFlow<Boolean> = MutableStateFlow(false)
        var blocks = 0
        var allows = 0
        var stops = 0

        override fun start() = Unit
        override suspend fun enqueue(task: TtsTask) = Unit
        override suspend fun stopAndClear() { stops += 1 }
        override suspend fun blockAndClear() { blocks += 1 }
        override suspend fun allowPlayback() { allows += 1 }
        override fun shutdown() = Unit
    }

    private class TrackingSystemAudioMuteService : SystemAudioMuteService {
        var mutes = 0
        var restores = 0

        override suspend fun mute() { mutes += 1 }
        override suspend fun restore() { restores += 1 }
    }

    private fun VoiceInputTestFixture.controller(
        scope: CoroutineScope,
        ttsQueue: TtsQueue = NoOpTtsQueue(),
        systemAudioMuteService: SystemAudioMuteService = NoOpSystemAudioMuteService,
        streamingDictationService: StreamingDictationService = streaming,
    ): RemotePttController {
        val delivery = VoiceInputDelivery(app, settings, MessageInputContext.ClientPlatform.DESKTOP)
        val feedback = UiFeedbackController()
        val queue = VoiceTranscriptionQueue(transcription, delivery, settings, feedback, scope)
        return RemotePttController(
            appViewModel = app,
            streamingDictationService = streamingDictationService,
            audioTranscriptionService = transcription,
            transcriptionQueue = queue,
            ttsQueue = ttsQueue,
            systemAudioMuteService = systemAudioMuteService,
            settingsService = settings,
            uiFeedbackController = feedback,
            voiceInputDelivery = delivery,
            scope = scope,
        )
    }
}
