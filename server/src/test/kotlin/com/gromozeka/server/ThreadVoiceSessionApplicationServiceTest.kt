package com.gromozeka.server

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ExternalConversationChannel
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.PcmByteOrder
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.repository.ThreadRepository
import com.gromozeka.domain.service.ThreadVoiceSegmentIngressService
import com.gromozeka.remote.protocol.ServerPayload
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.ThreadVoiceSegmentFinalizedEvent
import com.gromozeka.remote.protocol.ThreadVoiceSessionStateEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.mockito.Mockito
import org.springframework.beans.factory.ObjectProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ThreadVoiceSessionApplicationServiceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val conversations = Mockito.mock(ConversationRepository::class.java)
    private val threads = Mockito.mock(ThreadRepository::class.java)
    private val factory = FakeFactory()
    private val ingress = FakeIngress()
    private val service = ThreadVoiceSessionApplicationService(
        conversations,
        threads,
        ingress,
        factoryProvider(factory),
        scope,
    )

    @AfterTest
    fun tearDown() {
        runBlocking {
            scope.cancel()
            scope.coroutineContext[Job]?.join()
        }
    }

    @Test
    fun `session stays bound to its original target and drains accepted PCM on stop`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)

        val started = service.start(owner, fixture.user, fixture.request) { events.send(it) }
        assertEquals(ThreadVoiceSession.Status.PREPARING, started.session.status)
        assertEquals(fixture.conversation.id, started.session.conversationId)
        assertEquals(fixture.thread.id, started.session.threadId)
        assertEquals(fixture.agentId, started.session.agentDefinitionId)
        assertEquals(fixture.user.id, started.session.ownerUserId)

        assertEquals(0, started.session.revision)
        val stage = withTimeout(3_000) { factory.opened.receive() }
        assertEquals(1, events.nextState(ThreadVoiceSession.Status.ACTIVE).revision)
        val bytes = ByteArray(3_200) { (it % 127).toByte() }
        assertTrue(service.append(owner, fixture.user, fixture.request.sessionId, audio(0, bytes)))
        assertContentEquals(bytes, withTimeout(3_000) { stage.audio.receive() }.data)

        assertTrue(service.stop(owner, fixture.request.sessionId))
        assertEquals(2, events.nextState(ThreadVoiceSession.Status.STOPPING).revision)
        val stopped = events.nextState(ThreadVoiceSession.Status.STOPPED)
        assertEquals(3, stopped.revision)
        assertEquals(fixture.thread.id, stopped.threadId)
        assertEquals(fixture.agentId, stopped.agentDefinitionId)
        withTimeout(3_000) { stage.completed.await() }
    }

    @Test
    fun `final segments are routed with stable order and Soniox options`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, fixture.user, fixture.request) { events.send(it) }
        val stage = factory.opened.receive()
        events.nextState(ThreadVoiceSession.Status.ACTIVE)
        stage.running.await()

        val segment = ThreadVoiceSession.Segment(
            sessionId = fixture.request.sessionId,
            segmentId = "soniox-1",
            sequenceNumber = 0,
            speakerId = "2",
            text = "שלום world",
            language = "he",
            startMillis = 100,
            endMillis = 900,
        )
        stage.emit(segment)

        assertEquals(listOf(segment), ingress.segments.map { it.second })
        assertEquals(fixture.request.sessionId, ingress.segments.single().first.id)
        assertEquals(segment, (events.receive() as ThreadVoiceSegmentFinalizedEvent).segment)
        assertEquals(listOf("he", "en", "ru"), factory.lastLanguages)
        assertEquals(true, factory.lastEndpointDetectionEnabled)
        assertTrue(service.stop(owner, fixture.request.sessionId))
        events.nextState(ThreadVoiceSession.Status.STOPPING)
        events.nextState(ThreadVoiceSession.Status.STOPPED)
    }

    @Test
    fun `rejected durable ingress fails the session before a finalized event is published`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        val segment = segment(fixture.request.sessionId)
        factory.segmentsOnRun = listOf(segment)
        ingress.accepted = false

        service.start(owner, fixture.user, fixture.request) { events.send(it) }
        factory.opened.receive()
        events.nextState(ThreadVoiceSession.Status.ACTIVE)
        val failed = events.nextState(ThreadVoiceSession.Status.FAILED)

        assertEquals(listOf(segment), ingress.segments.map { it.second })
        assertTrue(failed.failure?.message?.contains("not accepted") == true)
        assertTrue(events.tryReceive().isFailure)
    }

    @Test
    fun `stopping is observed before the drained terminal state`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        val stoppingEntered = CompletableDeferred<Unit>()
        val releaseStopping = CompletableDeferred<Unit>()
        service.start(owner, fixture.user, fixture.request) { event ->
            if ((event as? ThreadVoiceSessionStateEvent)?.session?.status == ThreadVoiceSession.Status.STOPPING) {
                stoppingEntered.complete(Unit)
                releaseStopping.await()
            }
            events.send(event)
        }
        factory.opened.receive()
        events.nextState(ThreadVoiceSession.Status.ACTIVE)

        val stopping = async { service.stop(owner, fixture.request.sessionId) }
        withTimeout(3_000) { stoppingEntered.await() }
        assertTrue(events.tryReceive().isFailure)
        releaseStopping.complete(Unit)
        assertTrue(stopping.await())
        assertEquals(2, events.nextState(ThreadVoiceSession.Status.STOPPING).revision)
        assertEquals(3, events.nextState(ThreadVoiceSession.Status.STOPPED).revision)
    }

    @Test
    fun `only the originating user connection controls a session`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, fixture.user, fixture.request) { events.send(it) }
        factory.opened.receive()
        events.nextState(ThreadVoiceSession.Status.ACTIVE)

        val otherConnection = owner(fixture.user.id, "connection-2")
        val otherUser = user("user-2")
        assertFalse(service.append(otherConnection, fixture.user, fixture.request.sessionId, audio(0)))
        assertFalse(service.append(owner(otherUser.id, owner.connectionId), otherUser, fixture.request.sessionId, audio(0)))
        assertFalse(service.stop(otherConnection, fixture.request.sessionId))
        assertFalse(service.cancel(otherConnection, fixture.request.sessionId))

        assertTrue(service.cancel(owner, fixture.request.sessionId))
        events.nextState(ThreadVoiceSession.Status.CANCELED)
    }

    @Test
    fun `disconnect cancels only sessions owned by that connection`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val disconnected = owner(fixture.user.id, "connection-1")
        val disconnectedEvents = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(disconnected, fixture.user, fixture.request) { disconnectedEvents.send(it) }
        val disconnectedStage = factory.opened.receive()
        disconnectedEvents.nextState(ThreadVoiceSession.Status.ACTIVE)

        val remaining = owner(fixture.user.id, "connection-2")
        val remainingRequest = fixture.request.copy(sessionId = ThreadVoiceSession.Id("session-2"))
        val remainingEvents = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(remaining, fixture.user, remainingRequest) { remainingEvents.send(it) }
        factory.opened.receive()
        remainingEvents.nextState(ThreadVoiceSession.Status.ACTIVE)

        assertEquals(1, service.stopOwnedBy(disconnected))
        disconnectedEvents.nextState(ThreadVoiceSession.Status.CANCELED)
        assertEquals(1, disconnectedStage.cancelCalls.get())
        assertFalse(service.stop(disconnected, fixture.request.sessionId))

        assertTrue(service.stop(remaining, remainingRequest.sessionId))
        remainingEvents.nextState(ThreadVoiceSession.Status.STOPPING)
        remainingEvents.nextState(ThreadVoiceSession.Status.STOPPED)
    }

    @Test
    fun `stop overtaking start prevents the delayed start`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")
        assertFalse(service.stop(owner, fixture.request.sessionId))
        assertFailsWith<IllegalStateException> {
            service.start(owner, fixture.user, fixture.request) {}
        }
        assertTrue(factory.opened.tryReceive().isFailure)
    }

    @Test
    fun `target must contain the authenticated user selected agent and original thread`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")

        assertFailsWith<IllegalArgumentException> {
            service.start(
                owner,
                fixture.user,
                fixture.request.copy(agentDefinitionId = AgentDefinition.Id("foreign-agent")),
            ) {}
        }
        val foreignThread = fixture.thread.copy(
            id = Conversation.Thread.Id("foreign-thread"),
            conversationId = Conversation.Id("another-conversation"),
        )
        Mockito.`when`(threads.findById(foreignThread.id)).thenReturn(foreignThread)
        assertFailsWith<IllegalArgumentException> {
            service.start(owner, fixture.user, fixture.request.copy(threadId = foreignThread.id)) {}
        }

        val staleThread = fixture.thread.copy(id = Conversation.Thread.Id("stale-thread"))
        Mockito.`when`(threads.findById(staleThread.id)).thenReturn(staleThread)
        assertFailsWith<IllegalArgumentException> {
            service.start(owner, fixture.user, fixture.request.copy(threadId = staleThread.id)) {}
        }

        Mockito.`when`(conversations.findById(fixture.conversation.id)).thenReturn(
            fixture.conversation.copy(
                externalChannel = ExternalConversationChannel("telegram", "connection", "chat"),
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            service.start(owner, fixture.user, fixture.request) {}
        }
        assertTrue(factory.opened.tryReceive().isFailure)
    }

    @Test
    fun `PCM sequence format and minute buffer are bounded before provider consumption`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")
        factory.consumeAudio = false
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, fixture.user, fixture.request) { events.send(it) }
        val stage = factory.opened.receive()
        events.nextState(ThreadVoiceSession.Status.ACTIVE)

        assertTrue(service.append(owner, fixture.user, fixture.request.sessionId, audio(0)))
        assertFailsWith<IllegalArgumentException> {
            service.append(
                owner,
                fixture.user,
                fixture.request.sessionId,
                PcmAudioChunk(1, byteArrayOf(0, 0), byteOrder = PcmByteOrder.LITTLE_ENDIAN),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            service.append(owner, fixture.user, fixture.request.sessionId, audio(2))
        }
        repeat(59) { index ->
            assertTrue(
                service.append(
                    owner,
                    fixture.user,
                    fixture.request.sessionId,
                    audio(index + 1, ByteArray(32_000)),
                ),
            )
        }
        assertTrue(service.append(
            owner,
            fixture.user,
            fixture.request.sessionId,
            audio(60, ByteArray(31_998)),
        ))
        val overflow = assertFailsWith<ThreadVoiceSessionStageException> {
            service.append(owner, fixture.user, fixture.request.sessionId, audio(61))
        }
        assertTrue(overflow.retryable)
        val failed = events.nextState(ThreadVoiceSession.Status.FAILED)
        assertTrue(assertNotNull(failed.failure).retryable)
        assertEquals(1, stage.cancelCalls.get())
    }

    @Test
    fun `revoked AI access fails the active session`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        service.start(owner, fixture.user, fixture.request) { events.send(it) }
        factory.opened.receive()
        events.nextState(ThreadVoiceSession.Status.ACTIVE)

        assertFalse(service.append(owner, fixture.user.copy(aiAllowed = false), fixture.request.sessionId, audio(0)))
        val failed = events.nextState(ThreadVoiceSession.Status.FAILED)
        val failure = assertNotNull(failed.failure)
        assertFalse(failure.retryable)
        assertEquals("AI access is not allowed for this user", failure.message)
    }

    @Test
    fun `provider open failure becomes a bounded failed lifecycle state`() = runBlocking<Unit> {
        val fixture = prepareTarget()
        val owner = owner(fixture.user.id, "connection-1")
        val events = Channel<ServerPayload>(Channel.UNLIMITED)
        factory.openError = ThreadVoiceSessionStageException("temporary provider failure", retryable = true)

        val started = service.start(owner, fixture.user, fixture.request) { events.send(it) }
        assertEquals(0, started.session.revision)
        val failed = events.nextState(ThreadVoiceSession.Status.FAILED)
        assertEquals(1, failed.revision)
        val failure = assertNotNull(failed.failure)
        assertTrue(failure.retryable)
        assertEquals("temporary provider failure", failure.message)
        assertTrue(factory.opened.tryReceive().isFailure)
    }

    @Test
    fun `availability is explicit when no stage is installed`() {
        val unavailableService = ThreadVoiceSessionApplicationService(
            conversations,
            threads,
            ingress,
            factoryProvider(null),
            scope,
        )
        val failure = unavailableService.availability(user("user-1")).unavailableReason
        assertEquals(SpeechAvailabilityFailure.Code.SPEECH_TO_TEXT_DISABLED, failure?.code)
    }

    private suspend fun prepareTarget(): Fixture {
        val user = user("user-1")
        val agentId = AgentDefinition.Id("agent-1")
        val threadId = Conversation.Thread.Id("thread-current")
        val conversation = Conversation(
            id = Conversation.Id("conversation-1"),
            projectId = Project.Id("project-1"),
            participants = setOf(
                Conversation.Participant.User(user.id),
                Conversation.Participant.Agent(agentId),
            ),
            currentThread = threadId,
            createdAt = NOW,
            updatedAt = NOW,
        )
        val thread = Conversation.Thread(
            id = threadId,
            conversationId = conversation.id,
            createdAt = NOW,
            updatedAt = NOW,
        )
        Mockito.`when`(conversations.findById(conversation.id)).thenReturn(conversation)
        Mockito.`when`(threads.findById(thread.id)).thenReturn(thread)
        return Fixture(
            user,
            agentId,
            conversation,
            thread,
            StartThreadVoiceSessionRequest(
                ThreadVoiceSession.Id("session-1"),
                conversation.id,
                thread.id,
                agentId,
            ),
        )
    }

    private fun user(id: String): User = User(
        id = User.Id(id),
        displayName = id,
        status = User.Status.ACTIVE,
        createdAt = NOW,
        updatedAt = NOW,
    )

    private fun owner(userId: User.Id, connectionId: String) = ThreadVoiceSessionOwner(userId, connectionId)

    private fun audio(sequence: Int, bytes: ByteArray = byteArrayOf(0, 0)) = PcmAudioChunk(
        sequenceNumber = sequence,
        data = bytes,
        byteOrder = PcmByteOrder.BIG_ENDIAN,
    )

    private fun segment(sessionId: ThreadVoiceSession.Id) = ThreadVoiceSession.Segment(
        sessionId = sessionId,
        segmentId = "soniox-1",
        sequenceNumber = 0,
        speakerId = "1",
        text = "hello",
        language = "en",
        startMillis = 100,
        endMillis = 500,
    )

    private suspend fun Channel<ServerPayload>.nextState(status: ThreadVoiceSession.Status): ThreadVoiceSession =
        withTimeout(3_000) {
            val event = receive() as ThreadVoiceSessionStateEvent
            assertEquals(status, event.session.status)
            event.session
        }

    private data class Fixture(
        val user: User,
        val agentId: AgentDefinition.Id,
        val conversation: Conversation,
        val thread: Conversation.Thread,
        val request: StartThreadVoiceSessionRequest,
    )

    private class FakeIngress : ThreadVoiceSegmentIngressService {
        val segments = mutableListOf<Pair<ThreadVoiceSession, ThreadVoiceSession.Segment>>()
        var accepted = true

        override suspend fun submit(
            session: ThreadVoiceSession,
            segment: ThreadVoiceSession.Segment,
        ): Boolean {
            segments += session to segment
            return accepted
        }
    }

    private class FakeFactory : ThreadVoiceSessionStageFactory {
        val opened = Channel<FakeStage>(Channel.UNLIMITED)
        var consumeAudio = true
        var segmentsOnRun: List<ThreadVoiceSession.Segment> = emptyList()
        var failure: SpeechAvailabilityFailure? = null
        var openError: ThreadVoiceSessionStageException? = null

        override fun availabilityFailure(user: User): SpeechAvailabilityFailure? = failure

        var lastLanguages: List<String>? = null
        var lastEndpointDetectionEnabled: Boolean? = null

        override suspend fun open(
            session: ThreadVoiceSession,
            languages: List<String>,
            sonioxEndpointDetectionEnabled: Boolean,
        ): ThreadVoiceSessionStage {
            openError?.let { throw it }
            lastLanguages = languages
            lastEndpointDetectionEnabled = sonioxEndpointDetectionEnabled
            return FakeStage(consumeAudio, segmentsOnRun).also { opened.send(it) }
        }
    }

    private class FakeStage(
        private val consumeAudio: Boolean,
        private val segmentsOnRun: List<ThreadVoiceSession.Segment>,
    ) : ThreadVoiceSessionStage {
        val audio = Channel<PcmAudioChunk>(Channel.UNLIMITED)
        val completed = CompletableDeferred<Unit>()
        val running = CompletableDeferred<Unit>()
        val cancelCalls = AtomicInteger()
        private var segmentSink: (suspend (ThreadVoiceSession.Segment) -> Unit)? = null

        override suspend fun run(
            audio: Flow<PcmAudioChunk>,
            segmentSink: suspend (ThreadVoiceSession.Segment) -> Unit,
        ) {
            this.segmentSink = segmentSink
            running.complete(Unit)
            try {
                segmentsOnRun.forEach { segmentSink(it) }
                if (consumeAudio) {
                    audio.collect { this.audio.send(it) }
                } else {
                    awaitCancellation()
                }
            } finally {
                completed.complete(Unit)
            }
        }

        suspend fun emit(segment: ThreadVoiceSession.Segment) {
            checkNotNull(segmentSink)(segment)
        }

        override suspend fun cancel() {
            cancelCalls.incrementAndGet()
        }
    }

    private companion object {
        val NOW: Instant = Instant.parse("2026-12-20T16:00:00Z")

        @Suppress("UNCHECKED_CAST")
        fun factoryProvider(factory: ThreadVoiceSessionStageFactory?): ObjectProvider<ThreadVoiceSessionStageFactory> {
            val provider = Mockito.mock(ObjectProvider::class.java) as ObjectProvider<ThreadVoiceSessionStageFactory>
            Mockito.`when`(provider.getIfAvailable()).thenReturn(factory)
            return provider
        }
    }
}
