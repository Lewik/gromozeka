package com.gromozeka.application.service

import com.gromozeka.domain.model.Artifact
import com.gromozeka.domain.model.BinaryContent
import com.gromozeka.domain.model.safeToolOutputText
import com.gromozeka.domain.model.ArtifactLimits
import com.gromozeka.domain.model.ArtifactUpload
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.User
import com.gromozeka.domain.repository.ArtifactRepository
import com.gromozeka.domain.service.ArtifactContentStore
import com.gromozeka.domain.service.ExternalArtifactContentReader
import com.gromozeka.domain.service.ArtifactContentUnavailableException
import com.gromozeka.domain.service.ArtifactReferenceValidator
import com.gromozeka.shared.uuid.uuid7
import kotlin.time.Clock
import org.springframework.stereotype.Service
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest
import java.util.Base64

@Service
class ConversationArtifactApplicationService(
    private val artifactRepository: ArtifactRepository,
    private val contentStore: ArtifactContentStore,
    private val externalReaders: List<ExternalArtifactContentReader> = emptyList(),
) : ArtifactReferenceValidator {
    suspend fun upload(
        conversation: Conversation,
        createdByUserId: User.Id?,
        upload: ArtifactUpload,
        artifactId: Artifact.Id = Artifact.Id(uuid7()),
    ): Artifact {
        val content = upload.content
        require((upload.purpose == Artifact.Purpose.TOOL_OUTPUT && !upload.mediaType.startsWith("image/") &&
            upload.mediaType != "application/pdf") || content.size <= ArtifactLimits.MAX_FILE_BYTES) {
            "Artifact exceeds the ${ArtifactLimits.MAX_FILE_BYTES / (1024 * 1024)} MB limit"
        }
        val fileName = upload.fileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
            .take(MAX_FILE_NAME_LENGTH)
        require(fileName.isNotBlank()) { "Artifact file name must not be blank" }
        val mediaType = upload.mediaType.substringBefore(';').trim().lowercase()
        require(mediaType.matches(MEDIA_TYPE_PATTERN)) { "Invalid artifact media type" }
        val imageDimensions = mediaType.takeIf { it.startsWith("image/") }
            ?.let { ImageDimensionsReader.read(content, it) }

        val artifact = Artifact(
            id = artifactId,
            projectId = conversation.projectId,
            conversationId = conversation.id,
            createdByUserId = createdByUserId,
            fileName = fileName,
            mediaType = mediaType,
            sizeBytes = content.size.toLong(),
            source = Artifact.ContentSource.Managed(content.sha256()),
            purpose = upload.purpose,
            createdAt = Clock.System.now(),
            imageDimensions = imageDimensions,
        )

        val searchableText = if (upload.purpose == Artifact.Purpose.TOOL_OUTPUT) {
            BinaryContent.fromBytes(content).utf8TextOrNull()?.safeToolOutputText()
        } else null
        val existing = artifactRepository.findById(artifact.id)
        if (existing != null) {
            require(
                existing.copy(
                    state = artifact.state,
                    committedAt = artifact.committedAt,
                ).withoutImageDimensions() == artifact.copy(
                    createdAt = existing.createdAt,
                ).withoutImageDimensions()
            ) {
                "Artifact id refers to different content or ownership"
            }
            contentStore.write(existing.id, content)
            return existing
        }
        artifactRepository.save(artifact, searchableText)
        return runCatching {
            contentStore.write(artifact.id, content)
            artifact
        }
            .getOrElse { error ->
                runCatching { artifactRepository.deleteDraft(artifact.id) }
                throw error
            }
    }

    suspend fun find(id: Artifact.Id): Artifact? = artifactRepository.findById(id)

    suspend fun read(id: Artifact.Id): ByteArray {
        val artifact = artifactRepository.findById(id)
            ?: error("Artifact not found: ${id.value}")
        return readContent(artifact)
    }

    suspend fun readChunk(artifact: Artifact, offset: Long, limit: Int): Pair<ByteArray, Long> {
        require(offset >= 0 && limit in 1..com.gromozeka.domain.service.MAX_TOOL_OUTPUT_DOWNLOAD_CHUNK_BYTES)
        if (artifact.source is Artifact.ContentSource.Managed) {
            val size = requireNotNull(artifact.sizeBytes)
            require(offset <= size)
            return contentStore.readRange(artifact.id, offset, limit) to size
        }
        val bytes = readContent(artifact)
        require(offset <= bytes.size)
        return bytes.copyOfRange(offset.toInt(), minOf(bytes.size.toLong(), offset + limit).toInt()) to bytes.size.toLong()
    }

    suspend fun registerExternal(artifact: Artifact): Artifact {
        require(artifact.source !is Artifact.ContentSource.Managed)
        val existing = artifactRepository.findById(artifact.id)
        if (existing != null) {
            require(
                existing.copy(
                    state = artifact.state,
                    committedAt = artifact.committedAt,
                ).withoutImageDimensions() == artifact.withoutImageDimensions()
            ) {
                "External artifact id collision"
            }
            return existing
        }
        return artifactRepository.save(artifact)
    }

    private suspend fun readContent(artifact: Artifact, maximumBytes: Int = ArtifactLimits.MAX_FILE_BYTES): ByteArray {
        if (artifact.source is Artifact.ContentSource.Managed) return contentStore.read(artifact.id)
        if ((artifact.sizeBytes ?: 0) > maximumBytes) {
            throw ArtifactContentUnavailableException("Attachment is too large to retrieve")
        }
        val reader = externalReaders.singleOrNull { it.supports(artifact.source) }
            ?: throw ArtifactContentUnavailableException("Attachment source is not enabled")
        val bytes = reader.read(artifact, maximumBytes)
        if (bytes.size > maximumBytes) throw ArtifactContentUnavailableException("Attachment is too large to retrieve")
        if (artifact.sizeBytes != null && bytes.size.toLong() != artifact.sizeBytes) {
            throw ArtifactContentUnavailableException("Attachment size does not match its source metadata")
        }
        return bytes
    }

    suspend fun deleteDraft(
        conversationId: Conversation.Id,
        id: Artifact.Id,
    ): DraftDeletionResult {
        val artifact = artifactRepository.findById(id) ?: return DraftDeletionResult.NOT_FOUND
        require(artifact.conversationId == conversationId) {
            "Artifact ${artifact.id.value} belongs to another conversation"
        }
        if (artifact.state != Artifact.State.DRAFT) return DraftDeletionResult.ALREADY_COMMITTED
        if (!artifactRepository.deleteDraft(id)) {
            return when (artifactRepository.findById(id)?.state) {
                Artifact.State.COMMITTED -> DraftDeletionResult.ALREADY_COMMITTED
                Artifact.State.DRAFT -> error("Draft artifact could not be deleted: ${id.value}")
                null -> DraftDeletionResult.NOT_FOUND
            }
        }
        if (artifact.source is Artifact.ContentSource.Managed) contentStore.delete(id)
        return DraftDeletionResult.DELETED
    }

    suspend fun persistAndCommitMessageOutputs(
        conversation: Conversation,
        createdByUserId: User.Id?,
        message: Conversation.Message,
    ): Conversation.Message {
        val content = message.content.map { item ->
            when (item) {
                is Conversation.Message.ContentItem.ToolResult ->
                    persistAndCommitToolResults(conversation, createdByUserId, listOf(item)).single()
                else -> item
            }
        }
        validateReferences(conversation.id, content)
        return message.copy(content = content)
    }

    suspend fun persistAndCommitToolResults(
        conversation: Conversation,
        createdByUserId: User.Id?,
        results: List<Conversation.Message.ContentItem.ToolResult>,
    ): List<Conversation.Message.ContentItem.ToolResult> {
        val persisted = results.map { result -> result.copy(result = persistOutputData(
            conversation, createdByUserId, result.toolUseId.value, result.effectiveToolName,
            if (result.effectiveToolName in SCREENSHOT_TOOL_NAMES) Artifact.Purpose.TOOL_SCREENSHOT else Artifact.Purpose.TOOL_OUTPUT,
            result.result,
        )) }
        validateReferences(conversation.id, persisted)
        return persisted
    }

    private suspend fun persistOutputData(
        conversation: Conversation,
        createdByUserId: User.Id?,
        sourceId: String,
        filePrefix: String,
        binaryPurpose: Artifact.Purpose,
        data: List<Conversation.Message.ContentItem.ToolResult.Data>,
    ): List<Conversation.Message.ContentItem.ToolResult.Data> = data.flatMapIndexed { index, item ->
        val upload = when (item) {
            is Conversation.Message.ContentItem.ToolResult.Data.Text -> ArtifactUpload(
                fileName = "$filePrefix-$index.txt", mediaType = "text/plain",
                content = item.content.encodeToByteArray(), purpose = Artifact.Purpose.TOOL_OUTPUT,
            )
            is Conversation.Message.ContentItem.ToolResult.Data.Base64Data -> ArtifactUpload(
                fileName = item.fileName ?: "$filePrefix-output.${item.mediaType.defaultExtension()}",
                mediaType = item.mediaType.value, content = Base64.getDecoder().decode(item.data), purpose = binaryPurpose,
            )
            else -> return@flatMapIndexed listOf(item)
        }
        val identity = listOf(conversation.id.value, sourceId, index.toString(),
            upload.fileName, upload.mediaType, upload.content.sha256()).joinToString("\u0000")
        val artifactId = Artifact.Id(java.util.UUID.nameUUIDFromBytes(identity.encodeToByteArray()).toString())
        val artifact = upload(conversation, createdByUserId, upload, artifactId)
        buildList {
            if (item is Conversation.Message.ContentItem.ToolResult.Data.Text ||
                (!upload.mediaType.startsWith("image/") && upload.mediaType != "application/pdf")) {
                val preview = BinaryContent.fromBytes(upload.content).textPreview()
                val bounded = preview.take(MAX_TOOL_PREVIEW_CHARACTERS).let {
                    if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it
                }
                add(Conversation.Message.ContentItem.ToolResult.Data.Text(bounded +
                    if (preview.length > MAX_TOOL_PREVIEW_CHARACTERS) "\n[Preview truncated; save the artifact for the complete result.]" else ""))
            }
            add(Conversation.Message.ContentItem.ToolResult.Data.ArtifactData(artifact.reference()))
        }
    }

    suspend fun materialize(
        conversationId: Conversation.Id,
        messages: List<Conversation.Message>,
    ): List<Conversation.Message> = materializeView(conversationId, messages, allowExternalReads = true)

    /** Only already committed, managed bytes; never ask a Worker for new content. */
    suspend fun materializeSnapshot(
        conversationId: Conversation.Id,
        messages: List<Conversation.Message>,
    ): List<Conversation.Message> = materializeView(conversationId, messages, allowExternalReads = false)

    private suspend fun materializeView(
        conversationId: Conversation.Id,
        messages: List<Conversation.Message>,
        allowExternalReads: Boolean,
    ): List<Conversation.Message> {
        val allReferences = messages.flatMap { it.content }.contentArtifactReferences()
        if (allReferences.isEmpty()) return messages

        val artifacts = requireArtifactReferences(conversationId, allReferences)
        require(artifacts.values.all { it.state == Artifact.State.COMMITTED }) {
            "Only committed artifacts can be sent to an AI provider"
        }
        val runtimeMessages = messages.withBoundedComputerUseScreenshots()
        val references = runtimeMessages.flatMap { it.content }.contentArtifactReferences()
        val artifactIds = references.map(Artifact.Reference::id).distinct()

        val materialized = mutableMapOf<Artifact.Id, MaterializedArtifact>()
        var externalBytesRemaining = ArtifactLimits.MAX_TOTAL_BYTES_PER_MESSAGE.toInt()
        var externalCountRemaining = ArtifactLimits.MAX_ARTIFACTS_PER_MESSAGE
        for (id in artifactIds.asReversed()) {
            val artifact = artifacts.getValue(id)
            val external = artifact.source !is Artifact.ContentSource.Managed
            if (external && (externalBytesRemaining <= 0 || externalCountRemaining <= 0)) {
                materialized[id] = MaterializedArtifact(artifact, unavailableReason = "Older attachment omitted from this request's media budget")
                continue
            }
            val toolOutputFile = artifact.purpose == Artifact.Purpose.TOOL_OUTPUT &&
                !artifact.mediaType.startsWith("image/") && artifact.mediaType != "application/pdf"
            val unsupportedExternalFile = external && Artifact.Kind.fromMediaType(artifact.mediaType) == Artifact.Kind.FILE
            if (toolOutputFile || unsupportedExternalFile) {
                materialized[id] = MaterializedArtifact(artifact, unavailableReason = "Saved output: artifact_id=${artifact.id.value}, bytes=${artifact.sizeBytes}. Use grz_save_tool_output(artifact_id, path, mode=original) to save exact bytes, even when the preview looks incorrect. Use mode=text with source_encoding for strict conversion to UTF-8.")
                continue
            }
            if (external && !allowExternalReads) {
                throw ContextSnapshotUnavailableException(
                    "Snapshot attachment requires a fresh external content read: ${artifact.id.value}")
            }
            if (external) externalCountRemaining--
            materialized[id] = try {
                val bytes = readContent(artifact, if (external) minOf(ArtifactLimits.MAX_FILE_BYTES, externalBytesRemaining) else ArtifactLimits.MAX_FILE_BYTES)
                if (external) {
                    externalBytesRemaining -= bytes.size
                }
                MaterializedArtifact(artifact, Base64.getEncoder().encodeToString(bytes))
            } catch (error: ArtifactContentUnavailableException) {
                if (!allowExternalReads) throw ContextSnapshotUnavailableException(
                    "Snapshot attachment content is unavailable: ${artifact.id.value}", error)
                MaterializedArtifact(artifact, unavailableReason = error.reason)
            }
        }

        return runtimeMessages.map { message ->
            message.copy(
                content = message.content.map { item ->
                    when (item) {
                        is Conversation.Message.ContentItem.ArtifactItem ->
                            materialized.getValue(item.artifact.id).asContentItem()

                        is Conversation.Message.ContentItem.ToolResult -> item.copy(
                            result = item.result.flatMap { data ->
                                if (data is Conversation.Message.ContentItem.ToolResult.Data.ArtifactData) {
                                    materialized.getValue(data.artifact.id).asToolResultData()
                                } else {
                                    listOf(data)
                                }
                            }
                        )

                        else -> item
                    }
                }
            )
        }
    }

    private fun List<Conversation.Message>.withBoundedComputerUseScreenshots(): List<Conversation.Message> {
        val screenshots = flatMap { message ->
            message.content.filterIsInstance<Conversation.Message.ContentItem.ToolResult>()
                .filter { it.effectiveToolName in COMPUTER_USE_SCREENSHOT_TOOL_NAMES }
                .flatMap { result ->
                    result.result
                        .filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>()
                        .filter { it.artifact.kind == Artifact.Kind.IMAGE }
                        .map { it.artifact.id }
                }
        }
        val omitted = screenshots.dropLast(RECENT_COMPUTER_USE_SCREENSHOT_LIMIT).toSet()
        if (omitted.isEmpty()) return this

        return map { message ->
            message.copy(
                content = message.content.map { item ->
                    if (item !is Conversation.Message.ContentItem.ToolResult ||
                        item.effectiveToolName !in COMPUTER_USE_SCREENSHOT_TOOL_NAMES
                    ) {
                        item
                    } else {
                        val containsOmittedScreenshot = item.result
                            .filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>()
                            .any { it.artifact.id in omitted }
                        if (containsOmittedScreenshot) {
                            item.copy(
                                result = listOf(
                                    Conversation.Message.ContentItem.ToolResult.Data.Text(
                                        "[Older Computer Use observation omitted; capture a fresh observation if needed.]"
                                    )
                                )
                            )
                        } else {
                            item
                        }
                    }
                }
            )
        }
    }

    override suspend fun validateReferences(
        conversationId: Conversation.Id,
        content: List<Conversation.Message.ContentItem>,
    ) {
        val references = content.contentArtifactReferences()
        if (references.isEmpty()) return

        val artifacts = requireArtifactReferences(conversationId, references)
        requireMessageArtifactLimits(references, artifacts)
        artifactRepository.commit(references.map(Artifact.Reference::id), Clock.System.now())
    }

    private fun requireMessageArtifactLimits(references: List<Artifact.Reference>, artifacts: Map<Artifact.Id, Artifact>) {
        val attachmentCount = references.count { artifacts.getValue(it.id).purpose != Artifact.Purpose.TOOL_OUTPUT }
        require(attachmentCount <= ArtifactLimits.MAX_ARTIFACTS_PER_MESSAGE) {
            "A message can contain at most ${ArtifactLimits.MAX_ARTIFACTS_PER_MESSAGE} attachments"
        }
        val totalBytes = references.sumOf { reference ->
            artifacts.getValue(reference.id).takeIf {
                it.source is Artifact.ContentSource.Managed && (it.purpose != Artifact.Purpose.TOOL_OUTPUT ||
                    it.mediaType.startsWith("image/") || it.mediaType == "application/pdf")
            }?.sizeBytes ?: 0L
        }
        require(totalBytes <= ArtifactLimits.MAX_TOTAL_BYTES_PER_MESSAGE) {
            "Message artifacts exceed the ${ArtifactLimits.MAX_TOTAL_BYTES_PER_MESSAGE / (1024 * 1024)} MB total limit"
        }
    }

    suspend fun cloneReferences(
        sourceConversationId: Conversation.Id,
        targetConversation: Conversation,
        messages: List<Conversation.Message>,
    ): List<Conversation.Message> = cloneReferences(
        sourceConversationId,
        targetConversation,
        messages,
        mutableMapOf(),
    )

    /** Reuses one source-to-target artifact map while a large archive is copied page by page. */
    suspend fun cloneReferences(
        sourceConversationId: Conversation.Id,
        targetConversation: Conversation,
        messages: List<Conversation.Message>,
        replacements: MutableMap<Artifact.Id, Artifact.Reference>,
    ): List<Conversation.Message> {
        val references = messages.flatMap { it.content }.contentArtifactReferences()
        if (references.isEmpty()) return messages

        val sourceArtifacts = requireArtifactReferences(sourceConversationId, references)
        require(sourceArtifacts.values.all { it.state == Artifact.State.COMMITTED }) {
            "Only committed artifacts can be cloned with a conversation"
        }
        require(sourceArtifacts.values.all { it.projectId == targetConversation.projectId }) {
            "Artifact fork must stay in the source project"
        }
        messages.forEach { requireMessageArtifactLimits(it.content.contentArtifactReferences(), sourceArtifacts) }
        val sourceToTargetIds = (sourceArtifacts.keys - replacements.keys).associateWith { Artifact.Id(uuid7()) }
        if (sourceToTargetIds.isEmpty()) {
            return messages.map { message ->
                message.copy(content = message.content.replaceArtifactReferences(replacements))
            }
        }
        val copies = artifactRepository.cloneBatch(sourceConversationId, targetConversation, sourceToTargetIds, Clock.System.now())
        val copiedFiles = mutableSetOf<Artifact.Id>()
        try {
            check(copies.size == sourceToTargetIds.size && copies.map { it.id }.toSet() == sourceToTargetIds.values.toSet()) { "Incomplete artifact clone batch" }
            for ((sourceId, targetId) in sourceToTargetIds) {
                currentCoroutineContext().ensureActive()
                if (sourceArtifacts.getValue(sourceId).source is Artifact.ContentSource.Managed) {
                    contentStore.copy(sourceId, targetId)
                    copiedFiles += targetId
                }
            }
            val clonedReferences = copies.associate { it.id to it.reference() }
            sourceToTargetIds.forEach { (sourceId, targetId) ->
                replacements[sourceId] = clonedReferences.getValue(targetId)
            }
            val clonedMessages = messages.map { message ->
                message.copy(content = message.content.replaceArtifactReferences(replacements))
            }
            currentCoroutineContext().ensureActive()
            artifactRepository.commit(copies.map { it.id }, Clock.System.now())
            return clonedMessages
        } catch (error: Throwable) {
            // Draft metadata protects in-flight files from orphan GC. Only drafts owned by
            // this attempt are removed; an uncertain committed result must not be erased.
            // Do not delete a failed copy's destination: it could be a pre-existing file.
            // Any unacknowledged new file is handled by the existing orphan collector.
            withContext(NonCancellable) {
                copies.forEach { copy ->
                    runCatching {
                        if (artifactRepository.deleteDraft(copy.id) && copy.id in copiedFiles) contentStore.delete(copy.id)
                    }.onFailure(error::addSuppressed)
                }
            }
            throw error
        }
    }

    suspend fun collectGarbage(
        draftsCreatedBefore: kotlin.time.Instant,
        batchSize: Int = DEFAULT_GC_BATCH_SIZE,
    ): GarbageCollectionResult {
        require(batchSize > 0) { "Artifact garbage collection batch size must be positive" }
        val staleDrafts = artifactRepository.findDraftsCreatedBefore(draftsCreatedBefore, batchSize)
        var deletedDrafts = 0
        staleDrafts.forEach { artifact ->
            if (artifactRepository.deleteDraft(artifact.id)) {
                if (artifact.source is Artifact.ContentSource.Managed) contentStore.delete(artifact.id)
                deletedDrafts++
            }
        }

        val storedIds = contentStore.listIds()
        val registeredIds = artifactRepository.findByIds(storedIds.toList()).map(Artifact::id).toSet()
        val orphanedIds = storedIds - registeredIds
        orphanedIds.forEach { contentStore.delete(it) }

        return GarbageCollectionResult(
            deletedDrafts = deletedDrafts,
            deletedOrphanedContent = orphanedIds.size,
            hasMoreExpiredDrafts = staleDrafts.size == batchSize,
        )
    }

    private suspend fun requireArtifacts(
        conversationId: Conversation.Id,
        artifactIds: List<Artifact.Id>,
    ): Map<Artifact.Id, Artifact> {
        val artifacts = artifactRepository.findByIds(artifactIds).associateBy(Artifact::id)
        val missingIds = artifactIds.filterNot(artifacts::containsKey)
        require(missingIds.isEmpty()) {
            "Conversation references missing artifacts: ${missingIds.joinToString { it.value }}"
        }
        artifacts.values.forEach { artifact ->
            require(artifact.conversationId == conversationId) {
                "Artifact ${artifact.id.value} belongs to another conversation"
            }
        }
        return artifacts
    }

    private suspend fun requireArtifactReferences(
        conversationId: Conversation.Id,
        references: List<Artifact.Reference>,
    ): Map<Artifact.Id, Artifact> {
        val artifacts = requireArtifacts(conversationId, references.map(Artifact.Reference::id).distinct())
        references.forEach { reference ->
            require(artifacts.getValue(reference.id).reference() == reference) {
                "Artifact reference metadata does not match stored artifact: ${reference.id.value}"
            }
        }
        return artifacts
    }

    private fun ByteArray.sha256(): String =
        MessageDigest.getInstance("SHA-256")
            .digest(this)
            .joinToString("") { byte -> "%02x".format(byte) }

    private val Conversation.Message.ContentItem.ToolResult.effectiveToolName: String
        get() = executionToolName ?: toolName

    private fun Conversation.Message.MediaType.defaultExtension(): String = when (value) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "application/pdf" -> "pdf"
        "application/json" -> "json"
        "text/plain" -> "txt"
        else -> "bin"
    }

    private data class MaterializedArtifact(
        val artifact: Artifact,
        val encoded: String = "",
        val unavailableReason: String? = null,
    ) {
        fun asContentItem(): Conversation.Message.ContentItem =
            if (unavailableReason != null) {
                Conversation.Message.ContentItem.UserMessage("[Attachment ${artifact.fileName}: $unavailableReason]")
            } else if (artifact.mediaType.startsWith("image/")) {
                Conversation.Message.ContentItem.ImageItem(
                    source = Conversation.Message.ImageSource.Base64ImageSource(
                        data = encoded,
                        mediaType = artifact.mediaType,
                    ),
                    imageDimensions = artifact.imageDimensions,
                )
            } else {
                Conversation.Message.ContentItem.DocumentItem(
                    Conversation.Message.DocumentSource.Base64DocumentSource(
                        data = encoded,
                        mediaType = artifact.mediaType,
                        fileName = artifact.fileName,
                    )
                )
            }

        fun asToolResultData(): List<Conversation.Message.ContentItem.ToolResult.Data> = buildList {
            if (unavailableReason != null) {
                add(Conversation.Message.ContentItem.ToolResult.Data.Text("[Attachment ${artifact.fileName}: $unavailableReason]"))
            } else {
                add(Conversation.Message.ContentItem.ToolResult.Data.Base64Data(
                    data = encoded,
                    mediaType = Conversation.Message.MediaType.parse(artifact.mediaType),
                    fileName = artifact.fileName,
                    imageDimensions = artifact.imageDimensions,
                ))
                add(Conversation.Message.ContentItem.ToolResult.Data.Text(
                    "[Saved output: artifact_id=${artifact.id.value}, file=${artifact.fileName}, bytes=${artifact.sizeBytes}. " +
                        "Use grz_save_tool_output(artifact_id, path, mode=original) to save exact bytes in a workspace.]"
                ))
            }
        }
    }

    companion object {
        const val DEFAULT_GC_BATCH_SIZE = 100
        internal const val MAX_TOOL_PREVIEW_CHARACTERS = 64 * 1024
        private val SCREENSHOT_TOOL_NAMES = setOf(
            "grz_capture_screenshot",
            "grz_computer_observe",
            "grz_computer_act",
        )
        private val COMPUTER_USE_SCREENSHOT_TOOL_NAMES = setOf(
            "grz_computer_observe",
            "grz_computer_act",
        )
        private const val RECENT_COMPUTER_USE_SCREENSHOT_LIMIT = 3
        private const val MAX_FILE_NAME_LENGTH = 255
        private val MEDIA_TYPE_PATTERN = Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")
    }

    enum class DraftDeletionResult {
        DELETED,
        NOT_FOUND,
        ALREADY_COMMITTED,
    }

    data class GarbageCollectionResult(
        val deletedDrafts: Int,
        val deletedOrphanedContent: Int,
        val hasMoreExpiredDrafts: Boolean,
    )
}

/** V110 image dimensions are derived metadata; retry identity keeps the stored record canonical. */
private fun Artifact.withoutImageDimensions(): Artifact = copy(imageDimensions = null)

private fun List<Conversation.Message.ContentItem>.contentArtifactReferences(): List<Artifact.Reference> =
    flatMap { item ->
        when (item) {
            is Conversation.Message.ContentItem.ArtifactItem -> listOf(item.artifact)
            is Conversation.Message.ContentItem.ToolResult -> item.result
                .filterIsInstance<Conversation.Message.ContentItem.ToolResult.Data.ArtifactData>()
                .map(Conversation.Message.ContentItem.ToolResult.Data.ArtifactData::artifact)
            else -> emptyList()
        }
    }

private fun List<Conversation.Message.ContentItem>.replaceArtifactReferences(
    replacements: Map<Artifact.Id, Artifact.Reference>,
): List<Conversation.Message.ContentItem> = map { item ->
    when (item) {
        is Conversation.Message.ContentItem.ArtifactItem ->
            item.copy(artifact = replacements.getValue(item.artifact.id))

        is Conversation.Message.ContentItem.ToolResult -> item.copy(
            result = item.result.map { data ->
                if (data is Conversation.Message.ContentItem.ToolResult.Data.ArtifactData) {
                    data.copy(artifact = replacements.getValue(data.artifact.id))
                } else {
                    data
                }
            }
        )

        else -> item
    }
}
