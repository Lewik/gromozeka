package com.gromozeka.client

import com.gromozeka.domain.service.ConversationRuntimeCompletion
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ConversationRuntimeTurnId
import com.gromozeka.remote.protocol.ClientInstanceId
import com.gromozeka.remote.protocol.ConversationAgentResponseCompletedEvent
import com.gromozeka.remote.protocol.ConversationAgentTurnFailedEvent
import com.gromozeka.remote.protocol.GromozekaServerEnvelope
import com.gromozeka.remote.protocol.MessageUpsertedEvent
import com.gromozeka.remote.protocol.ObserveConversationCommand
import com.gromozeka.remote.protocol.RemoteProtocolCodec
import com.gromozeka.remote.protocol.RemoteProtocolEncoding
import com.gromozeka.remote.protocol.GetSettingsRequest
import com.gromozeka.remote.protocol.RemoteClientPlatform
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlin.time.Clock
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertContentEquals
import com.gromozeka.domain.model.*
import com.gromozeka.remote.protocol.ApplicationUpdatePoll
import com.gromozeka.remote.protocol.ApplicationUpdatePollResponse
import com.gromozeka.updates.*
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

class GromozekaWsClientLifecycleTest {
    @Test
    fun `independent updater verifies bytes refuses redirects and cancellation and installs only once`() {
        for (scenario in listOf("valid", "checksum", "redirect", "cancelled", "changed-after-download")) testApplication {
            val directory = Files.createTempDirectory("update-http-").toFile()
            val bytes = byteArrayOf(0, 1, 2, -1)
            val artifact = ApplicationUpdateArtifact(UpdateComponent.CLIENT, UpdatePlatform.WINDOWS_X64, "2.0.0", "client.zip",
                bytes.size.toLong(), MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, UpdatePackageFormat.WINDOWS_ZIP)
            var installation = ApplicationInstallation("client-test", User.Id("test-user"), component = UpdateComponent.CLIENT,
                platform = UpdatePlatform.WINDOWS_X64, label = "Fixture", version = "1.0.0", lastSeenAt = "now",
                request = ApplicationUpdateRequest("update-test", artifact, "now"))
            var foreignRequests = 0
            externalServices {
                hosts("https://foreign.invalid") { routing { get("/package") { foreignRequests++; call.respondBytes(bytes) } } }
            }
            application {
                routing {
                    post("/api/updates/v1/client/poll") {
                        val poll = Json.decodeFromString<ApplicationUpdatePoll>(call.receiveText())
                        poll.report?.let { report ->
                            installation = installation.copy(request = requireNotNull(installation.request).copy(
                                phase = if (scenario == "cancelled" && report.phase == ApplicationUpdatePhase.READY) ApplicationUpdatePhase.CANCELLED else report.phase))
                        }
                        call.respondText(Json.encodeToString(ApplicationUpdatePollResponse(installation, artifact)), io.ktor.http.ContentType.Application.Json)
                    }
                    get("/api/updates/v1/client/artifacts/client-test/update-test") {
                        if (scenario == "redirect") call.respondRedirect("https://foreign.invalid/package")
                        else call.respondBytes(if (scenario == "checksum") byteArrayOf(9, 9, 9, 9) else bytes)
                    }
                }
            }
            val closedUiClient = createClient {}
            val updateHttp = createClient {}
            closedUiClient.close()
            var busy = true
            var installs = 0
            val installer = object : ApplicationUpdateInstaller {
                override suspend fun prepare() = !busy
                override suspend fun install(file: File, update: ApplicationUpdateRequest, store: UpdateLocalStore) {
                    assertContentEquals(bytes, file.readBytes())
                    assertEquals(ApplicationUpdatePhase.INSTALLING, store.read().report?.phase)
                    val duplicate = ApplicationUpdateAgent("http://localhost", createClient {}, UpdateComponent.CLIENT,
                        UpdatePlatform.WINDOWS_X64, "Duplicate", "1.0.0", UpdateLocalStore(directory), this,
                        closeHttpClient = true)
                    try {
                        assertFailsWith<IllegalStateException> { duplicate.checkNow() }
                    } finally { duplicate.close() }
                    installs++
                }
            }
            val agent = ApplicationUpdateAgent("http://localhost", updateHttp, UpdateComponent.CLIENT, UpdatePlatform.WINDOWS_X64,
                "Fixture", "1.0.0", UpdateLocalStore(directory), installer, closeHttpClient = true)
            try {
                agent.checkNow()
                if (scenario in setOf("valid", "changed-after-download")) {
                    assertEquals(ApplicationUpdatePhase.READY, agent.view.value.installation?.request?.phase)
                    assertFalse(agent.installReady())
                    busy = false
                    if (scenario == "changed-after-download") File(directory, "client.zip").writeBytes(byteArrayOf(9))
                    assertEquals(scenario == "valid", agent.installReady())
                    agent.checkNow()
                }
                assertEquals(if (scenario == "valid") 1 else 0, installs, scenario)
                assertEquals(0, foreignRequests)
                assertEquals(when (scenario) {
                    "valid" -> ApplicationUpdatePhase.INSTALLING
                    "cancelled" -> ApplicationUpdatePhase.CANCELLED
                    else -> ApplicationUpdatePhase.FAILED
                }, agent.view.value.installation?.request?.phase, scenario)
            } finally { agent.close(); directory.deleteRecursively() }
        }
    }

    @Test
    fun `chat and Live observers on one conversation each receive the same cursor`() = testApplication {
        val conversation = Conversation.Id("operator")
        val thread = Conversation.Thread.Id("operator-thread")
        val turn = ConversationRuntimeTurnId("operator-turn")
        val step = ConversationRuntimeTask.Id("operator-turn:llm:1")
        val message = Conversation.Message(
            id = Conversation.Message.Id("operator-result"),
            conversationId = conversation,
            role = Conversation.Message.Role.ASSISTANT,
            content = listOf(Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText("Result"))),
            createdAt = Clock.System.now(),
        )
        val steer = message.copy(
            id = Conversation.Message.Id("next-delegation"), role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage("Next request")),
        )
        val nextStep = ConversationRuntimeTask.Id("operator-turn:llm:2")
        val chatConsumed = CompletableDeferred<Unit>()
        val secondObserved = CompletableDeferred<Unit>()
        application {
            install(WebSockets)
            routing {
                webSocket("/ws") {
                    var observers = 0
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val observe = RemoteProtocolCodec.decodeClientText(frame.readText()).payload as? ObserveConversationCommand ?: continue
                        if (++observers == 2) {
                            assertEquals(0L, observe.afterEventSequence)
                            secondObserved.complete(Unit)
                            chatConsumed.await()
                        }
                        send(RemoteProtocolCodec.encodeServerText(GromozekaServerEnvelope("result-$observers", MessageUpsertedEvent(
                            subscriptionId = observe.subscriptionId, conversationId = conversation, taskId = step,
                            message = message, cursorSequence = 1, historyThreadId = thread, turnId = turn,
                        ))))
                        if (observers == 2) {
                            send(RemoteProtocolCodec.encodeServerText(GromozekaServerEnvelope("complete", ConversationAgentResponseCompletedEvent(
                                observe.subscriptionId, conversation, turn, step, cursorSequence = 2,
                            ))))
                            send(RemoteProtocolCodec.encodeServerText(GromozekaServerEnvelope("steer", MessageUpsertedEvent(
                                subscriptionId = observe.subscriptionId, conversationId = conversation, taskId = step,
                                message = steer, cursorSequence = 3, historyThreadId = thread, turnId = turn,
                            ))))
                            send(RemoteProtocolCodec.encodeServerText(GromozekaServerEnvelope("failure", ConversationAgentTurnFailedEvent(
                                observe.subscriptionId, conversation, turn, nextStep, ConversationRuntimeCompletion.Reason.MODEL_ERROR, cursorSequence = 4,
                            ))))
                        }
                    }
                }
            }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("two-observers"),
            clientPlatform = RemoteClientPlatform.WEB_DESKTOP,
            encoding = RemoteProtocolEncoding.JSON,
        )
        try {
            withTimeout(5_000) {
                val chat = async {
                    client.observeConversation(conversation, 0).filterIsInstance<ConversationRuntimeEvent.MessageEmitted>().first().also {
                        chatConsumed.complete(Unit)
                    }
                }
                assertEquals(message, chat.await().message)
                val live = async {
                    client.observeConversation(conversation, 0).take(4).toList()
                }
                secondObserved.await()
                val (reply, completed, inserted, failure) = live.await()
                val emitted = assertIs<ConversationRuntimeEvent.MessageEmitted>(reply)
                assertEquals(message, emitted.message)
                assertEquals(turn, emitted.turnId)
                assertEquals(step, emitted.taskId)
                assertEquals(ConversationRuntimeEvent.AgentResponseCompleted(conversation, turn, step, cursorSequence = 2), completed)
                val steering = assertIs<ConversationRuntimeEvent.MessageEmitted>(inserted)
                assertEquals(steer, steering.message)
                assertEquals(turn, steering.turnId)
                assertEquals(3L, steering.cursorSequence)
                assertEquals(ConversationRuntimeEvent.AgentTurnFailed(
                    conversation, turn, nextStep, ConversationRuntimeCompletion.Reason.MODEL_ERROR, cursorSequence = 4,
                ), failure)
            }
        } finally { client.close(); owner.cancelAndJoin() }
    }

    @Test
    fun `owner cancellation does not fail pending requests as a network outage`() =
        verifyDisconnect(ownerCancelled = true)

    @Test
    fun `server disconnect still fails pending requests as a network outage`() =
        verifyDisconnect(ownerCancelled = false)

    private fun verifyDisconnect(ownerCancelled: Boolean) = testApplication {
        val requestReceived = CompletableDeferred<Unit>()
        val disconnect = CompletableDeferred<Unit>()
        application {
            install(WebSockets)
            routing {
                webSocket("/ws") {
                    incoming.receive()
                    incoming.receive()
                    requestReceived.complete(Unit)
                    disconnect.await()
                    close()
                }
            }
        }
        val owner = SupervisorJob()
        val client = GromozekaWsClient(
            url = "ws://localhost/ws",
            httpClient = createClient { install(ClientWebSockets) },
            scope = CoroutineScope(owner + Dispatchers.Unconfined),
            clientInstanceId = ClientInstanceId("lifecycle-test"),
            clientPlatform = RemoteClientPlatform.DESKTOP,
        )
        try {
            withTimeout(10_000) {
                supervisorScope {
                    val request = async { client.request(GetSettingsRequest) }
                    try {
                        requestReceived.await()
                        assertEquals(RemoteConnectionState.Status.CONNECTED, client.connectionState.value.status)
                        if (ownerCancelled) {
                            owner.cancelAndJoin()
                            assertEquals(RemoteConnectionState.Status.CONNECTED, client.connectionState.value.status)
                            assertTrue(request.isActive)
                        } else {
                            disconnect.complete(Unit)
                            val failure = assertFailsWith<Exception> { request.await() }
                            assertEquals("RemoteConnectionLostException", failure::class.simpleName)
                            assertEquals(RemoteConnectionState.Status.OFFLINE, client.connectionState.value.status)
                        }
                    } finally {
                        request.cancelAndJoin()
                    }
                }
            }
        } finally {
            client.close()
            owner.cancelAndJoin()
            disconnect.complete(Unit)
        }
    }
}
