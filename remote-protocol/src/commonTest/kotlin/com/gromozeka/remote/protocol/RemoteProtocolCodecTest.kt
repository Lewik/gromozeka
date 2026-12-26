package com.gromozeka.remote.protocol

import com.gromozeka.domain.model.SpeechAvailabilityFailure

import com.gromozeka.domain.model.AgentSkill
import com.gromozeka.domain.model.AgentSkillFile
import com.gromozeka.domain.model.AgentSkillPackageSource
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.ConversationSearchHit
import com.gromozeka.domain.model.ConversationSearchPage
import com.gromozeka.domain.model.ConversationSearchRequest
import com.gromozeka.domain.model.ConversationTabLayout
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.QuickTextAction
import com.gromozeka.domain.model.QuickTextActionResult
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.PcmByteOrder
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.Workspace
import com.gromozeka.domain.model.WorkspaceMount
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.MemoryScope
import com.gromozeka.domain.model.memory.MemoryActionItem
import com.gromozeka.domain.model.mcp.McpServer
import com.gromozeka.domain.model.mcp.BundledMcpRuntime
import com.gromozeka.domain.model.mcp.McpServerConfig
import com.gromozeka.domain.model.mcp.McpServerId
import com.gromozeka.domain.model.mcp.McpServerSnapshot
import com.gromozeka.domain.model.mcp.McpServerTransport
import com.gromozeka.domain.model.mcp.McpToolNamespace
import com.gromozeka.domain.model.mcp.McpToolSnapshot
import com.gromozeka.domain.model.MessageDelivery
import com.gromozeka.domain.service.CommandMonitor
import com.gromozeka.domain.service.ActiveGenerationSnapshot
import com.gromozeka.domain.service.ConversationRuntimeCompletion
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ConversationRuntimeTurnId
import com.gromozeka.domain.service.ConversationRuntimeControlAction
import com.gromozeka.domain.service.ConversationHistoryMutationKind
import com.gromozeka.domain.service.ConversationRuntimeSnapshot
import com.gromozeka.domain.service.ConversationRuntimeWorkerId
import com.gromozeka.domain.service.CommandTask
import com.gromozeka.domain.service.WorkerCatalogEntry
import com.gromozeka.domain.service.WorkerEnvironmentProfile
import com.gromozeka.domain.service.WorkerNativeShell
import com.gromozeka.domain.service.WorkerOperatingSystem
import kotlin.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteProtocolCodecTest {
    @Test
    fun roundTripSupportsPaginatedConversationSearch() {
        val timestamp = Instant.parse("2026-08-19T10:00:00Z")
        val project = Project(
            id = Project.Id("project-1"),
            name = "Project",
            createdAt = timestamp,
            lastUsedAt = timestamp,
        )
        val conversation = Conversation(
            id = Conversation.Id("conversation-1"),
            projectId = project.id,
            participants = setOf(
                Conversation.Participant.User(User.Id("user-1")),
                Conversation.Participant.Agent(AgentDefinition.Id("agent-1")),
            ),
            displayName = "Conversation",
            currentThread = Conversation.Thread.Id("thread-1"),
            createdAt = timestamp,
            updatedAt = timestamp,
        )
        val request = SearchConversationsRequest(
            ConversationSearchRequest(
                query = "needle",
                projectId = project.id,
                threadScope = ConversationSearchRequest.ThreadScope.ALL,
                limit = 7,
                cursor = "opaque-cursor",
            )
        )

        val decodedRequest = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(
                GromozekaClientEnvelope("conversation-search-request", request)
            )
        ).payload as SearchConversationsRequest
        assertEquals(request, decodedRequest)

        val response = ConversationSearchPageResponse(
            ConversationSearchPage(
                hits = listOf(
                    ConversationSearchHit(
                        project = project,
                        conversation = conversation,
                        matchKind = ConversationSearchHit.MatchKind.MESSAGE,
                        threadId = conversation.currentThread,
                        messageId = Conversation.Message.Id("message-1"),
                        role = Conversation.Message.Role.ASSISTANT,
                        matchedAt = timestamp,
                        excerpt = "A bounded matching excerpt",
                    )
                ),
                nextCursor = "next-cursor",
            )
        )
        val decodedResponse = RemoteProtocolCodec.decodeServerText(
            RemoteProtocolCodec.encodeServerText(
                GromozekaServerEnvelope("conversation-search-response", response)
            )
        ).payload as ConversationSearchPageResponse

        assertEquals(response, decodedResponse)
    }

    @Test
    fun roundTripSupportsMovingConversationTabs() {
        val request = MoveConversationTabRequest(Conversation.Id("conversation-1"), targetIndex = 3)

        val decoded = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(
                GromozekaClientEnvelope("move-conversation-tab", request)
            )
        ).payload as MoveConversationTabRequest

        assertEquals(request, decoded)
    }

    @Test
    fun roundTripSupportsSuggestedRepliesRegeneration() {
        val request = RegenerateSuggestedRepliesRequest(
            conversationId = Conversation.Id("conversation-1"),
            sourceMessageId = Conversation.Message.Id("assistant-1"),
        )
        val decodedRequest = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(
                GromozekaClientEnvelope("suggested-replies-request", request)
            )
        ).payload as RegenerateSuggestedRepliesRequest
        assertEquals(request, decodedRequest)

        val response = SuggestedRepliesResponse(
            sourceMessageId = request.sourceMessageId,
            replies = listOf("Yes", "Show details"),
        )
        val decodedResponse = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(
                GromozekaServerEnvelope("suggested-replies-response", response)
            )
        ).payload as SuggestedRepliesResponse
        assertEquals(response, decodedResponse)
    }

    @Test
    fun roundTripSupportsActiveGenerationState() {
        val conversationId = Conversation.Id("conversation-1")
        val query = ActiveGenerationStateQuery(conversationId)
        val cursor = RemoteStateSyncCursor("server-1", streamEpoch = 4, generation = 9)
        val activeGeneration = ActiveGenerationSnapshot(
            generationId = "generation-1",
            conversationId = conversationId,
            taskId = ConversationRuntimeTask.Id("task-1"),
            provider = "OPENAI_SUBSCRIPTION",
            modelName = "gpt-5.6-sol",
            iteration = 2,
            phase = ActiveGenerationSnapshot.Phase.WAITING_FOR_MODEL,
            startedAt = Instant.parse("2026-08-17T12:00:00Z"),
            updatedAt = Instant.parse("2026-08-17T12:00:01Z"),
            inputMessageCount = 7,
            inputContentItemCount = 9,
            systemPromptCount = 3,
            availableToolCount = 11,
        )
        val encoded = GromozekaServerEnvelope(
            id = "active-generation-1",
            payload = StateSyncSnapshotResponse(
                query = query,
                cursor = cursor,
                state = ActiveGenerationStatePayload(activeGeneration),
            ),
        )

        val decoded = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(encoded)
        ).payload as StateSyncSnapshotResponse

        assertEquals(query, decoded.query)
        assertEquals(activeGeneration, (decoded.state as ActiveGenerationStatePayload).snapshot)
    }

    @Test
    fun roundTripSupportsRemoteSpeechCaptureLifecycle() {
        val start = GromozekaClientEnvelope(
            id = "speech-start-1",
            payload = StartSpeechCaptureRequest("capture-1"),
        )
        val decodedStart = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(start)
        ).payload as StartSpeechCaptureRequest
        assertEquals("capture-1", decodedStart.sessionId)

        val availability = GromozekaServerEnvelope(
            id = "speech-availability-1",
            payload = SpeechCaptureAvailabilityResponse(
                available = false,
                unavailableReason = SpeechAvailabilityFailure(
                    SpeechAvailabilityFailure.Code.UNAVAILABLE, diagnostic = "Worker is offline",
                ),
            ),
        )
        val decodedAvailability = RemoteProtocolCodec.decodeServerText(
            RemoteProtocolCodec.encodeServerText(availability)
        ).payload as SpeechCaptureAvailabilityResponse
        assertFalse(decodedAvailability.available)
        assertEquals(SpeechAvailabilityFailure.Code.UNAVAILABLE, decodedAvailability.unavailableReason?.code)
        assertEquals("Worker is offline", decodedAvailability.unavailableReason?.diagnostic)
    }

    @Test
    fun roundTripSupportsClientActivityAndPresentationDirectives() {
        val registration = GromozekaClientEnvelope(
            id = "register-client-1",
            payload = RegisterClientSessionCommand(
                clientInstanceId = ClientInstanceId("client-1"),
                clientSessionId = ClientSessionId("session-1"),
                platform = RemoteClientPlatform.WEB_DESKTOP,
            ),
        )
        val decodedRegistration = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(registration)
        ).payload as RegisterClientSessionCommand

        assertEquals("client-1", decodedRegistration.clientInstanceId.value)
        assertEquals("session-1", decodedRegistration.clientSessionId.value)
        assertEquals(RemoteClientPlatform.WEB_DESKTOP, decodedRegistration.platform)

        val activity = GromozekaClientEnvelope(
            id = "client-activity-1",
            payload = ReportClientActivityCommand(ClientActivityKind.USER_INTERACTION),
        )
        val decodedActivity = RemoteProtocolCodec.decodeClientText(
            RemoteProtocolCodec.encodeClientText(activity)
        ).payload as ReportClientActivityCommand

        assertEquals(ClientActivityKind.USER_INTERACTION, decodedActivity.kind)

        val directive = GromozekaServerEnvelope(
            id = "present-message-1",
            payload = PresentAssistantMessageDirective(
                messageId = Conversation.Message.Id("message-1"),
                conversationId = Conversation.Id("conversation-1"),
                signal = AssistantMessageSignal.ATTENTION,
                speech = AssistantMessageSpeech(
                    text = "Hello",
                    tone = "warm",
                ),
            ),
        )
        val decodedDirective = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(directive)
        ).payload as PresentAssistantMessageDirective

        assertEquals("message-1", decodedDirective.messageId.value)
        assertEquals("conversation-1", decodedDirective.conversationId.value)
        assertEquals(AssistantMessageSignal.ATTENTION, decodedDirective.signal)
        assertEquals("Hello", decodedDirective.speech?.text)
        assertEquals("warm", decodedDirective.speech?.tone)

        val soundDirective = GromozekaServerEnvelope(
            id = "play-sound-1",
            payload = PlayClientFeedbackDirective(
                conversationId = Conversation.Id("conversation-1"),
                effect = ClientFeedbackEffect.ATTENTION,
            ),
        )
        val decodedSoundDirective = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(soundDirective)
        ).payload as PlayClientFeedbackDirective

        assertEquals("conversation-1", decodedSoundDirective.conversationId.value)
        assertEquals(ClientFeedbackEffect.ATTENTION, decodedSoundDirective.effect)
    }

    @Test
    fun roundTripSupportsAgentSkillPackages() {
        val skillFile = AgentSkillFile(
            path = "references/checklist.md",
            content = byteArrayOf(0, 1, 2, 127, -1),
        )
        val envelope = GromozekaClientEnvelope(
            id = "import-skill-1",
            payload = ImportAgentSkillRequest(
                projectId = Project.Id("project-1"),
                source = AgentSkillPackageSource(
                    directoryName = "release-check",
                    files = listOf(
                        AgentSkillFile(
                            path = "SKILL.md",
                            content = """
                                ---
                                name: release-check
                                description: Verify releases.
                                ---
                                Follow the checklist.
                            """.trimIndent().encodeToByteArray(),
                        ),
                        skillFile,
                    ),
                ),
            ),
        )

        val jsonDecoded = RemoteProtocolCodec.decodeClientText(
            RemoteProtocolCodec.encodeClientText(envelope)
        ).payload as ImportAgentSkillRequest
        val cborDecoded = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(envelope)
        ).payload as ImportAgentSkillRequest

        assertEquals("release-check", jsonDecoded.source.directoryName)
        assertContentEquals(skillFile.content, jsonDecoded.source.files.last().content)
        assertContentEquals(skillFile.content, cborDecoded.source.files.last().content)
    }

    @Test
    fun roundTripSupportsAgentSkillMaterializationManagement() {
        val skillId = AgentSkill.Id("skill-1")
        val reanalyze = GromozekaClientEnvelope(
            id = "reanalyze-skill-1",
            payload = ReanalyzeAgentSkillMaterializationRequest(skillId),
        )
        val override = GromozekaClientEnvelope(
            id = "override-skill-1",
            payload = SetAgentSkillMaterializationPlanRequest(
                skillId = skillId,
                policy = AgentSkill.MaterializationPlan.Policy.REQUIRED,
                reason = "Package files are required by the operator.",
            ),
        )

        val decodedReanalyze = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(reanalyze)
        ).payload as ReanalyzeAgentSkillMaterializationRequest
        val decodedOverride = RemoteProtocolCodec.decodeClientText(
            RemoteProtocolCodec.encodeClientText(override)
        ).payload as SetAgentSkillMaterializationPlanRequest

        assertEquals(skillId, decodedReanalyze.skillId)
        assertEquals(AgentSkill.MaterializationPlan.Policy.REQUIRED, decodedOverride.policy)
        assertEquals("Package files are required by the operator.", decodedOverride.reason)
    }

    @Test
    fun roundTripSupportsProjectWorkspaceAndSharedTabManagement() {
        val updateProject = GromozekaClientEnvelope(
            id = "update-project-1",
            payload = UpdateProjectRequest(Project.Id("project-1"), "Renamed", "Description"),
        )
        val decodedProject = RemoteProtocolCodec.decodeClientText(
            RemoteProtocolCodec.encodeClientText(updateProject)
        ).payload as UpdateProjectRequest
        assertEquals("Renamed", decodedProject.name)

        val updateWorkspace = GromozekaClientEnvelope(
            id = "update-workspace-1",
            payload = UpdateWorkspaceRequest(Workspace.Id("workspace-1"), "Mac checkout"),
        )
        val decodedWorkspace = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(updateWorkspace)
        ).payload as UpdateWorkspaceRequest
        assertEquals("Mac checkout", decodedWorkspace.name)

        val listWorkers = GromozekaClientEnvelope(
            id = "list-workers-1",
            payload = ListWorkersRequest,
        )
        assertEquals(
            ListWorkersRequest,
            RemoteProtocolCodec.decodeClientText(
                RemoteProtocolCodec.encodeClientText(listWorkers)
            ).payload,
        )

        val workerEnvelope = GromozekaServerEnvelope(
            id = "workers-1",
            payload = WorkersResponse(
                listOf(
                    WorkerCatalogEntry(
                        workerId = ConversationRuntimeWorkerId("mac-worker"),
                        status = WorkerCatalogEntry.Status.ONLINE,
                        version = "test",
                        startedAt = Instant.parse("2026-07-28T00:00:00Z"),
                        lastHeartbeatAt = Instant.parse("2026-07-28T00:00:05Z"),
                        environmentProfile = WorkerEnvironmentProfile(
                            observedAt = Instant.parse("2026-07-28T00:00:00Z"),
                            operatingSystem = WorkerOperatingSystem(
                                family = WorkerOperatingSystem.Family.MACOS,
                                name = "macOS",
                                version = "26.0",
                            ),
                            architecture = "arm64",
                            nativeShell = WorkerNativeShell(
                                WorkerNativeShell.Kind.POSIX_SH,
                                "/bin/sh",
                            ),
                            timezoneId = "Asia/Jerusalem",
                            localeTag = "en-IL",
                            logicalProcessorCount = 10,
                            totalMemoryBytes = 32_000_000_000,
                            availableExecutables = listOf("git", "sh"),
                        ),
                    )
                )
            ),
        )
        val decodedWorkers = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(workerEnvelope)
        ).payload as WorkersResponse
        assertEquals("mac-worker", decodedWorkers.workers.single().workerId.value)
        assertEquals("arm64", decodedWorkers.workers.single().environmentProfile.architecture)

        val layoutSnapshot = GromozekaServerEnvelope(
            id = "layout-event-1",
            payload = StateSyncSnapshotResponse(
                query = ConversationTabLayoutStateQuery,
                cursor = RemoteStateSyncCursor("server-1", streamEpoch = 2, generation = 7),
                state = ConversationTabLayoutStatePayload(
                    ConversationTabLayout(
                        conversationIds = listOf(Conversation.Id("conversation-1")),
                        revision = 7,
                        updatedAt = Instant.parse("2026-07-22T00:00:00Z"),
                    ),
                ),
            ),
        )
        val decodedLayout = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(layoutSnapshot)
        ).payload as StateSyncSnapshotResponse
        val decodedLayoutPayload = decodedLayout.state as ConversationTabLayoutStatePayload
        assertEquals(ConversationTabLayoutStateQuery, decodedLayout.query)
        assertEquals(7, decodedLayoutPayload.layout.revision)
        assertEquals("conversation-1", decodedLayoutPayload.layout.conversationIds.single().value)
    }

    @Test
    fun roundTripSupportsRedactedMcpServerManagement() {
        val workerId = ConversationRuntimeWorkerId("browser-worker")
        val createEnvelope = GromozekaClientEnvelope(
            id = "create-mcp-1",
            payload = CreateMcpServerRequest(
                McpServerConfig(
                    id = McpServerId("browser_worker"),
                    namespace = McpToolNamespace("playwright"),
                    displayName = "Browser",
                    workerId = workerId,
                    transport = McpServerTransport.BundledStdio(
                        runtime = BundledMcpRuntime.BROWSER_USE,
                        arguments = listOf("--extension"),
                        environment = mapOf("PLAYWRIGHT_MCP_EXTENSION_TOKEN" to "secret-token"),
                        ephemeralWorkingDirectory = true,
                    ),
                )
            ),
        )
        val decodedCreate = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(createEnvelope)
        ).payload as CreateMcpServerRequest
        val decodedCreateTransport = decodedCreate.config.transport as McpServerTransport.BundledStdio
        assertEquals("secret-token", decodedCreateTransport.environment["PLAYWRIGHT_MCP_EXTENSION_TOKEN"])
        assertTrue(decodedCreateTransport.ephemeralWorkingDirectory)

        val tool = McpToolSnapshot(
            remoteName = "browser_snapshot",
            description = "Capture a semantic page snapshot.",
            inputSchema = "{}",
        )
        val snapshot = McpServerSnapshot(
            serverName = "playwright-mcp",
            serverVersion = "0.0.78",
            tools = listOf(tool),
            supportsToolsListChanged = false,
            fingerprint = McpServerSnapshot.calculateFingerprint(
                serverName = "playwright-mcp",
                serverVersion = "0.0.78",
                instructions = null,
                supportsToolsListChanged = false,
                tools = listOf(tool),
            ),
            capturedAt = Instant.parse("2026-08-03T00:00:00Z"),
        )
        val response = GromozekaServerEnvelope(
            id = "list-mcp-1",
            payload = McpServersResponse(
                listOf(
                    RemoteMcpServerView(
                        server = McpServer(
                            config = decodedCreate.config.copy(
                                transport = decodedCreateTransport.copy(environment = emptyMap())
                            ),
                            snapshot = snapshot,
                            revision = 1,
                            refreshAvailable = false,
                            createdAt = Instant.parse("2026-08-03T00:00:00Z"),
                            updatedAt = Instant.parse("2026-08-03T00:00:00Z"),
                        ),
                        configuredEnvironmentVariables = setOf("PLAYWRIGHT_MCP_EXTENSION_TOKEN"),
                    )
                )
            ),
        )
        val encodedResponse = RemoteProtocolCodec.encodeServerText(response)
        val decodedResponse = RemoteProtocolCodec.decodeServerText(encodedResponse)
            .payload as McpServersResponse

        assertFalse("secret-token" in encodedResponse)
        assertEquals(
            setOf("PLAYWRIGHT_MCP_EXTENSION_TOKEN"),
            decodedResponse.servers.single().configuredEnvironmentVariables,
        )
        assertTrue(
            (decodedResponse.servers.single().server.config.transport as McpServerTransport.BundledStdio)
                .environment
                .isEmpty()
        )

        val probeRequest = GromozekaClientEnvelope(
            id = "test-browser-use-1",
            payload = TestBrowserUseRequest(McpServerId("browser_worker")),
        )
        val decodedProbeRequest = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(probeRequest)
        ).payload as TestBrowserUseRequest
        assertEquals("browser_worker", decodedProbeRequest.serverId.value)

        val screenshot = byteArrayOf(1, 3, 3, 7)
        val probeResponse = GromozekaServerEnvelope(
            id = "test-browser-use-1",
            payload = BrowserUseProbeResponse(
                screenshot = screenshot,
                mediaType = "image/png",
                fileName = "page.png",
            ),
        )
        val decodedProbeResponse = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(probeResponse)
        ).payload as BrowserUseProbeResponse
        assertContentEquals(screenshot, decodedProbeResponse.screenshot)
        assertEquals("image/png", decodedProbeResponse.mediaType)
        assertEquals("page.png", decodedProbeResponse.fileName)
    }

    @Test
    fun jsonEncodesByteArrayAsBase64String() {
        val envelope = audioEnvelope(byteArrayOf(0, 1, 2, 3, 4))

        val encoded = RemoteProtocolCodec.encodeClientText(envelope)
        val decoded = RemoteProtocolCodec.decodeClientText(encoded)

        assertTrue(encoded.contains("\"data\":\"AAECAwQ=\""))
        assertFalse(encoded.contains("\"data\":[0,1,2,3,4]"))
        assertContentEquals(byteArrayOf(0, 1, 2, 3, 4), decoded.audioBytes())
    }

    @Test
    fun cborRoundTripKeepsByteArrayCompact() {
        val bytes = ByteArray(512) { index -> index.toByte() }
        val envelope = audioEnvelope(bytes)

        val jsonBytes = RemoteProtocolCodec.encodeClientText(envelope).encodeToByteArray()
        val cborBytes = RemoteProtocolCodec.encodeClientBinary(envelope)
        val decoded = RemoteProtocolCodec.decodeClientBinary(cborBytes)

        assertContentEquals(bytes, decoded.audioBytes())
        assertTrue(cborBytes.size < jsonBytes.size)
    }

    @Test
    fun cborRoundTripSupportsStoppedSpeechCaptureAudio() {
        val bytes = ByteArray(256) { it.toByte() }
        val envelope = GromozekaServerEnvelope(
            id = "response-capture-1",
            payload = SpeechCaptureStoppedResponse(
                RemoteAudioRecording(
                    sessionId = "capture-1",
                    format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
                    chunks = listOf(RemoteAudioChunk(0, bytes)),
                )
            ),
        )

        val decoded = RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(envelope))
        val response = decoded.payload as SpeechCaptureStoppedResponse

        assertEquals("capture-1", response.recording.sessionId)
        assertContentEquals(bytes, response.recording.chunks.single().data)
    }

    @Test
    fun cborRoundTripSupportsSpeechSynthesisAudio() {
        val bytes = ByteArray(256) { index -> (255 - index).toByte() }
        val envelope = GromozekaServerEnvelope(
            id = "response-speech-1",
            payload = SpeechSynthesisResponse(
                audioData = bytes,
                mediaType = "audio/mpeg",
                fileExtension = "mp3",
            )
        )

        val decoded = RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(envelope))
        val response = decoded.payload as SpeechSynthesisResponse

        assertContentEquals(bytes, response.audioData)
        assertEquals("audio/mpeg", response.mediaType)
        assertEquals("mp3", response.fileExtension)
    }

    @Test
    fun liveCallStartAndCompactionProgressAreScopedToAConversation() {
        val conversationId = Conversation.Id("operator-conversation")
        val start = GromozekaClientEnvelope("start", StartLiveVoiceRequest(conversationId, "stone", "v=0"))
        val waiting = GromozekaServerEnvelope("waiting", ConversationCompactionWaitChangedEvent(
            "subscription", conversationId, ConversationRuntimeTask.Id("operator-task"), waiting = true,
        ))

        val startJson = RemoteProtocolCodec.encodeClientText(start)
        val waitingJson = RemoteProtocolCodec.encodeServerText(waiting)
        assertFalse(startJson.contains("\"threadId\""))
        assertFalse(waitingJson.contains("\"threadId\""))
        assertEquals(start, RemoteProtocolCodec.decodeClientText(startJson))
        assertEquals(waiting, RemoteProtocolCodec.decodeServerText(waitingJson))
        assertEquals(start, RemoteProtocolCodec.decodeClientBinary(RemoteProtocolCodec.encodeClientBinary(start)))
        assertEquals(waiting, RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(waiting)))
    }

    @Test
    fun operatorRepliesAndResponseOutcomesPreserveTheActualTurn() {
        val conversation = Conversation.Id("operator-conversation")
        val turn = ConversationRuntimeTurnId("already-active")
        val step = ConversationRuntimeTask.Id("model-step")
        val input = Conversation.Message(
            id = Conversation.Message.Id("voiced-correction"),
            conversationId = conversation,
            role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage("Use the preview")),
            createdAt = Instant.parse("2026-12-26T00:00:00Z"),
        )
        val inserted = GromozekaServerEnvelope("inserted", MessageUpsertedEvent(
            "subscription", conversation, step, input, cursorSequence = 5, turnId = turn,
        ))
        val completed = GromozekaServerEnvelope("completed", ConversationAgentResponseCompletedEvent(
            "subscription", conversation, turn, step, cursorSequence = 6,
        ))
        val failed = GromozekaServerEnvelope("failed", ConversationAgentTurnFailedEvent(
            "subscription", conversation, turn, step, ConversationRuntimeCompletion.Reason.MODEL_ERROR, cursorSequence = 7,
        ))
        for (envelope in listOf(inserted, completed, failed)) {
            assertEquals(envelope, RemoteProtocolCodec.decodeServerText(RemoteProtocolCodec.encodeServerText(envelope)))
            assertEquals(envelope, RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(envelope)))
        }
    }

    @Test
    fun threadVoiceSessionPayloadsRoundTripWithTheirBoundTargetAndLifecycle() {
        val sessionId = ThreadVoiceSession.Id("thread-voice-1")
        val conversationId = Conversation.Id("conversation-1")
        val threadId = Conversation.Thread.Id("thread-1")
        val agentId = AgentDefinition.Id("agent-1")
        val start = StartThreadVoiceSessionRequest(sessionId, conversationId, threadId, agentId)
        val decodedStart = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(GromozekaClientEnvelope("start", start)),
        ).payload
        assertEquals(start, decodedStart)
        assertEquals(listOf("he", "en", "ru"), (decodedStart as StartThreadVoiceSessionRequest).languages)
        assertTrue(decodedStart.sonioxEndpointDetectionEnabled)
        assertFailsWith<IllegalArgumentException> {
            start.copy(languages = listOf("EN", "en"))
        }
        assertFailsWith<IllegalArgumentException> {
            start.copy(languages = listOf("english"))
        }
        assertFailsWith<IllegalArgumentException> {
            start.copy(languages = listOf(" en "))
        }

        val audio = ThreadVoiceSessionAudioChunkCommand(
            sessionId,
            PcmAudioChunk(0, byteArrayOf(1, 2, 3, 4), byteOrder = PcmByteOrder.LITTLE_ENDIAN),
        )
        val decodedAudio = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(GromozekaClientEnvelope("audio", audio)),
        ).payload as ThreadVoiceSessionAudioChunkCommand
        assertEquals(sessionId, decodedAudio.sessionId)
        assertContentEquals(audio.chunk.data, decodedAudio.chunk.data)
        assertEquals(PcmByteOrder.LITTLE_ENDIAN, decodedAudio.chunk.byteOrder)

        listOf<ClientPayload>(
            StopThreadVoiceSessionCommand(sessionId),
            CancelThreadVoiceSessionCommand(sessionId),
        ).forEach { command ->
            assertEquals(
                command,
                RemoteProtocolCodec.decodeClientText(
                    RemoteProtocolCodec.encodeClientText(GromozekaClientEnvelope("terminal", command)),
                ).payload,
            )
        }

        val at = Instant.parse("2026-12-20T16:00:00Z")
        val snapshot = ThreadVoiceSession(
            id = sessionId,
            conversationId = conversationId,
            threadId = threadId,
            agentDefinitionId = agentId,
            ownerUserId = User.Id("user-1"),
            status = ThreadVoiceSession.Status.ACTIVE,
            revision = 1,
            createdAt = at,
            updatedAt = at,
        )
        val started = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(
                GromozekaServerEnvelope("started", ThreadVoiceSessionStartedResponse(snapshot)),
            ),
        ).payload as ThreadVoiceSessionStartedResponse
        assertEquals(snapshot, started.session)
        val state = RemoteProtocolCodec.decodeServerText(
            RemoteProtocolCodec.encodeServerText(
                GromozekaServerEnvelope("state", ThreadVoiceSessionStateEvent(snapshot)),
            ),
        ).payload as ThreadVoiceSessionStateEvent
        assertEquals(snapshot, state.session)
        val segment = ThreadVoiceSession.Segment(
            sessionId = sessionId,
            segmentId = "soniox-1",
            sequenceNumber = 0,
            speakerId = "2",
            text = "שלום world",
            language = "he",
            startMillis = 100,
            endMillis = 900,
        )
        val finalized = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(
                GromozekaServerEnvelope("segment", ThreadVoiceSegmentFinalizedEvent(segment)),
            ),
        ).payload as ThreadVoiceSegmentFinalizedEvent
        assertEquals(segment, finalized.segment)
    }

    @Test
    fun cborRoundTripSupportsRealtimeTranscriptionPayloads() {
        val availabilityRequest = GromozekaClientEnvelope(
            "live-availability",
            GetRealtimeTranscriptionAvailabilityRequest,
        )
        assertEquals(
            GetRealtimeTranscriptionAvailabilityRequest,
            RemoteProtocolCodec.decodeClientBinary(RemoteProtocolCodec.encodeClientBinary(availabilityRequest)).payload,
        )
        val unavailable = SpeechAvailabilityFailure(
            SpeechAvailabilityFailure.Code.CONNECTION_DISABLED,
            mapOf("connection" to "disabled-live"),
        )
        val availabilityResponse = GromozekaServerEnvelope(
            "live-availability",
            RealtimeTranscriptionAvailabilityResponse(unavailable),
        )
        assertEquals(
            unavailable,
            (RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(availabilityResponse)).payload
                as RealtimeTranscriptionAvailabilityResponse).unavailableReason,
        )

        val startEnvelope = GromozekaClientEnvelope("live-start-1", StartRealtimeTranscriptionRequest(
            sessionId = "live-session-1",
            languages = listOf("he", "en", "ru"),
            sonioxEndpointDetectionEnabled = true,
        ))
        val start = RemoteProtocolCodec.decodeClientBinary(RemoteProtocolCodec.encodeClientBinary(startEnvelope))
            .payload as StartRealtimeTranscriptionRequest
        assertEquals("live-session-1", start.sessionId)
        assertEquals(listOf("he", "en", "ru"), start.languages)
        assertTrue(start.sonioxEndpointDetectionEnabled)
        assertEquals(RealtimeTranscriptionResultMode.SEGMENTS, start.resultMode)
        val bytes = ByteArray(128) { it.toByte() }
        val audioEnvelope = GromozekaClientEnvelope("live-audio-1", RealtimeTranscriptionAudioChunkCommand(
            "live-session-1", PcmAudioChunk(7, bytes),
        ))
        val audio = RemoteProtocolCodec.decodeClientBinary(RemoteProtocolCodec.encodeClientBinary(audioEnvelope))
            .payload as RealtimeTranscriptionAudioChunkCommand
        assertContentEquals(bytes, audio.chunk.data)
        assertEquals(7, audio.chunk.sequenceNumber)
        assertEquals(16_000, audio.chunk.sampleRate)
        assertEquals(PcmByteOrder.BIG_ENDIAN, audio.chunk.byteOrder)
        listOf<ClientPayload>(
            StopRealtimeTranscriptionCommand("live-session-1"),
            CancelRealtimeTranscriptionCommand("live-session-1"),
        ).forEach { terminalCommand ->
            val envelope = GromozekaClientEnvelope("live-terminal", terminalCommand)
            assertEquals(
                terminalCommand,
                RemoteProtocolCodec.decodeClientBinary(RemoteProtocolCodec.encodeClientBinary(envelope)).payload,
            )
        }
        val partialEnvelope = GromozekaServerEnvelope("partial", RealtimeTranscriptionTranscriptEvent(
            "live-session-1", "segment-1", null, "שלום", false,
        ))
        val partial = RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(partialEnvelope))
            .payload as RealtimeTranscriptionTranscriptEvent
        assertEquals(null, partial.sequenceNumber)
        assertEquals("שלום", partial.text)
        assertFalse(partial.isFinal)
        val finalEnvelope = GromozekaServerEnvelope("final", RealtimeTranscriptionTranscriptEvent(
            "live-session-1", "segment-1", 0, "שלום world", true,
            speakerId = "2", language = "he", startMillis = 100, endMillis = 900,
        ))
        val final = RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(finalEnvelope))
            .payload as RealtimeTranscriptionTranscriptEvent
        assertEquals(0, final.sequenceNumber)
        assertTrue(final.isFinal)
        assertEquals("2", final.speakerId)
        assertEquals("he", final.language)
        assertEquals(100L, final.startMillis)
        assertEquals(900L, final.endMillis)
        val completedEnvelope = GromozekaServerEnvelope(
            "completed",
            RealtimeTranscriptionCompletedEvent("live-session-1", "Complete phrase"),
        )
        val completed = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(completedEnvelope),
        ).payload as RealtimeTranscriptionCompletedEvent
        assertEquals("Complete phrase", completed.text)
        val failureEnvelope = GromozekaServerEnvelope("failure", RealtimeTranscriptionFailedEvent(
            "live-session-1", "synthetic failure", retryable = true,
        ))
        val failure = RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(failureEnvelope))
            .payload as RealtimeTranscriptionFailedEvent
        assertTrue(failure.retryable)
        val autoEnvelope = GromozekaClientEnvelope("auto", StartRealtimeTranscriptionRequest("auto-session", languages = emptyList()))
        val auto = RemoteProtocolCodec.decodeClientText(RemoteProtocolCodec.encodeClientText(autoEnvelope))
            .payload as StartRealtimeTranscriptionRequest
        assertEquals(emptyList(), auto.languages)
        assertFalse(auto.sonioxEndpointDetectionEnabled)
    }

    @Test
    fun cborRoundTripSupportsConversationMessageJsonFields() {
        val envelope = GromozekaServerEnvelope(
            id = "response-1",
            payload = MessageUpsertedEvent(
                subscriptionId = "subscription-1",
                conversationId = Conversation.Id("conversation-1"),
                taskId = null,
                message = Conversation.Message(
                    id = Conversation.Message.Id("message-1"),
                    conversationId = Conversation.Id("conversation-1"),
                    role = Conversation.Message.Role.ASSISTANT,
                    content = listOf(
                        Conversation.Message.ContentItem.ToolCall(
                            id = Conversation.Message.ContentItem.ToolCall.Id("tool-1"),
                            call = Conversation.Message.ContentItem.ToolCall.Data(
                                name = "debug_tool",
                                input = JsonObject(mapOf("query" to JsonPrimitive("toyota")))
                            )
                        )
                    ),
                    providerMetadata = JsonObject(mapOf("provider" to JsonPrimitive("test"))),
                    createdAt = Instant.parse("2026-05-11T00:00:00Z"),
                ),
            )
        )

        val decoded = RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(envelope))
        val message = (decoded.payload as MessageUpsertedEvent).message
        val toolCall = message.content.single() as Conversation.Message.ContentItem.ToolCall

        assertEquals(JsonPrimitive("test"), message.providerMetadata["provider"])
        assertEquals(JsonPrimitive("toyota"), (toolCall.call.input as JsonObject)["query"])
    }

    @Test
    fun cborRoundTripSupportsSteeredMessageRequests() {
        val userMessage = Conversation.Message(
            id = Conversation.Message.Id("message-queued-1"),
            conversationId = Conversation.Id("conversation-queued-1"),
            role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage("Continue after the current tool result")),
            createdAt = Instant.parse("2026-05-20T00:00:00Z"),
        )
        val agentDefinitionId = AgentDefinition.Id("agent-queued-1")

        val submitEnvelope = GromozekaClientEnvelope(
            id = "submit-1",
            payload = SubmitMessageRequest(
                conversationId = Conversation.Id("conversation-queued-1"),
                message = userMessage,
                agentDefinitionId = agentDefinitionId,
                delivery = MessageDelivery.STEER,
            )
        )
        val decodedSubmit = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(submitEnvelope)
        ).payload as SubmitMessageRequest

        assertEquals(MessageDelivery.STEER, decodedSubmit.delivery)
        assertEquals("message-queued-1", decodedSubmit.message.id.value)
        assertEquals(agentDefinitionId, decodedSubmit.agentDefinitionId)

        val cancelEnvelope = GromozekaClientEnvelope(
            id = "cancel-queued-1",
            payload = CancelQueuedMessageRequest(
                conversationId = Conversation.Id("conversation-queued-1"),
                messageId = Conversation.Message.Id("message-queued-1"),
            )
        )
        val decodedCancel = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(cancelEnvelope)
        ).payload as CancelQueuedMessageRequest

        assertEquals("message-queued-1", decodedCancel.messageId.value)
    }

    @Test
    fun cborRoundTripSupportsQuickTextActions() {
        val runEnvelope = GromozekaClientEnvelope(
            id = "quick-text-run-1",
            payload = RunQuickTextActionRequest(
                actionId = QuickTextAction.FIX_TEXT_ID,
                text = "helo",
                interfaceLanguage = "he",
            ),
        )
        val decodedRun = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(runEnvelope)
        ).payload as RunQuickTextActionRequest

        assertEquals(QuickTextAction.FIX_TEXT_ID, decodedRun.actionId)
        assertEquals("helo", decodedRun.text)
        assertEquals("he", decodedRun.interfaceLanguage)

        val configuredAction = QuickTextAction.defaults().first().copy(
            agentId = AgentDefinition.Id("quick-text-agent"),
        )
        val listEnvelope = GromozekaServerEnvelope(
            id = "quick-text-list-1",
            payload = QuickTextActionsResponse(listOf(configuredAction)),
        )
        val decodedList = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(listEnvelope)
        ).payload as QuickTextActionsResponse

        assertEquals(listOf(configuredAction), decodedList.actions)

        val resultEnvelope = GromozekaServerEnvelope(
            id = "quick-text-result-1",
            payload = QuickTextActionResultResponse(
                QuickTextActionResult(
                    actionId = QuickTextAction.FIX_TEXT_ID,
                    text = "hello",
                )
            ),
        )
        val decodedResult = RemoteProtocolCodec.decodeServerText(
            RemoteProtocolCodec.encodeServerText(resultEnvelope)
        ).payload as QuickTextActionResultResponse

        assertEquals(QuickTextAction.FIX_TEXT_ID, decodedResult.result.actionId)
        assertEquals("hello", decodedResult.result.text)
    }

    @Test
    fun cborRoundTripSupportsMessageSubmissionAndObservation() {
        val userMessage = Conversation.Message(
            id = Conversation.Message.Id("message-submit-1"),
            conversationId = Conversation.Id("conversation-submit-1"),
            role = Conversation.Message.Role.USER,
            author = Conversation.Message.Author.User(
                userId = User.Id("user-submit-1"),
                displayName = "Ada Lovelace",
            ),
            content = listOf(Conversation.Message.ContentItem.UserMessage("Submit this")),
            createdAt = Instant.parse("2026-05-20T00:00:00Z"),
        )
        val agentDefinitionId = AgentDefinition.Id("agent-submit-1")

        val settings = UpdateConversationAutoRespondersRequest(userMessage.conversationId, setOf(agentDefinitionId))
        assertEquals(settings, RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(GromozekaClientEnvelope("automatic-responders", settings))
        ).payload)

        val postEnvelope = GromozekaClientEnvelope(
            id = "post-1",
            payload = SubmitMessageRequest(
                conversationId = Conversation.Id("conversation-submit-1"),
                message = userMessage,
                agentDefinitionId = null,
                delivery = MessageDelivery.QUEUE,
            )
        )
        val decodedPost = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(postEnvelope)
        ).payload as SubmitMessageRequest

        assertEquals("conversation-submit-1", decodedPost.conversationId.value)
        assertEquals(userMessage, decodedPost.message)
        assertEquals(null, decodedPost.agentDefinitionId)
        assertEquals(MessageDelivery.QUEUE, decodedPost.delivery)

        val submitEnvelope = GromozekaClientEnvelope(
            id = "submit-1",
            payload = SubmitMessageRequest(
                conversationId = Conversation.Id("conversation-submit-1"),
                message = userMessage,
                agentDefinitionId = agentDefinitionId,
                delivery = MessageDelivery.STEER,
            )
        )
        val decodedSubmit = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(submitEnvelope)
        ).payload as SubmitMessageRequest

        assertEquals("conversation-submit-1", decodedSubmit.conversationId.value)
        assertEquals("message-submit-1", decodedSubmit.message.id.value)
        assertEquals(userMessage.author, decodedSubmit.message.author)
        assertEquals(agentDefinitionId, decodedSubmit.agentDefinitionId)
        assertEquals(MessageDelivery.STEER, decodedSubmit.delivery)

        val runtimeMessage = userMessage.copy(
            id = Conversation.Message.Id("runtime-submit-1"),
            role = Conversation.Message.Role.RUNTIME,
            author = Conversation.Message.Author.Runtime(),
            content = listOf(Conversation.Message.ContentItem.RuntimeJson(
                JsonObject(mapOf("kind" to JsonPrimitive("panel_state"))),
            )),
        )
        val decodedRuntime = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(GromozekaClientEnvelope(
                "runtime-submit-1",
                SubmitMessageRequest(userMessage.conversationId, runtimeMessage, agentDefinitionId, MessageDelivery.QUEUE),
            ))
        ).payload as SubmitMessageRequest

        assertEquals(runtimeMessage, decodedRuntime.message)
        assertEquals(agentDefinitionId, decodedRuntime.agentDefinitionId)
        assertEquals(MessageDelivery.QUEUE, decodedRuntime.delivery)

        val observeEnvelope = GromozekaClientEnvelope(
            id = "observe-1",
            payload = ObserveConversationCommand(
                subscriptionId = "subscription-1",
                conversationId = Conversation.Id("conversation-submit-1"),
                afterEventSequence = 41,
            )
        )
        val decodedObserve = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(observeEnvelope)
        ).payload as ObserveConversationCommand

        assertEquals("subscription-1", decodedObserve.subscriptionId)
        assertEquals("conversation-submit-1", decodedObserve.conversationId.value)
        assertEquals(41, decodedObserve.afterEventSequence)

        val messageEnvelope = GromozekaServerEnvelope(
            id = "subscription-1",
            payload = MessageUpsertedEvent(
                subscriptionId = "subscription-1",
                conversationId = Conversation.Id("conversation-submit-1"),
                taskId = ConversationRuntimeTask.Id("message-submit-1"),
                message = userMessage,
                cursorSequence = 42,
            )
        )
        val decodedMessage = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(messageEnvelope)
        ).payload as MessageUpsertedEvent

        assertEquals("subscription-1", decodedMessage.subscriptionId)
        assertEquals("message-submit-1", decodedMessage.taskId?.value)
        assertEquals("message-submit-1", decodedMessage.message.id.value)
        assertEquals(42, decodedMessage.cursorSequence)

        val historyTaskId = ConversationRuntimeTask.Id("history-edit-1")
        val editEnvelope = GromozekaClientEnvelope(
            id = "edit-1",
            payload = EditMessageRequest(
                taskId = historyTaskId,
                conversationId = Conversation.Id("conversation-submit-1"),
                messageId = userMessage.id,
                newContent = listOf(Conversation.Message.ContentItem.UserMessage("Edited")),
            )
        )
        val decodedEdit = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(editEnvelope)
        ).payload as EditMessageRequest

        assertEquals(historyTaskId, decodedEdit.taskId)
        assertEquals(userMessage.id, decodedEdit.messageId)

        val historyChangedEnvelope = GromozekaServerEnvelope(
            id = "subscription-1",
            payload = ConversationHistoryChangedEvent(
                subscriptionId = "subscription-1",
                conversationId = Conversation.Id("conversation-submit-1"),
                taskId = historyTaskId,
                kind = ConversationHistoryMutationKind.EDIT,
                cursorSequence = 43,
            )
        )
        val decodedHistoryChanged = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(historyChangedEnvelope)
        ).payload as ConversationHistoryChangedEvent

        assertEquals(historyTaskId, decodedHistoryChanged.taskId)
        assertEquals(ConversationHistoryMutationKind.EDIT, decodedHistoryChanged.kind)
        assertEquals(43, decodedHistoryChanged.cursorSequence)

        val completedEnvelope = GromozekaServerEnvelope(
            id = "subscription-1",
            payload = ConversationExecutionCompletedEvent(
                subscriptionId = "subscription-1",
                conversationId = Conversation.Id("conversation-submit-1"),
                shouldNotifyUser = false,
                cursorSequence = 44,
            )
        )
        val decodedCompleted = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(completedEnvelope)
        ).payload as ConversationExecutionCompletedEvent

        assertEquals("subscription-1", decodedCompleted.subscriptionId)
        assertEquals("conversation-submit-1", decodedCompleted.conversationId.value)
        assertEquals(false, decodedCompleted.shouldNotifyUser)
        assertEquals(44, decodedCompleted.cursorSequence)

        val replayCompletedEnvelope = GromozekaServerEnvelope(
            id = "subscription-1",
            payload = ConversationReplayCompletedEvent(
                subscriptionId = "subscription-1",
                conversationId = Conversation.Id("conversation-submit-1"),
                cursorSequence = 44,
            )
        )
        val decodedReplayCompleted = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(replayCompletedEnvelope)
        ).payload as ConversationReplayCompletedEvent

        assertEquals("subscription-1", decodedReplayCompleted.subscriptionId)
        assertEquals("conversation-submit-1", decodedReplayCompleted.conversationId.value)
        assertEquals(44, decodedReplayCompleted.cursorSequence)
    }

    @Test
    fun cborRoundTripSupportsRuntimeControlRequest() {
        val envelope = GromozekaClientEnvelope(
            id = "control-runtime-1",
            payload = ControlConversationRuntimeRequest(
                conversationId = Conversation.Id("conversation-control-1"),
                action = ConversationRuntimeControlAction.PAUSE,
            )
        )

        val decoded = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(envelope)
        ).payload as ControlConversationRuntimeRequest

        assertEquals("conversation-control-1", decoded.conversationId.value)
        assertEquals(ConversationRuntimeControlAction.PAUSE, decoded.action)
    }

    @Test
    fun cborRoundTripSupportsCommandTaskCancellation() {
        val envelope = GromozekaClientEnvelope(
            id = "cancel-command-1",
            payload = CancelCommandTaskRequest(
                conversationId = Conversation.Id("conversation-command-1"),
                taskId = CommandTask.Id("command-task-1"),
            )
        )

        val decoded = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(envelope)
        ).payload as CancelCommandTaskRequest

        assertEquals("conversation-command-1", decoded.conversationId.value)
        assertEquals("command-task-1", decoded.taskId.value)
    }

    @Test
    fun cborRoundTripSupportsCommandMonitorCancellation() {
        val envelope = GromozekaClientEnvelope(
            id = "cancel-monitor-1",
            payload = CancelCommandMonitorRequest(
                conversationId = Conversation.Id("conversation-command-1"),
                monitorId = CommandMonitor.Id("command-monitor-1"),
            )
        )

        val decoded = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(envelope)
        ).payload as CancelCommandMonitorRequest

        assertEquals("conversation-command-1", decoded.conversationId.value)
        assertEquals("command-monitor-1", decoded.monitorId.value)
    }

    @Test
    fun cborRoundTripPreservesCommandsAndMonitorsInRuntimeSnapshot() {
        val now = Instant.parse("2026-07-15T12:00:00Z")
        val commandTask = CommandTask(
            id = CommandTask.Id("command-task-1"),
            conversationId = Conversation.Id("conversation-command-1"),
            workerId = ConversationRuntimeWorkerId("worker-command-1"),
            workspaceMountId = WorkspaceMount.Id("mount-command-1"),
            command = "./gradlew build",
            description = "Сборка проекта",
            workingDirectory = "/workspace",
            status = CommandTask.Status.WORKING,
            processId = 321,
            processStartedAt = now,
            outputFile = "/tmp/command-task-1.log",
            outputBytes = 42,
            createdAt = now,
            updatedAt = now,
        )
        val monitor = CommandMonitor(
            id = CommandMonitor.Id("command-monitor-1"),
            conversationId = commandTask.conversationId,
            commandTaskId = commandTask.id,
            workerId = commandTask.workerId,
            workspaceMountId = commandTask.workspaceMountId,
            filterCommand = "grep --line-buffered READY",
            mode = CommandMonitor.Mode.CONTINUOUS,
            startFrom = CommandMonitor.StartFrom.NOW,
            status = CommandMonitor.Status.WORKING,
            sourceOutputCursor = 42,
            processId = 322,
            processStartedAt = now,
            outputFile = "/tmp/command-monitor-1.log",
            errorFile = "/tmp/command-monitor-1.err",
            outputBytes = 6,
            eventOutputCursor = 6,
            eventCount = 1,
            lastEventAt = now,
            lastEventPreview = "READY",
            createdAt = now,
            updatedAt = now,
        )
        val envelope = GromozekaServerEnvelope(
            id = "runtime-command-1",
            payload = StateSyncSnapshotResponse(
                query = ConversationRuntimeStateQuery(commandTask.conversationId),
                cursor = RemoteStateSyncCursor(
                    sourceEpoch = "server-1",
                    streamEpoch = 2,
                    generation = 3,
                ),
                state = ConversationRuntimeStatePayload(
                    ConversationRuntimeSnapshot(
                        revision = 1,
                        conversationId = commandTask.conversationId,
                        state = null,
                        pendingTasks = emptyList(),
                        commandTasks = listOf(commandTask),
                        commandMonitors = listOf(monitor),
                    ),
                ),
            )
        )

        val decoded = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(envelope)
        ).payload as StateSyncSnapshotResponse
        val snapshot = (decoded.state as ConversationRuntimeStatePayload).snapshot

        assertEquals(commandTask, snapshot.commandTasks.single())
        assertEquals(monitor, snapshot.commandMonitors.single())
    }

    @Test
    fun cborRoundTripSupportsStateSyncControlMessages() {
        val query = DeclarativeStateRevisionQuery(RemoteDeclarativeStateResource.PROJECTS)
        val cursor = RemoteStateSyncCursor(
            sourceEpoch = "server-1",
            streamEpoch = 4,
            generation = 7,
        )
        val observe = GromozekaClientEnvelope(
            id = "observe-state-1",
            payload = ObserveStateSyncCommand("subscription-1", query),
        )
        val invalidation = GromozekaServerEnvelope(
            id = "subscription-1",
            payload = StateSyncInvalidatedEvent("subscription-1", query, cursor),
        )

        val decodedObserve = RemoteProtocolCodec.decodeClientBinary(
            RemoteProtocolCodec.encodeClientBinary(observe)
        ).payload as ObserveStateSyncCommand
        val decodedInvalidation = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(invalidation)
        ).payload as StateSyncInvalidatedEvent

        assertEquals(query, decodedObserve.query)
        assertEquals(query, decodedInvalidation.query)
        assertEquals(cursor, decodedInvalidation.cursor)
    }

    @Test
    fun roundTripSupportsDeclarativeRevisionState() {
        val query = DeclarativeStateRevisionQuery(
            resource = RemoteDeclarativeStateResource.PROJECT_CONVERSATIONS,
            scopeId = "project-1",
        )
        val cursor = RemoteStateSyncCursor("server-1", streamEpoch = 3, generation = 9)
        val pull = GromozekaClientEnvelope(
            id = "pull-declarative-1",
            payload = PullStateSyncRequest(query, cursor),
        )
        val snapshot = GromozekaServerEnvelope(
            id = "pull-declarative-1",
            payload = StateSyncSnapshotResponse(query, cursor, DeclarativeStateRevisionPayload),
        )

        val decodedPull = RemoteProtocolCodec.decodeClientText(
            RemoteProtocolCodec.encodeClientText(pull)
        ).payload as PullStateSyncRequest
        val decodedSnapshot = RemoteProtocolCodec.decodeServerBinary(
            RemoteProtocolCodec.encodeServerBinary(snapshot)
        ).payload as StateSyncSnapshotResponse

        assertEquals(query, decodedPull.query)
        assertEquals(cursor, decodedPull.invalidationCursor)
        assertEquals(query, decodedSnapshot.query)
        assertEquals(DeclarativeStateRevisionPayload, decodedSnapshot.state)
    }

    @Test
    fun cborRoundTripSupportsMemoryActionItems() {
        val actionItem = MemoryActionItem(
            id = MemoryActionItem.Id("actionItem-1"),
            namespace = MemoryNamespace("project:demo"),
            title = "Check memory actionItem UI",
            description = "Render current memory actionItems in a read-only panel.",
            status = MemoryActionItem.Status.IN_PROGRESS,
            priority = MemoryActionItem.Priority.HIGH,
            scope = MemoryScope.Global("Demo project"),
            acceptanceCriteria = listOf("Panel shows active actionItems"),
            blockers = listOf("No blocker"),
            confidence = 0.9,
            createdAt = Instant.parse("2026-05-11T00:00:00Z"),
            updatedAt = Instant.parse("2026-05-11T01:00:00Z"),
        )
        val envelope = GromozekaServerEnvelope(
            id = "response-2",
            payload = MemoryActionItemsResponse(
                revision = "revision-1",
                counts = MemoryActionItemCounts(inProgress = 1),
                actionItems = listOf(actionItem)
            )
        )

        val decoded = RemoteProtocolCodec.decodeServerBinary(RemoteProtocolCodec.encodeServerBinary(envelope))
        val response = decoded.payload as MemoryActionItemsResponse

        assertEquals("revision-1", response.revision)
        assertEquals(MemoryActionItem.Status.IN_PROGRESS, response.actionItems.single().status)
        assertEquals("Check memory actionItem UI", response.actionItems.single().title)
    }

    private fun audioEnvelope(bytes: ByteArray): GromozekaClientEnvelope =
        GromozekaClientEnvelope(
            id = "request-1",
            payload = TranscribeAudioRequest(
                recording = RemoteAudioRecording(
                    sessionId = "session-1",
                    format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
                    chunks = listOf(
                        RemoteAudioChunk(
                            sequenceNumber = 0,
                            data = bytes
                        )
                    )
                )
            )
        )

    private fun GromozekaClientEnvelope.audioBytes(): ByteArray =
        ((payload as TranscribeAudioRequest).recording.chunks.single()).data
}
