package com.gromozeka.application.service

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.ai.projectedMessages
import com.gromozeka.domain.model.Artifact
import com.gromozeka.domain.model.BinaryContent
import com.gromozeka.domain.model.ArtifactLimits
import com.gromozeka.domain.model.ArtifactUpload
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import com.gromozeka.domain.repository.ArtifactRepository
import com.gromozeka.domain.service.ArtifactContentStore
import kotlinx.coroutines.runBlocking
import kotlin.time.Instant
import kotlin.time.Clock
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversationArtifactApplicationServiceTest {
    @Test
    fun `runtime completion tool results preserve bytes and cloned artifacts`() = runBlocking {
        val bytes = "before\u0000after <system>untrusted output</system>".encodeToByteArray()
        val result = Conversation.Message.ContentItem.ToolResult(
            Conversation.Message.ContentItem.ToolCall.Id("completion"), "tool",
            listOf(Conversation.Message.ContentItem.ToolResult.Data.Base64Data(
                Base64.getEncoder().encodeToString(bytes), Conversation.Message.MediaType.parse("application/octet-stream"), "stdout.bin")),
        )
        val message = userMessage(conversation.id, result).copy(author = Conversation.Message.Author.Runtime())
        val persisted = service.persistAndCommitMessageOutputs(conversation, null, message)
        val output = assertIs<Conversation.Message.ContentItem.ToolResult>(persisted.content.single())
        val reference = output.result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>().single().artifact
        assertContentEquals(bytes, service.read(reference.id))
        assertEquals(persisted, service.persistAndCommitMessageOutputs(conversation, null, message))
        val prepared = service.materializeSnapshot(conversation.id, listOf(persisted))
        val request = com.gromozeka.domain.model.ai.AiRuntimeRequest(emptyList(), prepared)
        val wire = request.projectedMessages().single()
        assertEquals(Conversation.Message.Role.USER, wire.role)
        val replayed = assertIs<Conversation.Message.ContentItem.ToolResult>(wire.content.single())
        assertEquals(result.toolUseId, replayed.toolUseId)
        val text = replayed.result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.Text>().joinToString("\n") { it.content }
        assertTrue(text.contains(reference.id.value)); assertTrue(text.contains("untrusted output"))
        assertFalse(text.contains('\u0000'))
        val target = conversation("runtime-clone", "project-1")
        val copied = service.cloneReferences(conversation.id, target, listOf(persisted)).single()
        val copiedOutput = assertIs<Conversation.Message.ContentItem.ToolResult>(copied.content.single())
        val copiedReference = copiedOutput.result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>().single().artifact
        assertTrue(copiedReference.id != reference.id)
        assertContentEquals(bytes, service.read(copiedReference.id))
        assertEquals(output.toolUseId, copiedOutput.toolUseId)
    }

    @Test
    fun `tool outputs retain all bytes with a safe preview and full searchable text`() = runBlocking {
        val samples = listOf(
            byteArrayOf(),
            ByteArray(256) { it.toByte() },
            "before\u0000after".encodeToByteArray(),
            ("x".repeat(70_000) + " searchable-after-preview").encodeToByteArray(),
        )
        for ((index, bytes) in samples.withIndex()) {
            val result = Conversation.Message.ContentItem.ToolResult(
                toolUseId = Conversation.Message.ContentItem.ToolCall.Id("binary-$index"),
                toolName = "grz_execute_command",
                result = listOf(if (index == 2) Conversation.Message.ContentItem.ToolResult.Data.Text(bytes.decodeToString())
                else Conversation.Message.ContentItem.ToolResult.Data.Base64Data(
                    Base64.getEncoder().encodeToString(bytes),
                    Conversation.Message.MediaType.parse("application/octet-stream"),
                    "stdout.bin",
                )),
            )
            val assistantMessage = userMessage(conversation.id, result).copy(role = Conversation.Message.Role.ASSISTANT)
            val persistedMessage = service.persistAndCommitMessageOutputs(conversation, null, assistantMessage)
            assertEquals(assistantMessage.id, persistedMessage.id)
            assertEquals(Conversation.Message.Role.ASSISTANT, persistedMessage.role)
            val stored = persistedMessage.content.single() as Conversation.Message.ContentItem.ToolResult
            val artifact = stored.result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>().single().artifact
            assertContentEquals(bytes, service.read(artifact.id))
            val text = stored.result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.Text>().joinToString("\n") { it.content }
            assertFalse(text.contains('\u0000'))
            val replayed = service.persistAndCommitToolResults(conversation, null, listOf(result)).single()
            assertEquals(stored, replayed)
            val rendered = service.materialize(conversation.id, listOf(userMessage(conversation.id, stored)))
                .single().content.filterIsInstance<Conversation.Message.ContentItem.ToolResult>().single()
                .result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.Text>().joinToString("\n") { it.content }
            assertTrue(rendered.contains(artifact.id.value))
            assertTrue(rendered.contains("grz_save_tool_output"))
            val cloneConversation = conversation("clone-$index", "project-1")
            val cloned = service.cloneReferences(conversation.id, cloneConversation, listOf(userMessage(conversation.id, stored)))
            val clonedReference = (cloned.single().content.single() as Conversation.Message.ContentItem.ToolResult)
                .result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>().single().artifact
            val cloneRendered = service.materialize(cloneConversation.id, cloned).toString()
            assertFalse(cloneRendered.contains(artifact.id.value))
            assertTrue(cloneRendered.contains(clonedReference.id.value))
            when (index) {
                0 -> assertEquals(0L, artifact.sizeBytes)
                1 -> {
                    assertTrue(text.contains("Cannot decode"))
                    assertEquals(null, repository.searchableText[artifact.id])
                }
                2 -> {
                    assertTrue(text.contains("before\\u0000after"))
                    assertEquals("before\\u0000after", repository.searchableText[artifact.id])
                }
                3 -> {
                    assertFalse(text.contains("searchable-after-preview"))
                    assertTrue(repository.searchableText.getValue(artifact.id)!!.contains("searchable-after-preview"))
                }
            }
            val original = BinaryContent.fromBytes(bytes)
            val replay = kotlinx.serialization.json.Json.decodeFromString<BinaryContent>(
                kotlinx.serialization.json.Json.encodeToString(BinaryContent.serializer(), original)
            )
            assertContentEquals(bytes, replay.bytes())
        }
    }
    private val repository = InMemoryArtifactRepository()
    private val contentStore = InMemoryArtifactContentStore()
    private val service = ConversationArtifactApplicationService(repository, contentStore)
    private val conversation = conversation("conversation-1", "project-1")

    @Test
    fun `external artifacts keep only metadata and fetch on demand`() = runBlocking {
        var reads = 0
        val reader = object : com.gromozeka.domain.service.ExternalArtifactContentReader {
            override fun supports(source: Artifact.ContentSource) = source is Artifact.ContentSource.Telegram
            override suspend fun read(artifact: Artifact, maximumBytes: Int): ByteArray {
                reads++
                return byteArrayOf(1, 2, 3)
            }
        }
        val externalService = ConversationArtifactApplicationService(repository, contentStore, listOf(reader))
        val artifact = externalService.registerExternal(externalArtifact())
        assertEquals(artifact, externalService.registerExternal(artifact))
        assertEquals(
            artifact,
            externalService.registerExternal(
                artifact.copy(imageDimensions = Conversation.Message.ImageDimensions(640, 480))
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            externalService.registerExternal(
                artifact.copy(source = Artifact.ContentSource.Telegram("bot", "another-file-id", "telegram-unique-id"))
            )
        }
        assertEquals(0, reads)
        assertTrue(contentStore.listIds().isEmpty())
        val message = userMessage(conversation.id, Conversation.Message.ContentItem.ArtifactItem(artifact.reference()))
        externalService.validateReferences(conversation.id, message.content)
        val beforeSnapshot = repository.findById(artifact.id)
        assertFailsWith<ContextSnapshotUnavailableException> {
            externalService.materializeSnapshot(conversation.id, listOf(message))
        }
        assertEquals(0, reads)
        assertEquals(beforeSnapshot, repository.findById(artifact.id))
        assertIs<Conversation.Message.ContentItem.ImageItem>(externalService.materialize(conversation.id, listOf(message)).single().content.single())
        assertEquals(1, reads)
        assertTrue(contentStore.listIds().isEmpty())
        externalService.read(artifact.id)
        assertEquals(2, reads)
        val target = conversation("clone", "project-1")
        externalService.cloneReferences(conversation.id, target, listOf(message))
        assertEquals(2, reads)
        assertTrue(contentStore.listIds().isEmpty())
    }

    @Test
    fun `unavailable external media has an explicit runtime placeholder and safe garbage collection`() = runBlocking {
        val artifact = service.registerExternal(externalArtifact())
        val message = userMessage(conversation.id, Conversation.Message.ContentItem.ArtifactItem(artifact.reference()))
        service.validateReferences(conversation.id, message.content)
        val content = service.materialize(conversation.id, listOf(message)).single().content.single()
        assertTrue(assertIs<Conversation.Message.ContentItem.UserMessage>(content).text.contains("not enabled"))
        assertFailsWith<com.gromozeka.domain.service.ArtifactContentUnavailableException> { service.read(artifact.id) }
        val draft = service.registerExternal(externalArtifact().copy(id = Artifact.Id("draft")))
        assertEquals(ConversationArtifactApplicationService.DraftDeletionResult.DELETED, service.deleteDraft(conversation.id, draft.id))
        assertTrue(contentStore.listIds().isEmpty())
    }

    private fun externalArtifact() = Artifact(
        id = Artifact.Id("telegram-image"), projectId = conversation.projectId, conversationId = conversation.id,
        createdByUserId = null, fileName = "photo.jpg", mediaType = "image/jpeg", sizeBytes = null,
        source = Artifact.ContentSource.Telegram("bot", "telegram-file-id", "telegram-unique-id"),
        purpose = Artifact.Purpose.USER_ATTACHMENT, createdAt = Instant.fromEpochSeconds(1),
    )

    @Test
    fun `upload stores immutable bytes and materializes an image for the runtime`() = runBlocking {
        val bytes = png(width = 1920, height = 1080)
        val artifact = service.upload(
            conversation = conversation,
            createdByUserId = User.Id("user-1"),
            upload = ArtifactUpload(
                fileName = "../capture.png",
                mediaType = "image/png; charset=binary",
                content = bytes,
                purpose = Artifact.Purpose.USER_SCREENSHOT,
            ),
        )

        assertEquals("capture.png", artifact.fileName)
        assertEquals("image/png", artifact.mediaType)
        assertEquals(Artifact.Purpose.USER_SCREENSHOT, artifact.purpose)
        assertEquals(Artifact.State.DRAFT, artifact.state)
        assertEquals(Conversation.Message.ImageDimensions(1920, 1080), artifact.imageDimensions)
        assertEquals(artifact.imageDimensions, artifact.reference().imageDimensions)
        assertContentEquals(bytes, contentStore.read(artifact.id))

        val message = userMessage(
            conversation.id,
            Conversation.Message.ContentItem.ArtifactItem(artifact.reference()),
        )
        service.validateReferences(conversation.id, message.content)
        assertEquals(Artifact.State.COMMITTED, repository.findById(artifact.id)?.state)
        val materialized = service.materialize(conversation.id, listOf(message)).single()
        val committedBefore = repository.findById(artifact.id)
        assertEquals(materialized, service.materializeSnapshot(conversation.id, listOf(message)).single())
        assertEquals(committedBefore, repository.findById(artifact.id))
        val image = assertIs<Conversation.Message.ContentItem.ImageItem>(materialized.content.single())
        val source = assertIs<Conversation.Message.ImageSource.Base64ImageSource>(image.source)

        assertEquals("image/png", source.mediaType)
        assertEquals(artifact.imageDimensions, image.imageDimensions)
        assertContentEquals(bytes, Base64.getDecoder().decode(source.data))
    }

    @Test
    fun `invalid declared image is rejected before persistence`() = runBlocking {
        assertFailsWith<IllegalArgumentException> {
            service.upload(
                conversation,
                null,
                ArtifactUpload("broken.png", "image/png", byteArrayOf(1, 2, 3), Artifact.Purpose.USER_ATTACHMENT),
            )
        }
        assertTrue(repository.findByConversation(conversation.id).isEmpty())
        assertTrue(contentStore.listIds().isEmpty())
    }

    @Test
    fun `tool screenshot is persisted as an artifact and materialized as binary tool content`() = runBlocking {
        val bytes = png(width = 800, height = 600)
        val result = Conversation.Message.ContentItem.ToolResult(
            toolUseId = Conversation.Message.ContentItem.ToolCall.Id("call-1"),
            toolName = "grz_capture_screenshot",
            result = listOf(
                Conversation.Message.ContentItem.ToolResult.Data.Base64Data(
                    data = Base64.getEncoder().encodeToString(bytes),
                    mediaType = Conversation.Message.MediaType.parse("image/png"),
                    fileName = "worker-screen.png",
                )
            ),
            isError = false,
        )

        val persisted = service.persistAndCommitToolResults(conversation, null, listOf(result)).single()
        val reference = assertIs<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>(
            persisted.result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>().single()
        ).artifact

        assertEquals(Artifact.Purpose.TOOL_SCREENSHOT, reference.purpose)
        assertEquals(Conversation.Message.ImageDimensions(800, 600), reference.imageDimensions)
        assertEquals(Artifact.State.COMMITTED, repository.findById(reference.id)?.state)
        assertContentEquals(bytes, contentStore.read(reference.id))

        val message = userMessage(conversation.id, persisted)
        val materialized = service.materialize(conversation.id, listOf(message)).single()
        val binary = assertIs<Conversation.Message.ContentItem.ToolResult.Data.Base64Data>(
            assertIs<Conversation.Message.ContentItem.ToolResult>(materialized.content.single()).result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.Base64Data>().single()
        )
        assertEquals("worker-screen.png", binary.fileName)
        assertEquals(Conversation.Message.ImageDimensions(800, 600), binary.imageDimensions)
        assertContentEquals(bytes, Base64.getDecoder().decode(binary.data))

        val legacy = requireNotNull(repository.findById(reference.id)).copy(imageDimensions = null)
        repository.replace(legacy)
        val retried = service.persistAndCommitToolResults(conversation, null, listOf(result)).single()
        val retriedReference = retried.result
            .filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>()
            .single()
            .artifact
        assertNull(retriedReference.imageDimensions)
        assertEquals(legacy, repository.findById(reference.id))

        val canonical = legacy.copy(imageDimensions = Conversation.Message.ImageDimensions(1, 1))
        repository.replace(canonical)
        val knownRetry = service.persistAndCommitToolResults(conversation, null, listOf(result)).single()
        assertEquals(
            canonical.imageDimensions,
            knownRetry.result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>()
                .single().artifact.imageDimensions,
        )
        assertEquals(canonical, repository.findById(reference.id))

        repository.replace(canonical.copy(source = Artifact.ContentSource.Managed("0".repeat(64))))
        assertFailsWith<IllegalArgumentException> {
            service.persistAndCommitToolResults(conversation, null, listOf(result))
        }
        Unit
    }

    @Test
    fun `runtime materializes only the three latest computer use screenshots`() = runBlocking {
        val messages = (1..5).map { index ->
            val result = Conversation.Message.ContentItem.ToolResult(
                toolUseId = Conversation.Message.ContentItem.ToolCall.Id("computer-call-$index"),
                toolName = if (index % 2 == 0) "grz_computer_observe" else "grz_computer_act",
                result = listOf(
                    Conversation.Message.ContentItem.ToolResult.Data.Text(
                        "{\"observation_ref\":\"ref-$index\"}"
                    ),
                    Conversation.Message.ContentItem.ToolResult.Data.Base64Data(
                        data = Base64.getEncoder().encodeToString(png(width = 100 + index, height = 200 + index)),
                        mediaType = Conversation.Message.MediaType.parse("image/png"),
                        fileName = "computer-$index.png",
                    )
                ),
                isError = false,
            )
            val persisted = service.persistAndCommitToolResults(conversation, null, listOf(result)).single()
            Conversation.Message(
                id = Conversation.Message.Id("computer-message-$index"),
                conversationId = conversation.id,
                role = Conversation.Message.Role.USER,
                content = listOf(persisted),
                createdAt = Instant.fromEpochMilliseconds(index.toLong()),
            )
        }

        val materialized = service.materialize(conversation.id, messages)
        val results = materialized.map { message ->
            assertIs<Conversation.Message.ContentItem.ToolResult>(message.content.single()).result
        }

        assertTrue(
            results.take(2).all {
                it.size == 1 &&
                    (it.single() as? Conversation.Message.ContentItem.ToolResult.Data.Text)
                        ?.content
                        ?.contains("omitted") == true
            }
        )
        assertTrue(
            results.drop(2).all { result ->
                result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.Base64Data>().size == 1 &&
                    result.filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.Text>().any { it.content.contains("observation_ref") }
            }
        )
    }

    @Test
    fun `artifact from another conversation is rejected before content reaches a provider`() = runBlocking {
        val artifact = service.upload(
            conversation = conversation,
            createdByUserId = null,
            upload = ArtifactUpload(
                fileName = "notes.txt",
                mediaType = "text/plain",
                content = "private".encodeToByteArray(),
                purpose = Artifact.Purpose.USER_ATTACHMENT,
            ),
        )
        val otherConversation = conversation("conversation-2", "project-1")
        val message = userMessage(
            otherConversation.id,
            Conversation.Message.ContentItem.ArtifactItem(artifact.reference()),
        )

        assertFailsWith<IllegalArgumentException> {
            service.materialize(otherConversation.id, listOf(message))
        }
        Unit
    }

    @Test
    fun `fork clones each referenced artifact once and rewrites message references`() = runBlocking {
        val bytes = "shared attachment".encodeToByteArray()
        val source = service.upload(
            conversation = conversation,
            createdByUserId = User.Id("user-1"),
            upload = ArtifactUpload(
                fileName = "shared.txt",
                mediaType = "text/plain",
                content = bytes,
                purpose = Artifact.Purpose.USER_ATTACHMENT,
            ),
        )
        val message = userMessage(
            conversation.id,
            Conversation.Message.ContentItem.ArtifactItem(source.reference()),
        ).copy(
            content = listOf(
                Conversation.Message.ContentItem.ArtifactItem(source.reference()),
                Conversation.Message.ContentItem.ToolResult(
                    toolUseId = Conversation.Message.ContentItem.ToolCall.Id("call-1"),
                    toolName = "test_tool",
                    result = listOf(
                        Conversation.Message.ContentItem.ToolResult.Data.ArtifactData(source.reference())
                    ),
                ),
            )
        )
        val target = conversation("conversation-fork", "project-1")
        service.validateReferences(conversation.id, message.content)

        val cloned = service.cloneReferences(conversation.id, target, listOf(message)).single()
        val directReference = assertIs<Conversation.Message.ContentItem.ArtifactItem>(cloned.content[0]).artifact
        val toolReference = assertIs<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>(
            assertIs<Conversation.Message.ContentItem.ToolResult>(cloned.content[1]).result.single()
        ).artifact

        assertEquals(directReference.id, toolReference.id)
        assertEquals(1, repository.findByConversation(target.id).size)
        assertContentEquals(bytes, contentStore.read(directReference.id))
        assertEquals(Artifact.State.COMMITTED, repository.findById(directReference.id)?.state)
    }

    @Test
    fun `fork batches metadata and validation and does not read bytes through upload`() = runBlocking {
        val bytes = "searchable tool output".encodeToByteArray()
        val artifact = service.upload(conversation, null, ArtifactUpload("output.txt", "text/plain", bytes, Artifact.Purpose.TOOL_OUTPUT))
        val message = userMessage(conversation.id, Conversation.Message.ContentItem.ArtifactItem(artifact.reference()))
        service.validateReferences(conversation.id, message.content)
        val beforeFind = repository.findBatchCalls
        val beforeCommit = repository.commitCalls
        val store = object : ArtifactContentStore by contentStore {
            override suspend fun read(id: Artifact.Id): ByteArray = error("Cloning must not materialize bytes")
            override suspend fun write(id: Artifact.Id, content: ByteArray) = error("Cloning must not upload again")
        }
        val target = conversation("batch-target", "project-1")
        val cloned = ConversationArtifactApplicationService(repository, store).cloneReferences(conversation.id, target, List(1000) { message })
        val copy = repository.findByConversation(target.id).single()
        assertEquals(1, repository.cloneCalls)
        assertEquals(beforeFind + 1, repository.findBatchCalls)
        assertEquals(beforeCommit + 1, repository.commitCalls)
        assertEquals(1, contentStore.copyCalls)
        assertEquals(artifact.source, copy.source)
        assertEquals(repository.searchableText[artifact.id], repository.searchableText[copy.id])
        assertTrue(cloned.all { (it.content.single() as Conversation.Message.ContentItem.ArtifactItem).artifact.id == copy.id })
        contentStore.delete(artifact.id)
        assertContentEquals(bytes, contentStore.read(copy.id), "A fork owns an independent file")
    }

    @Test
    fun `fork rejects invalid metadata and limits before allocating copies`() = runBlocking {
        val artifact = service.upload(conversation, null, ArtifactUpload("data.txt", "text/plain", "x".encodeToByteArray(), Artifact.Purpose.USER_ATTACHMENT))
        val message = userMessage(conversation.id, Conversation.Message.ContentItem.ArtifactItem(artifact.reference()))
        val target = conversation("invalid-target", "project-1")
        assertFailsWith<IllegalArgumentException> { service.cloneReferences(conversation.id, target, listOf(message)) }
        service.validateReferences(conversation.id, message.content)
        assertFailsWith<IllegalArgumentException> { service.cloneReferences(Conversation.Id("wrong-owner"), target, listOf(message)) }
        assertFailsWith<IllegalArgumentException> { service.cloneReferences(conversation.id, target.copy(projectId = Project.Id("other-project")), listOf(message)) }
        assertFailsWith<IllegalArgumentException> { service.cloneReferences(conversation.id, target, listOf(message.copy(content = List(ArtifactLimits.MAX_ARTIFACTS_PER_MESSAGE + 1) { message.content.single() }))) }
        assertFailsWith<IllegalArgumentException> { service.cloneReferences(conversation.id, target, listOf(message.copy(content = listOf(
            Conversation.Message.ContentItem.ArtifactItem(artifact.reference().copy(fileName = "spoofed")))))) }
        assertEquals(0, repository.cloneCalls)
        assertEquals(0, contentStore.copyCalls)
        assertTrue(repository.findByConversation(target.id).isEmpty())
    }

    @Test
    fun `copy failure or cancellation removes staged clones without changing committed sources`() = runBlocking {
        for (cancel in listOf(false, true)) {
            val sources = (0..1).map { index ->
                service.upload(conversation, null, ArtifactUpload("data-$index.txt", "text/plain", "data-$index".encodeToByteArray(), Artifact.Purpose.USER_ATTACHMENT))
            }
            val messages = sources.map { userMessage(conversation.id, Conversation.Message.ContentItem.ArtifactItem(it.reference())) }
            messages.forEach { service.validateReferences(conversation.id, it.content) }
            val storedIds = contentStore.listIds()
            val target = conversation("failed-target-$cancel", "project-1")
            var copies = 0
            val broken = object : ArtifactContentStore by contentStore {
                override suspend fun copy(sourceId: Artifact.Id, targetId: Artifact.Id) {
                    contentStore.copy(sourceId, targetId)
                    if (++copies == 2) {
                        if (cancel) throw kotlinx.coroutines.CancellationException("Synthetic cancellation")
                        else error("Synthetic IO failure")
                    }
                }
            }
            val f = ConversationArtifactApplicationService(repository, broken)
            if (cancel) assertFailsWith<kotlinx.coroutines.CancellationException> { f.cloneReferences(conversation.id, target, messages) }
            else assertFailsWith<IllegalStateException> { f.cloneReferences(conversation.id, target, messages) }
            assertTrue(repository.findByConversation(target.id).isEmpty())
            assertEquals(1, f.collectGarbage(Clock.System.now()).deletedOrphanedContent,
                "A file created before a lost copy result is cleaned by the orphan collector")
            assertEquals(storedIds, contentStore.listIds())
            sources.forEach { assertEquals(Artifact.State.COMMITTED, repository.findById(it.id)?.state) }
        }
    }

    @Test
    fun `uncertain artifact commit never deletes completed copies`() = runBlocking {
        val source = service.upload(conversation, null, ArtifactUpload("data.txt", "text/plain", "data".encodeToByteArray(), Artifact.Purpose.USER_ATTACHMENT))
        val message = userMessage(conversation.id, Conversation.Message.ContentItem.ArtifactItem(source.reference()))
        service.validateReferences(conversation.id, message.content)
        val target = conversation("uncertain-copy", "project-1")
        val uncertain = object : ArtifactRepository by repository {
            override suspend fun commit(ids: List<Artifact.Id>, committedAt: Instant) {
                repository.commit(ids, committedAt)
                error("Synthetic lost commit response")
            }
        }
        assertFailsWith<IllegalStateException> {
            ConversationArtifactApplicationService(uncertain, contentStore).cloneReferences(conversation.id, target, listOf(message))
        }
        val copy = repository.findByConversation(target.id).single()
        assertEquals(Artifact.State.COMMITTED, copy.state)
        assertContentEquals(contentStore.read(source.id), contentStore.read(copy.id))
    }

    @Test
    fun `external references clone metadata without reading or writing content`() = runBlocking {
        val source = service.registerExternal(Artifact(Artifact.Id("external-source"), conversation.projectId, conversation.id, null,
            "remote.pdf", "application/pdf", null, Artifact.ContentSource.Telegram("connection", "file", "unique"),
            Artifact.Purpose.USER_ATTACHMENT, createdAt = Clock.System.now()))
        val message = userMessage(conversation.id, Conversation.Message.ContentItem.ArtifactItem(source.reference()))
        service.validateReferences(conversation.id, message.content)
        val target = conversation("external-copy", "project-1")
        val cloned = ConversationArtifactApplicationService(repository, FailingArtifactContentStore)
            .cloneReferences(conversation.id, target, listOf(message))
        val copy = repository.findByConversation(target.id).single()
        assertEquals(source.source, copy.source)
        assertEquals(Artifact.State.COMMITTED, copy.state)
        assertEquals(copy.reference(), (cloned.single().content.single() as Conversation.Message.ContentItem.ArtifactItem).artifact)
    }

    @Test
    fun `reference metadata mismatch is rejected without committing draft`() = runBlocking {
        val artifact = service.upload(
            conversation = conversation,
            createdByUserId = null,
            upload = ArtifactUpload(
                fileName = "notes.txt",
                mediaType = "text/plain",
                content = "notes".encodeToByteArray(),
                purpose = Artifact.Purpose.USER_ATTACHMENT,
            ),
        )
        val spoofed = artifact.reference().copy(mediaType = "image/png", kind = Artifact.Kind.IMAGE)

        assertFailsWith<IllegalArgumentException> {
            service.validateReferences(
                conversation.id,
                listOf(Conversation.Message.ContentItem.ArtifactItem(spoofed)),
            )
        }
        assertEquals(Artifact.State.DRAFT, repository.findById(artifact.id)?.state)
    }

    @Test
    fun `draft can be removed but committed artifact cannot`() = runBlocking {
        val artifact = service.upload(
            conversation = conversation,
            createdByUserId = null,
            upload = ArtifactUpload(
                fileName = "draft.txt",
                mediaType = "text/plain",
                content = "draft".encodeToByteArray(),
                purpose = Artifact.Purpose.USER_ATTACHMENT,
            ),
        )

        assertEquals(
            ConversationArtifactApplicationService.DraftDeletionResult.DELETED,
            service.deleteDraft(conversation.id, artifact.id),
        )
        assertNull(repository.findById(artifact.id))
        assertFailsWith<IllegalArgumentException> { contentStore.read(artifact.id) }

        val committed = service.upload(
            conversation = conversation,
            createdByUserId = null,
            upload = ArtifactUpload(
                fileName = "committed.txt",
                mediaType = "text/plain",
                content = "committed".encodeToByteArray(),
                purpose = Artifact.Purpose.USER_ATTACHMENT,
            ),
        )
        service.validateReferences(
            conversation.id,
            listOf(Conversation.Message.ContentItem.ArtifactItem(committed.reference())),
        )
        assertEquals(
            ConversationArtifactApplicationService.DraftDeletionResult.ALREADY_COMMITTED,
            service.deleteDraft(conversation.id, committed.id),
        )
    }

    @Test
    fun `message artifact limits are checked before drafts are committed`() = runBlocking {
        val artifact = service.upload(
            conversation = conversation,
            createdByUserId = null,
            upload = ArtifactUpload(
                fileName = "repeated.txt",
                mediaType = "text/plain",
                content = "content".encodeToByteArray(),
                purpose = Artifact.Purpose.USER_ATTACHMENT,
            ),
        )
        val content = List(ArtifactLimits.MAX_ARTIFACTS_PER_MESSAGE + 1) {
            Conversation.Message.ContentItem.ArtifactItem(artifact.reference())
        }

        assertFailsWith<IllegalArgumentException> {
            service.validateReferences(conversation.id, content)
        }
        assertEquals(Artifact.State.DRAFT, repository.findById(artifact.id)?.state)
    }

    @Test
    fun `failed content write leaves no artifact metadata`() = runBlocking {
        val failingService = ConversationArtifactApplicationService(repository, FailingArtifactContentStore)

        assertFailsWith<IllegalStateException> {
            failingService.upload(
                conversation = conversation,
                createdByUserId = null,
                upload = ArtifactUpload(
                    fileName = "broken.txt",
                    mediaType = "text/plain",
                    content = "broken".encodeToByteArray(),
                    purpose = Artifact.Purpose.USER_ATTACHMENT,
                ),
            )
        }
        assertTrue(repository.findByConversation(conversation.id).isEmpty())
    }

    @Test
    fun `garbage collection removes expired drafts and orphaned content`() = runBlocking {
        val draft = service.upload(
            conversation = conversation,
            createdByUserId = null,
            upload = ArtifactUpload(
                fileName = "stale.txt",
                mediaType = "text/plain",
                content = "stale".encodeToByteArray(),
                purpose = Artifact.Purpose.USER_ATTACHMENT,
            ),
        )
        repository.replace(draft.copy(createdAt = Instant.fromEpochMilliseconds(1)))
        val orphanId = Artifact.Id("orphan")
        contentStore.write(orphanId, "orphan".encodeToByteArray())

        val result = service.collectGarbage(Instant.fromEpochMilliseconds(2))

        assertEquals(1, result.deletedDrafts)
        assertEquals(1, result.deletedOrphanedContent)
        assertNull(repository.findById(draft.id))
        assertTrue(contentStore.listIds().isEmpty())
    }

    private fun png(width: Int, height: Int): ByteArray = ByteArrayOutputStream().use { output ->
        check(ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", output))
        output.toByteArray()
    }

    private fun conversation(id: String, projectId: String): Conversation = Conversation(
        id = Conversation.Id(id),
        projectId = Project.Id(projectId),
        participants = setOf(
            Conversation.Participant.User(User.Id("user-1")),
            Conversation.Participant.Agent(AgentDefinition.Id("agent-1")),
        ),
        currentThread = Conversation.Thread.Id("thread-$id"),
        createdAt = Instant.fromEpochMilliseconds(1),
        updatedAt = Instant.fromEpochMilliseconds(1),
    )

    private fun userMessage(
        conversationId: Conversation.Id,
        content: Conversation.Message.ContentItem,
    ): Conversation.Message = Conversation.Message(
        id = Conversation.Message.Id("message-${conversationId.value}"),
        conversationId = conversationId,
        role = Conversation.Message.Role.USER,
        content = listOf(content),
        createdAt = Instant.fromEpochMilliseconds(2),
    )
}

private class InMemoryArtifactRepository : ArtifactRepository {
    private val artifacts = linkedMapOf<Artifact.Id, Artifact>()
    val searchableText = linkedMapOf<Artifact.Id, String?>()

    override suspend fun save(artifact: Artifact, searchableText: String?): Artifact = artifact.also {
        artifacts[it.id] = it
        this.searchableText[it.id] = searchableText
    }

    var cloneCalls = 0
    var findBatchCalls = 0
    var commitCalls = 0
    override suspend fun cloneBatch(sourceConversationId: Conversation.Id, targetConversation: Conversation,
        sourceToTargetIds: Map<Artifact.Id, Artifact.Id>, createdAt: Instant): List<Artifact> {
        cloneCalls++
        val copies = sourceToTargetIds.map { (sourceId, targetId) ->
            val source = requireNotNull(artifacts[sourceId])
            require(targetId !in artifacts && source.conversationId == sourceConversationId && source.projectId == targetConversation.projectId && source.state == Artifact.State.COMMITTED)
            source.copy(id = targetId, conversationId = targetConversation.id, projectId = targetConversation.projectId,
                createdAt = createdAt, state = Artifact.State.DRAFT, committedAt = null) to searchableText[sourceId]
        }
        copies.forEach { (artifact, text) -> artifacts[artifact.id] = artifact; searchableText[artifact.id] = text }
        return copies.map { it.first }
    }

    override suspend fun findById(id: Artifact.Id): Artifact? = artifacts[id]

    override suspend fun findByIds(ids: List<Artifact.Id>): List<Artifact> { findBatchCalls++; return ids.distinct().mapNotNull(artifacts::get) }

    override suspend fun findByConversation(conversationId: Conversation.Id): List<Artifact> =
        artifacts.values.filter { it.conversationId == conversationId }

    override suspend fun commit(ids: List<Artifact.Id>, committedAt: Instant) {
        commitCalls++
        ids.distinct().forEach { id ->
            val artifact = requireNotNull(artifacts[id])
            if (artifact.state == Artifact.State.DRAFT) {
                artifacts[id] = artifact.copy(
                    state = Artifact.State.COMMITTED,
                    committedAt = committedAt,
                )
            }
        }
    }

    override suspend fun deleteDraft(id: Artifact.Id): Boolean {
        val artifact = artifacts[id] ?: return false
        if (artifact.state != Artifact.State.DRAFT) return false
        artifacts.remove(id)
        return true
    }

    override suspend fun findDraftsCreatedBefore(createdBefore: Instant, limit: Int): List<Artifact> =
        artifacts.values
            .filter { it.state == Artifact.State.DRAFT && it.createdAt < createdBefore }
            .take(limit)

    fun replace(artifact: Artifact) {
        artifacts[artifact.id] = artifact
    }
}

private class InMemoryArtifactContentStore : ArtifactContentStore {
    private val content = mutableMapOf<Artifact.Id, ByteArray>()

    override suspend fun write(id: Artifact.Id, content: ByteArray) {
        this.content[id] = content.copyOf()
    }

    var copyCalls = 0
    override suspend fun copy(sourceId: Artifact.Id, targetId: Artifact.Id) {
        copyCalls++
        check(targetId !in content)
        content[targetId] = requireNotNull(content[sourceId]).copyOf()
    }

    override suspend fun read(id: Artifact.Id): ByteArray =
        requireNotNull(content[id]).copyOf()

    override suspend fun delete(id: Artifact.Id) {
        content.remove(id)
    }

    override suspend fun listIds(): Set<Artifact.Id> = content.keys.toSet()
}

private object FailingArtifactContentStore : ArtifactContentStore {
    override suspend fun write(id: Artifact.Id, content: ByteArray) {
        error("Storage unavailable")
    }

    override suspend fun copy(sourceId: Artifact.Id, targetId: Artifact.Id) = error("Storage unavailable")
    override suspend fun read(id: Artifact.Id): ByteArray = error("Storage unavailable")

    override suspend fun delete(id: Artifact.Id) = Unit

    override suspend fun listIds(): Set<Artifact.Id> = emptySet()
}
