package com.gromozeka.server

import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.SpeechAvailabilityFailure.Code
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.RealtimeTranscriptionEvent
import com.gromozeka.domain.service.RealtimeTranscriptionException
import com.gromozeka.domain.service.RealtimeTranscriptionProvider
import com.gromozeka.domain.service.RealtimeTranscriptionSession
import com.gromozeka.domain.service.RealtimeTranscriptionTurnDetection
import com.gromozeka.remote.protocol.CancelRealtimeTranscriptionCommand
import com.gromozeka.remote.protocol.RealtimeTranscriptionAudioChunkCommand
import com.gromozeka.remote.protocol.RealtimeTranscriptionFailedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionStatusEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionStoppedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionTranscriptEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionCompletedEvent
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.remote.protocol.ServerPayload
import com.gromozeka.remote.protocol.StartRealtimeTranscriptionRequest
import com.gromozeka.remote.protocol.StopRealtimeTranscriptionCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.mockito.Mockito
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class RealtimeTranscriptionSessionOwnershipTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val provider = FakeProvider()
    private val selection = AiRuntimeSelection(AiModelConfiguration.Id("live-test-model"))
    private val configurations = Mockito.mock(AiConfigurationProvider::class.java)
    private val service = RealtimeTranscriptionApplicationService(provider, configurations, scope)

    @AfterTest
    fun tearDown() {
        runBlocking {
            scope.cancel()
            scope.coroutineContext[Job]?.join()
        }
    }

    @Test
    fun `AI-disabled user cannot start a Realtime transcription session`() {
        val owner = owner("user-1", "connection-1")
        assertFailsWith<IllegalStateException> {
            service.start(owner, user("user-1", aiAllowed = false), request("denied")) {}
        }
        assertTrue(provider.opened.tryReceive().isFailure)
    }

    @Test
    fun `realtime availability reports a missing assignment before start`() {
        Mockito.`when`(configurations.runtimeSelectionFor(AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION))
            .thenThrow(IllegalStateException("missing assignment"))

        val failure = service.availability(user("user-1")).unavailableReason

        assertEquals(Code.SPEECH_TO_TEXT_DISABLED, failure?.code)
        assertEquals("missing assignment", failure?.diagnostic)
    }

    @Test
    fun `realtime availability preserves the provider configuration failure`() {
        val expected = SpeechAvailabilityFailure(Code.UNAVAILABLE, diagnostic = "missing credential")
        Mockito.`when`(configurations.runtimeSelectionFor(AiRuntimeAssignment.Purpose.REALTIME_TRANSCRIPTION))
            .thenReturn(selection)
        provider.staticAvailabilityFailure = expected

        assertEquals(expected, service.availability(user("user-1")).unavailableReason)
    }

    @Test
    fun `revoking AI access aborts audio continuation but does not gate Stop`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user("user-1"), request("revoked")) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()

        assertFalse(service.append(owner, user("user-1", aiAllowed = false), audio("revoked")))
        assertFalse(service.stop(owner, StopRealtimeTranscriptionCommand("revoked")))
        val failure = events.next<RealtimeTranscriptionFailedEvent>()
        assertFalse(failure.retryable)
        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.FAILED, upstream.closed.await())
        assertTrue(upstream.audio.tryReceive().isFailure)
    }

    @Test
    fun `only originating connection can append or stop a session`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        service.start(owner, user(owner.userId.value), request("live-1")) {}
        listOf(owner("user-1", "connection-2"), owner("user-2", "connection-1")).forEach { foreign ->
            assertFalse(service.append(foreign, user(foreign.userId.value), audio("live-1")))
            assertFalse(service.stop(foreign, StopRealtimeTranscriptionCommand("live-1")))
            assertFalse(service.cancel(foreign, CancelRealtimeTranscriptionCommand("live-1")))
        }
        assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand("live-1")))
    }

    @Test
    fun `disconnect cleanup cancels admission without finishing and preserves other connections`() = runBlocking {
        provider.turnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
        val disconnected = owner("user-1", "connection-1")
        val disconnectedEvents = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(disconnected, user(disconnected.userId.value), request("live-1")) { disconnectedEvents.send(it) }
        val disconnectedUpstream = withTimeout(3_000) { provider.opened.receive() }
        disconnectedEvents.next<RealtimeTranscriptionStatusEvent>()

        val remaining = owner("user-1", "connection-2")
        val remainingEvents = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(remaining, user(remaining.userId.value), request("live-2")) { remainingEvents.send(it) }
        val remainingUpstream = withTimeout(3_000) { provider.opened.receive() }
        remainingEvents.next<RealtimeTranscriptionStatusEvent>()

        assertEquals(1, service.stopOwnedBy(disconnected))
        assertEquals(AiAdmissionOutcome.CANCELLED, disconnectedUpstream.closed.await())
        assertEquals(0, disconnectedUpstream.finishCalls.get())
        assertFalse(service.stop(disconnected, StopRealtimeTranscriptionCommand("live-1")))

        assertTrue(service.stop(remaining, StopRealtimeTranscriptionCommand("live-2")))
        remainingEvents.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.SUCCEEDED, remainingUpstream.closed.await())
    }

    @Test
    fun `disconnect can cancel a session that is already stopping gracefully`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        val entered = CompletableDeferred<Unit>()
        val block = CompletableDeferred<Unit>()
        service.start(owner, user(owner.userId.value), request("live-1")) { event ->
            if (event is RealtimeTranscriptionStatusEvent) { entered.complete(Unit); block.await() }
        }
        withTimeout(3_000) { entered.await() }
        assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand("live-1")))
        assertEquals(1, service.stopOwnedBy(owner))
        assertEquals(0, service.stopOwnedBy(owner))
    }

    @Test
    fun `explicit cancel after listening discards input without finishing a transcript`() = runBlocking {
        provider.turnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(
            owner,
            user(owner.userId.value),
            request("cancelled-dictation").copy(resultMode = RealtimeTranscriptionResultMode.COMPLETE_TRANSCRIPT),
        ) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        assertTrue(service.append(owner, user(owner.userId.value), audio("cancelled-dictation")))
        withTimeout(3_000) { upstream.audio.receive() }

        assertTrue(service.cancel(owner, CancelRealtimeTranscriptionCommand("cancelled-dictation")))

        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.CANCELLED, upstream.closed.await())
        assertEquals(0, upstream.finishCalls.get())
        assertTrue(events.tryReceive().isFailure)
    }

    @Test
    fun `explicit cancel interrupts an in-flight graceful finalization`() = runBlocking {
        provider.turnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user(owner.userId.value), request("cancel-finalizing")) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        val finishEntered = CompletableDeferred<Unit>()
        upstream.finishAction = {
            finishEntered.complete(Unit)
            awaitCancellation()
        }

        assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand("cancel-finalizing")))
        withTimeout(3_000) { finishEntered.await() }
        assertTrue(service.cancel(owner, CancelRealtimeTranscriptionCommand("cancel-finalizing")))

        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.CANCELLED, upstream.closed.await())
        assertEquals(1, upstream.finishCalls.get())
    }

    @Test
    fun `PCM is forwarded once and provider text remains original`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user(owner.userId.value), request("live-1").copy(
            languages = emptyList(),
            sonioxEndpointDetectionEnabled = true,
        )) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        assertEquals(emptyList(), provider.lastLanguages)
        assertEquals(selection, provider.lastSelection)
        assertTrue(provider.lastSonioxEndpointDetectionEnabled)
        val bytes = ByteArray(3_200) { (it % 127).toByte() }
        assertTrue(service.append(owner, user(owner.userId.value), audio("live-1", bytes)))
        assertContentEquals(bytes, withTimeout(3_000) { upstream.audio.receive() })
        assertTrue(upstream.audio.tryReceive().isFailure)
        upstream.output.send(RealtimeTranscriptionEvent.Transcript("a", "שלום", false))
        val partial = events.next<RealtimeTranscriptionTranscriptEvent>()
        assertEquals("שלום", partial.text)
        assertEquals(null, partial.sequenceNumber)
        assertFalse(partial.isFinal)
        val silence = ByteArray(25_600)
        assertTrue(service.append(owner, user(owner.userId.value), RealtimeTranscriptionAudioChunkCommand("live-1", PcmAudioChunk(1, silence))))
        assertContentEquals(silence, withTimeout(3_000) { upstream.audio.receive() })
        assertTrue(upstream.commits.tryReceive().isFailure)
        assertTrue(service.append(owner, user(owner.userId.value), RealtimeTranscriptionAudioChunkCommand("live-1", PcmAudioChunk(2, silence))))
        assertContentEquals(silence, withTimeout(3_000) { upstream.audio.receive() })
        withTimeout(3_000) { upstream.commits.receive() }
        upstream.output.send(RealtimeTranscriptionEvent.Committed("a", null))
        upstream.output.send(RealtimeTranscriptionEvent.Transcript("a", "שלום world", true))
        events.next<RealtimeTranscriptionTranscriptEvent>()
        val final = events.next<RealtimeTranscriptionTranscriptEvent>()
        assertEquals("שלום world", final.text)
        assertEquals(0, final.sequenceNumber)
        assertTrue(final.isFinal)
        assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand("live-1")))
        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.SUCCEEDED, upstream.closed.await())
    }

    @Test
    fun `complete transcript mode assembles finals on the Server without segment events`() = runBlocking {
        provider.turnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(
            owner,
            user(owner.userId.value),
            request("dictation").copy(resultMode = RealtimeTranscriptionResultMode.COMPLETE_TRANSCRIPT),
        ) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        upstream.output.send(RealtimeTranscriptionEvent.Committed("a", null))
        upstream.output.send(RealtimeTranscriptionEvent.Committed("b", "a"))
        upstream.output.send(RealtimeTranscriptionEvent.Transcript("b", "world.", true))
        upstream.output.send(RealtimeTranscriptionEvent.Transcript("a", "Hello", true))

        assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand("dictation")))

        val completed = assertIs<RealtimeTranscriptionCompletedEvent>(withTimeout(3_000) { events.receive() })
        assertEquals("Hello world.", completed.text)
        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.SUCCEEDED, upstream.closed.await())
    }

    @Test
    fun `provider owns turn boundaries without competing silence or long turn commits`() = runBlocking {
        provider.turnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user(owner.userId.value), request("provider-vad")) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        for (sequence in 0 until 22) {
            val pcm = ByteArray(32_000) { if (sequence < 20) (it % 127).toByte() else 0 }
            assertTrue(service.append(owner, user(owner.userId.value), RealtimeTranscriptionAudioChunkCommand("provider-vad", PcmAudioChunk(sequence, pcm))))
            assertContentEquals(pcm, withTimeout(3_000) { upstream.audio.receive() })
        }
        assertTrue(upstream.commits.tryReceive().isFailure)
        upstream.output.send(RealtimeTranscriptionEvent.Committed("native-a", null))
        upstream.output.send(RealtimeTranscriptionEvent.Transcript("native-a", "One complete thought", true))
        assertEquals("One complete thought", events.next<RealtimeTranscriptionTranscriptEvent>().text)
        assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand("provider-vad")))
        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.SUCCEEDED, upstream.closed.await())
        assertTrue(upstream.commits.tryReceive().isFailure)
    }

    @Test
    fun `provider stall buffers ten seconds and drains PCM in order`() = runBlocking {
        provider.turnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user(owner.userId.value), request("buffered")) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        val gate = CompletableDeferred<Unit>()
        upstream.appendAction = { pcm ->
            gate.await()
            upstream.audio.send(pcm.copyOf())
        }

        repeat(100) { sequence ->
            val pcm = ByteArray(3_200).also { it[0] = sequence.toByte() }
            assertTrue(service.append(
                owner,
                user(owner.userId.value),
                RealtimeTranscriptionAudioChunkCommand("buffered", PcmAudioChunk(sequence, pcm)),
            ))
        }
        assertTrue(upstream.audio.tryReceive().isFailure)

        gate.complete(Unit)
        repeat(100) { sequence ->
            val pcm = withTimeout(3_000) { upstream.audio.receive() }
            assertEquals(sequence.toByte(), pcm[0])
        }
        assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand("buffered")))
        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.SUCCEEDED, upstream.closed.await())
    }

    @Test
    fun `provider stall fails explicitly only after one minute of buffered PCM`() = runBlocking {
        provider.turnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user(owner.userId.value), request("overflow")) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        val gate = CompletableDeferred<Unit>()
        upstream.appendAction = { gate.await() }

        repeat(60) { sequence ->
            assertTrue(service.append(
                owner,
                user(owner.userId.value),
                RealtimeTranscriptionAudioChunkCommand("overflow", PcmAudioChunk(sequence, ByteArray(32_000))),
            ))
        }
        assertFalse(service.append(
            owner,
            user(owner.userId.value),
            RealtimeTranscriptionAudioChunkCommand("overflow", PcmAudioChunk(60, ByteArray(32_000))),
        ))

        val failure = events.next<RealtimeTranscriptionFailedEvent>()
        assertTrue(failure.retryable)
        assertTrue(failure.message.contains("60 seconds"))
        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.FAILED, upstream.closed.await())
    }

    @Test
    fun `provider failure is explicit and does not stop another session`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user(owner.userId.value), request("live-1")) { events.send(it) }
        val failed = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        val remainingEvents = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user(owner.userId.value), request("live-2")) { remainingEvents.send(it) }
        val remaining = withTimeout(3_000) { provider.opened.receive() }
        remainingEvents.next<RealtimeTranscriptionStatusEvent>()
        failed.output.close(RealtimeTranscriptionException("synthetic network failure", retryable = true))
        assertTrue(events.next<RealtimeTranscriptionFailedEvent>().retryable)
        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.FAILED, failed.closed.await())
        assertTrue(scope.isActive)
        assertTrue(service.append(owner, user(owner.userId.value), audio("live-2")))
        withTimeout(3_000) { remaining.audio.receive() }
        assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand("live-2")))
    }

    @Test
    fun `invalid audio order fails that stage without forwarding corrupt input`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user(owner.userId.value), request("live-1")) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        assertTrue(service.append(owner, user(owner.userId.value), audio("live-1").copy(chunk = PcmAudioChunk(2, ByteArray(3_200)))))
        assertFalse(events.next<RealtimeTranscriptionFailedEvent>().retryable)
        events.next<RealtimeTranscriptionStoppedEvent>()
        assertTrue(upstream.audio.tryReceive().isFailure)
        assertTrue(scope.isActive)
    }

    @Test
    fun `flush timeout is not mistaken for user cancellation`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, user(owner.userId.value), request("live-1")) { events.send(it) }
        val upstream = withTimeout(3_000) { provider.opened.receive() }
        events.next<RealtimeTranscriptionStatusEvent>()
        upstream.finishAction = { withTimeout(1) { awaitCancellation() } }
        service.stop(owner, StopRealtimeTranscriptionCommand("live-1"))
        assertTrue(events.next<RealtimeTranscriptionFailedEvent>().retryable)
        events.next<RealtimeTranscriptionStoppedEvent>()
        assertEquals(AiAdmissionOutcome.FAILED, upstream.closed.await())
    }

    @Test
    fun `stop received before delayed start prevents opening a hidden provider session`() {
        val owner = owner("user-1", "connection-1")
        assertFalse(service.stop(owner, StopRealtimeTranscriptionCommand("late-start")))
        assertFailsWith<IllegalStateException> { service.start(owner, user(owner.userId.value), request("late-start")) {} }
        assertTrue(owner.canceledStarts.isEmpty())
        assertTrue(provider.opened.tryReceive().isFailure)
    }

    @Test
    fun `cancel received before delayed start prevents opening a hidden provider session`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        assertFalse(service.cancel(owner, CancelRealtimeTranscriptionCommand("late-cancelled-start")))
        assertFailsWith<IllegalStateException> {
            service.start(owner, user(owner.userId.value), request("late-cancelled-start")) {}
        }
        assertTrue(owner.canceledStarts.isEmpty())
        assertTrue(provider.opened.tryReceive().isFailure)
    }

    @Test
    fun `disconnected connection owner cannot start again through a delayed RPC`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        assertEquals(0, service.stopOwnedBy(owner))
        assertFailsWith<IllegalStateException> { service.start(owner, user(owner.userId.value), request("late-start")) {} }
        assertTrue(provider.opened.tryReceive().isFailure)
    }

    @Test
    fun `immediate stop cannot observe an uninitialized session job`() {
        val owner = owner("user-1", "connection-1")
        repeat(100) { index ->
            val id = "immediate-$index"
            service.start(owner, user(owner.userId.value), request(id)) {}
            assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand(id)))
        }
        assertTrue(owner.canceledStarts.isEmpty())
    }

    @Test
    fun `normal sequential sessions do not consume the stop before start budget`() = runBlocking {
        val owner = owner("user-1", "connection-1")
        repeat(1_025) { index ->
            val id = "sequential-$index"
            val events = Channel<ServerPayload>(Channel.UNLIMITED)
            service.start(owner, user(owner.userId.value), request(id)) { events.send(it) }
            val upstream = withTimeout(3_000) { provider.opened.receive() }
            events.next<RealtimeTranscriptionStatusEvent>()

            assertTrue(service.stop(owner, StopRealtimeTranscriptionCommand(id)))
            events.next<RealtimeTranscriptionStoppedEvent>()
            assertEquals(AiAdmissionOutcome.SUCCEEDED, upstream.closed.await())
        }
        assertFalse(owner.closed)
        assertTrue(owner.canceledStarts.isEmpty())
    }

    private fun request(id: String) = StartRealtimeTranscriptionRequest(id, transcriptionRuntimeSelection = selection)
    private fun owner(user: String, connection: String) = RealtimeTranscriptionSessionOwner(User.Id(user), connection)
    private fun user(id: String, aiAllowed: Boolean = true) = User(
        id = User.Id(id),
        displayName = id,
        status = User.Status.ACTIVE,
        createdAt = Instant.fromEpochMilliseconds(1),
        updatedAt = Instant.fromEpochMilliseconds(1),
        aiAllowed = aiAllowed,
    )
    private fun audio(id: String, bytes: ByteArray = ByteArray(3_200)) =
        RealtimeTranscriptionAudioChunkCommand(id, PcmAudioChunk(0, bytes))

    private suspend inline fun <reified T : ServerPayload> Channel<ServerPayload>.next(): T = withTimeout(3_000) {
        var event = receive()
        while (event !is T) event = receive()
        event
    }

    private class FakeProvider : RealtimeTranscriptionProvider {
        val opened = Channel<FakeSession>(Channel.UNLIMITED)
        var staticAvailabilityFailure: SpeechAvailabilityFailure? = null
        var lastLanguages: List<String>? = null
        var lastSelection: AiRuntimeSelection? = null
        var lastSonioxEndpointDetectionEnabled = false
        var turnDetection = RealtimeTranscriptionTurnDetection.CLIENT

        override fun availabilityFailure(selection: AiRuntimeSelection): SpeechAvailabilityFailure? =
            staticAvailabilityFailure

        override suspend fun open(
            userStableId: String,
            selection: AiRuntimeSelection,
            languages: List<String>,
            nativeTranslationLanguage: String?,
            sonioxEndpointDetectionEnabled: Boolean,
        ): RealtimeTranscriptionSession {
            lastLanguages = languages
            lastSelection = selection
            lastSonioxEndpointDetectionEnabled = sonioxEndpointDetectionEnabled
            return FakeSession(turnDetection).also { opened.send(it) }
        }
    }

    private class FakeSession(override val turnDetection: RealtimeTranscriptionTurnDetection) : RealtimeTranscriptionSession {
        val output = Channel<RealtimeTranscriptionEvent>(Channel.UNLIMITED)
        override val events = output.receiveAsFlow()
        val audio = Channel<ByteArray>(Channel.UNLIMITED)
        val closed = CompletableDeferred<AiAdmissionOutcome>()
        val commits = Channel<Unit>(Channel.UNLIMITED)
        val finishCalls = AtomicInteger()
        var appendAction: suspend (ByteArray) -> Unit = { audio.send(it.copyOf()) }
        var finishAction: suspend () -> Unit = { output.close() }
        override suspend fun appendAudio(pcm: ByteArray) = appendAction(pcm)
        override suspend fun commit() { commits.send(Unit) }
        override suspend fun finishInput() {
            finishCalls.incrementAndGet()
            finishAction()
        }
        override suspend fun close(outcome: AiAdmissionOutcome) { closed.complete(outcome); output.close() }
    }
}
