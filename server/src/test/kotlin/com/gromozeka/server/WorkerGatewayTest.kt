package com.gromozeka.server

import com.gromozeka.application.service.InMemoryConversationRuntimeWorkerRegistry
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.Conversation.Message.ContentItem.ToolCall
import com.gromozeka.domain.model.Conversation.Message.ContentItem.ToolResult
import com.gromozeka.domain.model.DeviceStateEvent
import com.gromozeka.domain.model.WorkerPlatform
import com.gromozeka.domain.service.ConversationRuntimeTaskTarget
import com.gromozeka.remote.protocol.WorkerToolExecutionRequest
import com.gromozeka.remote.protocol.WorkerToolExecutionResponse
import com.gromozeka.worker.runtime.WorkerDeviceStatus
import com.gromozeka.worker.runtime.WorkerDeviceStatusTool
import com.gromozeka.worker.runtime.WorkerToolRequestHandler
import com.gromozeka.worker.runtime.SnapshotWorkerRequestJournal
import com.gromozeka.worker.runtime.WorkerRequestSnapshotStore
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import com.gromozeka.domain.model.WorkerResource
import com.gromozeka.domain.model.ai.AiCatalog
import com.gromozeka.domain.model.ai.AiCatalogSnapshot
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.mcp.McpServer
import com.gromozeka.domain.model.mcp.McpServerId
import com.gromozeka.domain.repository.McpServerRepository
import com.gromozeka.domain.repository.WorkerEnrollmentRepository
import com.gromozeka.domain.service.ConversationRuntimeCapability
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.ConversationRuntimeWorkerIdentity
import com.gromozeka.domain.service.ConversationRuntimeWorkerRegistration
import com.gromozeka.domain.service.ConversationRuntimeWorkerSessionId
import com.gromozeka.domain.service.WorkerEnvironmentProfile
import com.gromozeka.domain.service.WorkerNativeShell
import com.gromozeka.domain.service.WorkerOperatingSystem
import com.gromozeka.remote.protocol.WORKER_GATEWAY_PROTOCOL_VERSION
import com.gromozeka.remote.protocol.WorkerGatewayCodec
import com.gromozeka.remote.protocol.WorkerGatewayMessage
import com.gromozeka.remote.protocol.WorkerGatewayOperation
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.ktor.websocket.close
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeout
import kotlin.time.Instant
import java.security.MessageDigest
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkerGatewayTest {
    @Test
    fun `gateway authenticates an opaque bearer credential`() = runBlocking {
        val worker = worker("worker-1")
        val credential = "gateway-credential-that-is-long-enough-for-validation"
        val repository = GatewayAuthenticationRepository(
            credentialHash = sha256(credential),
            worker = worker,
        )
        val service = WorkerGatewayAuthenticationService(repository)

        assertEquals(worker, service.authenticate("Bearer $credential")?.worker)
        assertNull(service.authenticate("Bearer invalid-credential"))
        assertNull(service.authenticate(null))
    }

    @Test
    fun `rotated gateway credential invalidates its authenticated principal`() = runBlocking {
        val worker = worker("worker-1")
        val credential = "gateway-credential-that-is-long-enough-for-validation"
        val repository = GatewayAuthenticationRepository(
            credentialHash = sha256(credential),
            worker = worker,
        )
        val service = WorkerGatewayAuthenticationService(repository)
        val principal = requireNotNull(service.authenticate("Bearer $credential"))

        assertTrue(service.isActive(principal))

        repository.rotateTo(sha256("replacement-gateway-credential-that-is-long-enough"))

        assertFalse(service.isActive(principal))
    }

    @Test
    fun `only one live gateway session can own a worker id`() {
        val registry = WorkerGatewaySessionRegistry()
        val first = session("worker-1", "session-1")
        val second = session("worker-1", "session-2")

        assertTrue(registry.attach(first))
        assertFalse(registry.attach(second))
        assertEquals(first, registry.find(ConversationRuntimeWorkerId("worker-1")))
        assertFalse(registry.detach(second))
        assertTrue(registry.detach(first))
        assertNull(registry.find(ConversationRuntimeWorkerId("worker-1")))
    }

    @Test
    fun `gateway rejects the previous protocol before accepting a current user bound Worker`() = testApplication {
        val worker = worker("worker-1").copy(platform = "android", subjectUserId = User.Id("owner"))
        val credential = "gateway-credential-that-is-long-enough-for-validation"
        val repository = GatewayAuthenticationRepository(
            credentialHash = sha256(credential),
            worker = worker,
        )
        val runtimeRegistry = InMemoryConversationRuntimeWorkerRegistry()
        val sessionRegistry = WorkerGatewaySessionRegistry()
        val authenticationService = WorkerGatewayAuthenticationService(repository)
        val requests = WorkerRequestService(TestWorkerRequestRepository(), WorkerRequestAuthorization {})
        val gatewayService = WorkerGatewayService(
            runtimeRegistry,
            sessionRegistry,
            EmptyMcpServerRepository,
            emptyList(),
            TestAiConfigurationProvider,
            authenticationService,
            requests,
        )

        application {
            install(ServerWebSockets)
            routing {
                webSocket("/worker/ws") {
                    // Protocol fixture for the unchanged Ktor Worker client. Spring's socket
                    // lifecycle is tested separately by SpringWebSocketTransportTest and boot smoke.
                    val principal = checkNotNull(authenticationService.authenticate(call.request.headers["Authorization"]))
                    gatewayService.handle(KtorPeerSocket(this), principal)
                }
            }
        }

        val client = createClient {
            install(ClientWebSockets)
        }
        val identity = ConversationRuntimeWorkerIdentity(
            workerId = worker.id,
            sessionId = ConversationRuntimeWorkerSessionId("session-1"),
        )
        val startedAt = Instant.parse("2026-07-30T00:00:00Z")
        val deviceTool = WorkerDeviceStatusTool {
            WorkerDeviceStatus(kotlin.time.Clock.System.now(), DeviceStateEvent.DeviceInfo(WorkerPlatform.ANDROID, "Phone", "Android", "test"),
                DeviceStateEvent.Battery(50, false), false, null, 1024, 0)
        }
        val registration = ConversationRuntimeWorkerRegistration(
            identity = identity,
            capabilities = setOf(ConversationRuntimeCapability.TOOL_EXECUTION),
            tools = listOf(deviceTool.descriptor),
            environmentProfile = workerEnvironment(startedAt),
            version = "test",
            startedAt = startedAt,
            lastHeartbeatAt = startedAt,
        )

        client.webSocket("/worker/ws", request = { header(HttpHeaders.Authorization, "Bearer $credential") }) {
            val hello = WorkerGatewayMessage.Hello(registration, protocolVersion = WORKER_GATEWAY_PROTOCOL_VERSION - 1)
            send(Frame.Binary(true, WorkerGatewayCodec.encode(hello)))
            val frame = assertIs<Frame.Binary>(withTimeout(5_000) { incoming.receive() })
            val rejection = assertIs<WorkerGatewayMessage.Failure>(WorkerGatewayCodec.decode(frame.readBytes()))
            assertEquals("UNSUPPORTED_PROTOCOL", rejection.code)
        }
        assertNull(sessionRegistry.find(identity.workerId))
        assertNull(runtimeRegistry.find(identity.workerId))

        kotlinx.coroutines.coroutineScope {
            val outbound = com.gromozeka.worker.runtime.WorkerGatewayOutbound(registration.capabilities)
            val runtime = com.gromozeka.worker.runtime.WorkerGatewayRuntime(
                journal = SnapshotWorkerRequestJournal(object : WorkerRequestSnapshotStore {
                    private var snapshot: String? = null
                    override suspend fun read() = snapshot
                    override suspend fun write(snapshot: String) { this.snapshot = snapshot }
                }),
                transport = com.gromozeka.worker.runtime.KtorWorkerGatewayTransport(client, "/worker/ws", credential),
                registration = { registration },
                outbound = outbound,
                handler = WorkerToolRequestHandler(identity.workerId, listOf(deviceTool)),
                prepare = { welcome ->
                    assertTrue(welcome.mcpServers.isEmpty())
                    assertEquals(TestAiConfigurationProvider.snapshot, welcome.aiCatalogSnapshot)
                    WorkerGatewayMessage.Ready(listOf(deviceTool.descriptor))
                },
                updateCatalog = {},
            )
            val job = launch { runtime.run() }
            try {
                withTimeout(5_000) {
                    while (sessionRegistry.find(identity.workerId) == null) delay(10)
                }
                val payload = Json.encodeToString(WorkerToolExecutionRequest(
                    ConversationRuntimeTaskTarget.Worker(identity.workerId),
                    listOf(ToolCall(ToolCall.Id("device-status"), ToolCall.Data(deviceTool.descriptor.definition.name, JsonObject(emptyMap())))),
                    emptyMap(),
                )).encodeToByteArray()
                val response = requests.execute(
                        workerId = identity.workerId,
                        operation = WorkerGatewayOperation.TOOL_EXECUTION,
                        payload = payload,
                        policy = com.gromozeka.domain.service.WorkerRequestPolicy(executionTimeoutMillis = 5_000),
                    )
                val result = Json.decodeFromString<WorkerToolExecutionResponse>(response.decodeToString()).results.single()
                assertEquals("device-status", result.toolUseId.value)
                assertFalse(result.isError)
                val status = Json.decodeFromString<WorkerDeviceStatus>((result.result.single() as ToolResult.Data.Text).content)
                assertEquals(WorkerPlatform.ANDROID, status.device.platform)
                assertEquals(50, status.battery?.levelPercent)
            } finally {
                job.cancel()
                job.join()
            }
            withTimeout(5_000) {
                while (sessionRegistry.find(identity.workerId) != null) delay(10)
            }
        }
    }

    @Test
    fun `waiting AI admissions cannot exhaust callbacks needed to finish them`() = testApplication {
        val worker = worker("admission-worker")
        val credential = "gateway-credential-that-is-long-enough-for-validation"
        val authentication = WorkerGatewayAuthenticationService(GatewayAuthenticationRepository(sha256(credential), worker))
        val started = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val released = kotlinx.coroutines.CompletableDeferred<Unit>()
        val handler = object : WorkerGatewayServerRequestHandler {
            override val operation = WorkerGatewayOperation.AI_ADMISSION
            override suspend fun execute(identity: ConversationRuntimeWorkerIdentity, request: WorkerGatewayMessage.Request): ByteArray {
                if (request.id == "finish") released.complete(Unit)
                else { started.send(Unit); released.await() }
                return byteArrayOf()
            }
        }
        val gateway = WorkerGatewayService(InMemoryConversationRuntimeWorkerRegistry(), WorkerGatewaySessionRegistry(),
            EmptyMcpServerRepository, listOf(handler), TestAiConfigurationProvider, authentication,
            WorkerRequestService(TestWorkerRequestRepository(), WorkerRequestAuthorization {}))
        application {
            install(ServerWebSockets)
            routing { webSocket("/worker/ws") {
                gateway.handle(KtorPeerSocket(this), checkNotNull(authentication.authenticate(call.request.headers["Authorization"])))
            } }
        }
        val client = createClient { install(ClientWebSockets) }
        try {
            client.webSocket(urlString = "/worker/ws", request = { header(HttpHeaders.Authorization, "Bearer $credential") }) {
                suspend fun nextMessage(): WorkerGatewayMessage = withTimeout(5_000) {
                    WorkerGatewayCodec.decode((incoming.receive() as Frame.Binary).readBytes())
                }
                val now = kotlin.time.Clock.System.now()
                val registration = ConversationRuntimeWorkerRegistration(
                    identity = ConversationRuntimeWorkerIdentity(worker.id, ConversationRuntimeWorkerSessionId("admission-session")),
                    capabilities = setOf(ConversationRuntimeCapability.AI_REQUEST_RESPONSE), tools = emptyList(),
                    environmentProfile = workerEnvironment(now), version = "test", startedAt = now, lastHeartbeatAt = now,
                )
                send(Frame.Binary(true, WorkerGatewayCodec.encode(WorkerGatewayMessage.Hello(registration))))
                kotlin.test.assertIs<WorkerGatewayMessage.Welcome>(nextMessage())
                send(Frame.Binary(true, WorkerGatewayCodec.encode(WorkerGatewayMessage.Ready(emptyList()))))
                repeat(64) { index ->
                    send(Frame.Binary(true, WorkerGatewayCodec.encode(WorkerGatewayMessage.Request(
                        "wait-$index", WorkerGatewayOperation.AI_ADMISSION, byteArrayOf()))))
                }
                withTimeout(5_000) { repeat(64) { started.receive() } }
                send(Frame.Binary(true, WorkerGatewayCodec.encode(WorkerGatewayMessage.Request(
                    "finish", WorkerGatewayOperation.AI_ADMISSION, byteArrayOf()))))
                val responses = List(65) { kotlin.test.assertIs<WorkerGatewayMessage.Response>(nextMessage()) }
                assertEquals((0 until 64).map { "wait-$it" }.toSet() + "finish", responses.map { it.requestId }.toSet())
                assertTrue(responses.all { it.status == WorkerGatewayMessage.Response.Status.SUCCEEDED })
                close()
            }
        } finally { released.complete(Unit); started.close(); client.close() }
    }

    @Test
    fun `late response after retention is acknowledged and the same socket serves the next request`() = testApplication {
        val worker = worker("worker-1")
        val credential = "gateway-credential-that-is-long-enough-for-validation"
        val authentication = WorkerGatewayAuthenticationService(GatewayAuthenticationRepository(sha256(credential), worker))
        val registry = InMemoryConversationRuntimeWorkerRegistry()
        val sessions = WorkerGatewaySessionRegistry()
        val repository = TestWorkerRequestRepository()
        val requests = WorkerRequestService(repository, WorkerRequestAuthorization {})
        val retired = requests.submit(worker.id, WorkerGatewayOperation.WORKER_CONTROL, byteArrayOf(), com.gromozeka.domain.service.WorkerRequestPolicy())
        val old = kotlin.time.Clock.System.now() - kotlin.time.Duration.parse("2h")
        repository.markDispatched(retired, old)
        repository.complete(worker.id, retired, WorkerGatewayCodec.encode(success(retired)), old)
        repository.markCompletionProjected(retired, old)
        assertEquals(1, repository.deleteCompletedBefore(kotlin.time.Clock.System.now() - kotlin.time.Duration.parse("1h"), 10))
        val completions = java.util.concurrent.CopyOnWriteArrayList<String>()
        val observer = WorkerExecutionCompletionObserver { identity, response ->
            assertEquals(worker.id, identity.workerId)
            completions += response.requestId
        }
        val gateway = WorkerGatewayService(registry, sessions, EmptyMcpServerRepository, emptyList(),
            TestAiConfigurationProvider, authentication, requests, listOf(observer))
        application {
            install(ServerWebSockets)
            routing { webSocket("/worker/ws") {
                gateway.handle(KtorPeerSocket(this), checkNotNull(authentication.authenticate(call.request.headers["Authorization"])))
            } }
        }
        val client = createClient { install(ClientWebSockets) }
        client.webSocket(urlString = "/worker/ws", request = { header(HttpHeaders.Authorization, "Bearer $credential") }) {
            suspend fun nextMessage(): WorkerGatewayMessage = withTimeout(5_000) {
                WorkerGatewayCodec.decode((incoming.receive() as Frame.Binary).readBytes())
            }
            suspend fun acknowledge(id: String) {
                assertEquals(WorkerGatewayMessage.ResponseAcknowledged(id), nextMessage())
            }
            val now = kotlin.time.Clock.System.now()
            val registration = ConversationRuntimeWorkerRegistration(
                identity = ConversationRuntimeWorkerIdentity(worker.id, ConversationRuntimeWorkerSessionId("retention-session")),
                capabilities = setOf(ConversationRuntimeCapability.TOOL_EXECUTION), tools = emptyList(),
                environmentProfile = workerEnvironment(now), version = "test", startedAt = now, lastHeartbeatAt = now,
            )
            send(Frame.Binary(true, WorkerGatewayCodec.encode(WorkerGatewayMessage.Hello(registration))))
            kotlin.test.assertIs<WorkerGatewayMessage.Welcome>(nextMessage())
            send(Frame.Binary(true, WorkerGatewayCodec.encode(WorkerGatewayMessage.Ready(emptyList()))))
            send(Frame.Binary(true, WorkerGatewayCodec.encode(success(retired))))
            acknowledge(retired)
            val fresh = requests.submit(worker.id, WorkerGatewayOperation.WORKER_CONTROL, byteArrayOf(), com.gromozeka.domain.service.WorkerRequestPolicy())
            assertEquals(fresh, (nextMessage() as WorkerGatewayMessage.Request).id)
            send(Frame.Binary(true, WorkerGatewayCodec.encode(success(fresh))))
            acknowledge(fresh)
            assertEquals(listOf(retired, fresh), completions.toList())
            assertEquals(success(fresh), requests.await(fresh, 1_000))
            assertNull(repository.find(retired))
            close()
        }
        client.close()
    }

    @Test
    fun `worker gateway authentication fails closed`() = runBlocking<Unit> {
        val authentication = WorkerGatewayAuthenticationService(GatewayAuthenticationRepository(
            sha256("gateway-credential-that-is-long-enough-for-validation"), worker("worker-1")))
        SpringHttpTestFixture(workers = authentication).use { http ->
            val response = http.perform(get("/worker/ws").secureTestRequest())
            assertEquals(401, response.status)
            assertEquals("""Bearer realm="gromozeka-worker"""", response.getHeader("WWW-Authenticate"))
        }
    }

    @Test
    fun `revoked worker session receives a disconnect request`() = runBlocking {
        val registry = WorkerGatewaySessionRegistry()
        val session = session("worker-1", "session-1")
        registry.attach(session)

        registry.disconnectRevokedWorker(session.identity.workerId)

        assertEquals(
            "Worker access was revoked",
            withTimeout(1_000) { session.awaitRequestedDisconnect() },
        )
    }

    private fun session(workerId: String, sessionId: String): WorkerGatewaySession =
        WorkerGatewaySession(
            ConversationRuntimeWorkerIdentity(
                workerId = ConversationRuntimeWorkerId(workerId),
                sessionId = ConversationRuntimeWorkerSessionId(sessionId),
            )
        )

    private fun success(requestId: String): WorkerGatewayMessage.Response =
        WorkerGatewayMessage.Response(
            requestId = requestId,
            status = WorkerGatewayMessage.Response.Status.SUCCEEDED,
            payload = "response".encodeToByteArray(),
        )

    private fun worker(workerId: String): WorkerResource =
        WorkerResource(
            id = ConversationRuntimeWorkerId(workerId),
            displayName = workerId,
            ownerUserId = User.Id("owner"),
            runtimeWideAccess = false,
            status = WorkerResource.Status.ACTIVE,
            createdAt = Instant.parse("2026-07-30T00:00:00Z"),
            updatedAt = Instant.parse("2026-07-30T00:00:00Z"),
        )

    private fun workerEnvironment(observedAt: Instant): WorkerEnvironmentProfile =
        WorkerEnvironmentProfile(
            observedAt = observedAt,
            operatingSystem = WorkerOperatingSystem(
                family = WorkerOperatingSystem.Family.LINUX,
                name = "Linux",
                version = "test",
            ),
            architecture = "x86_64",
            nativeShell = WorkerNativeShell(
                kind = WorkerNativeShell.Kind.POSIX_SH,
                executable = "/bin/sh",
            ),
            timezoneId = "UTC",
            localeTag = "en-US",
            logicalProcessorCount = 1,
            totalMemoryBytes = null,
            availableExecutables = emptyList(),
        )

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
}

private object TestAiConfigurationProvider : AiConfigurationProvider {
    private val connection = AiConnection.OpenAiApi(
        id = AiConnection.Id("test-connection"),
        displayName = "Test connection",
        enabled = true,
    )
    private val configuration = AiModelConfiguration(
        id = AiModelConfiguration.Id("test-model"),
        connectionId = connection.id,
        providerModelId = "test-model",
        displayName = "Test model",
    )
    private val modelSpec = AiModelSpec(
        id = configuration.providerModelId,
        provider = AiProvider.OPENAI,
        capabilities = AiModelCapability.entries.toSet(),
        limits = AiModelSpec.Limits(
            textGeneration = AiModelSpec.Limits.TextGeneration(
                contextWindowTokens = 1_024,
            ),
            embeddings = AiModelSpec.Limits.Embeddings(dimensions = 8),
        ),
    )
    override val snapshot = AiCatalogSnapshot(
        catalog = AiCatalog(
            connections = listOf(connection),
            modelSpecs = listOf(modelSpec),
            modelConfigurations = listOf(configuration),
            runtimeAssignments = AiRuntimeAssignment.Purpose.entries
                .filter(AiRuntimeAssignment.Purpose::requiresExplicitAssignment)
                .map {
                    AiRuntimeAssignment(
                        purpose = it,
                        selection = AiRuntimeSelection(configuration.id),
                    )
                },
            defaultAgentId = AgentDefinition.Id("test-agent"),
        ),
        revision = 1,
    )
    override val snapshotFlow: StateFlow<AiCatalogSnapshot?> =
        MutableStateFlow<AiCatalogSnapshot?>(snapshot)

    override fun resolveAiRuntime(selection: AiRuntimeSelection): ResolvedAiRuntime =
        ResolvedAiRuntime(connection, configuration, modelSpec)
}

private data object EmptyMcpServerRepository : McpServerRepository {
    override suspend fun find(id: McpServerId): McpServer? = null

    override suspend fun list(): List<McpServer> = emptyList()

    override suspend fun listByWorker(workerId: ConversationRuntimeWorkerId): List<McpServer> = emptyList()

    override suspend fun create(server: McpServer): Boolean = error("Not used")

    override suspend fun replace(server: McpServer, expectedRevision: Long): Boolean = error("Not used")

    override suspend fun markRefreshAvailable(id: McpServerId, expectedRevision: Long): Boolean =
        error("Not used")

    override suspend fun delete(id: McpServerId, expectedRevision: Long): Boolean = error("Not used")
}

private class GatewayAuthenticationRepository(
    credentialHash: String,
    private val worker: WorkerResource,
) : WorkerEnrollmentRepository {
    private var credentialHash = credentialHash

    fun rotateTo(credentialHash: String) {
        this.credentialHash = credentialHash
    }

    override suspend fun issue(
        tokenHash: String,
        ownerUserId: User.Id,
        createdAt: Instant,
        expiresAt: Instant,
    ) = error("Not used")

    override suspend fun consume(
        tokenHash: String,
        gatewayCredentialHash: String,
        workerId: ConversationRuntimeWorkerId,
        displayName: String,
        consumedAt: Instant,
        platform: String?,
        bindToUser: Boolean,
    ): WorkerResource? = error("Not used")

    override suspend fun authenticateGatewayCredential(
        gatewayCredentialHash: String,
    ): WorkerResource? =
        worker.takeIf { gatewayCredentialHash == credentialHash }
}

/** Test-only fake network peer; it is not a production transport or compatibility path. */
internal class KtorPeerSocket(private val session: io.ktor.server.websocket.DefaultWebSocketServerSession) : ServerSocketConnection {
    override suspend fun receive(): ServerSocketMessage? {
        while (true) {
            when (val frame = session.incoming.receiveCatching().getOrNull() ?: return null) {
                is Frame.Binary -> return ServerSocketMessage.Binary(frame.readBytes())
                is Frame.Text -> return ServerSocketMessage.Text(frame.readText())
                else -> Unit
            }
        }
    }
    override suspend fun send(message: ServerSocketMessage) {
        session.send(when (message) {
            is ServerSocketMessage.Binary -> Frame.Binary(true, message.bytes)
            is ServerSocketMessage.Text -> Frame.Text(message.text)
        })
    }
    override suspend fun close(code: Int, reason: String) {
        session.close(io.ktor.websocket.CloseReason(code.toShort(), reason))
    }
}
