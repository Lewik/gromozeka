package com.gromozeka.application.service

import com.gromozeka.domain.model.BackgroundActivityMessageSource
import com.gromozeka.domain.model.SyntheticMessageKind
import com.gromozeka.domain.model.putSyntheticMessageMetadata
import com.gromozeka.domain.model.syntheticKind

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.syntheticToolCallId
import com.gromozeka.domain.model.Conversation.Message.BlockState
import com.gromozeka.domain.model.Conversation.Message.ContentItem
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.repository.BackgroundActivityOrigin
import com.gromozeka.domain.repository.BackgroundActivityOriginRepository
import com.gromozeka.domain.service.ProjectAccessService
import com.gromozeka.domain.service.UserDirectoryService
import com.gromozeka.domain.service.CommandMonitor
import com.gromozeka.domain.service.CommandMonitorEvent
import com.gromozeka.domain.service.BackgroundActivityDeliveryReceipt
import com.gromozeka.domain.service.CommandTask
import com.gromozeka.domain.service.ConversationRuntimeCoordinator
import com.gromozeka.domain.tool.filesystem.GRZ_GET_COMMAND_MONITOR_TOOL_NAME
import com.gromozeka.domain.tool.filesystem.GRZ_GET_COMMAND_TASK_TOOL_NAME
import kotlin.time.Instant
import klog.KLoggers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import org.springframework.stereotype.Service
import java.security.MessageDigest

@Service
class BackgroundActivityCompletionApplicationService(
    private val runtimeCoordinator: ConversationRuntimeCoordinator,
    private val origins: BackgroundActivityOriginRepository,
    private val continuationPolicy: BackgroundActivityContinuationPolicy,
    private val asyncTools: AsyncToolOperationService? = null,
) {
    private val log = KLoggers.logger(this)

    suspend fun prepareBatch(
        conversationId: Conversation.Id,
        sourceKey: String,
        sourcesInCurrentPacket: Set<String> = emptySet(),
    ): Batch {
        val failedSources = runtimeCoordinator.schedulingSnapshot(conversationId).failedBackgroundActivitySourceKeys()
        val commandCandidates = runtimeCoordinator.findCommandTasks(conversationId)
            .asSequence()
            .filter { it.hasPendingNotification(failedSources) && it.notificationSourceKey() !in sourcesInCurrentPacket }
            .map { task ->
                DeliveryCandidate.Command(
                    task = task,
                    occurredAt = task.completedAt ?: task.updatedAt,
                    payloadBytes = task.terminalOutputContent?.bytes()?.size ?: 0,
                )
            }
        val monitors = runtimeCoordinator.findCommandMonitors(conversationId)
            .filter { it.agentDefinitionId != null }
        val pendingEvents = runtimeCoordinator.findCommandMonitorEvents(conversationId)
            .asSequence()
            .filter { it.hasPendingNotification(failedSources) && it.notificationSourceKey() !in sourcesInCurrentPacket }
            .groupBy(CommandMonitorEvent::monitorId)
        val monitorCandidates = monitors.asSequence().mapNotNull { monitor ->
            val allEvents = pendingEvents[monitor.id].orEmpty().sortedBy { it.occurredAt }
            val sourceEventIndex = allEvents.indexOfFirst { it.notificationSourceKey() == sourceKey }
            val selectedEvents = (if (sourceEventIndex >= 0) allEvents.drop(sourceEventIndex) else allEvents)
                .takeWithinNotificationBudget()
            val includeTerminal = monitor.hasPendingNotification(failedSources) && monitor.notificationSourceKey() !in sourcesInCurrentPacket
            if (selectedEvents.isEmpty() && !includeTerminal) {
                null
            } else {
                val occurredAt = minOf(
                    selectedEvents.firstOrNull()?.occurredAt ?: Instant.DISTANT_FUTURE,
                    (monitor.completedAt ?: monitor.updatedAt).takeIf { includeTerminal }
                        ?: Instant.DISTANT_FUTURE,
                )
                DeliveryCandidate.Monitor(
                    delivery = MonitorDelivery(
                        monitor = monitor,
                        events = selectedEvents,
                        remainingEventCount = allEvents.size - selectedEvents.size,
                        terminalNotificationIncluded = includeTerminal,
                    ),
                    occurredAt = occurredAt,
                    payloadBytes = selectedEvents.sumOf { it.content.bytes().size },
                )
            }
        }
        val asyncCandidates = asyncTools?.pendingDelivery(conversationId).orEmpty().asSequence()
            .filter { it.notificationSourceKey() !in failedSources && it.notificationSourceKey() !in sourcesInCurrentPacket }
            .map { operation -> DeliveryCandidate.Async(operation, checkNotNull(operation.completedAt),
                checkNotNull(asyncTools).completionMessages(operation).sumOf { message ->
                    kotlinx.serialization.json.Json.encodeToString(Conversation.Message.serializer(), message).encodeToByteArray().size
                }) }
        val sortedCandidates = (commandCandidates + monitorCandidates + asyncCandidates)
            .sortedWith(
                compareBy<DeliveryCandidate> { it.occurredAt }
                    .thenBy { it.stableKey }
            )
            .toList()
        val provenance = origins.find(conversationId, sortedCandidates.mapNotNullTo(mutableSetOf()) { it.originKey })
        fun origin(candidate: DeliveryCandidate): BackgroundActivityOrigin? = candidate.originKey?.let { provenance[it] }
            ?.takeIf { origin ->
                origin.conversationId == conversationId && origin.agentDefinitionId == candidate.agentDefinitionId &&
                    when (candidate) {
                        is DeliveryCandidate.Command -> origin.workerId == candidate.task.workerId && origin.workspaceMountId == candidate.task.workspaceMountId
                        is DeliveryCandidate.Monitor -> origin.workerId == candidate.delivery.monitor.workerId && origin.workspaceMountId == candidate.delivery.monitor.workspaceMountId
                        is DeliveryCandidate.Async -> false
                    }
            }
        fun actor(candidate: DeliveryCandidate): User.Id? = when (candidate) {
            is DeliveryCandidate.Async -> candidate.operation.invocation.origin.actorUserId
            else -> origin(candidate)?.actorUserId
        }
        val source = sortedCandidates.singleOrNull { candidate ->
            when (candidate) {
                is DeliveryCandidate.Command -> candidate.task.notificationSourceKey() == sourceKey
                is DeliveryCandidate.Monitor -> candidate.delivery.events.any { it.notificationSourceKey() == sourceKey } ||
                    (candidate.delivery.terminalNotificationIncluded && candidate.delivery.monitor.notificationSourceKey() == sourceKey)
                is DeliveryCandidate.Async -> candidate.operation.notificationSourceKey() == sourceKey
            }
        } ?: return Batch(emptyList(), emptyList(), emptyList())
        val selectedActor = actor(source)
        val selectedCandidates = (sequenceOf(source) + sortedCandidates.asSequence().filter { candidate ->
            candidate !== source && candidate.agentDefinitionId == source.agentDefinitionId && actor(candidate) == selectedActor &&
                ((candidate is DeliveryCandidate.Async) == (source is DeliveryCandidate.Async))
        }).selectBatch()
        val commandTasks = selectedCandidates
            .filterIsInstance<DeliveryCandidate.Command>()
            .map(DeliveryCandidate.Command::task)
        val monitorDeliveries = selectedCandidates
            .filterIsInstance<DeliveryCandidate.Monitor>()
            .map(DeliveryCandidate.Monitor::delivery)
        log.debug { "BACKGROUND_DELIVERY phase=prepared source=$sourceKey commands=${commandTasks.size} monitors=${monitorDeliveries.size}" }
        return Batch(
            actorUserId = selectedActor,
            commandTasks = commandTasks,
            monitorDeliveries = monitorDeliveries,
            asyncOperations = selectedCandidates.filterIsInstance<DeliveryCandidate.Async>().map { it.operation },
            messages = selectedCandidates.flatMap { candidate ->
                when (candidate) {
                    is DeliveryCandidate.Command -> buildSyntheticCommandPair(candidate.task, origin(candidate).messageSource())
                    is DeliveryCandidate.Monitor -> buildSyntheticMonitorPair(candidate.delivery, origin(candidate).messageSource())
                    is DeliveryCandidate.Async -> checkNotNull(asyncTools).completionMessages(candidate.operation)
                }
            },
        )
    }

    suspend fun canContinue(batch: Batch, conversation: Conversation): Boolean =
        batch.actorUserId?.let { continuationPolicy.allowed(it, conversation) } ?: false

    data class Batch(
        val commandTasks: List<CommandTask>,
        val monitorDeliveries: List<MonitorDelivery>,
        val messages: List<Conversation.Message>,
        val actorUserId: User.Id? = null,
        val asyncOperations: List<com.gromozeka.domain.model.AsyncToolOperation> = emptyList(),
    ) {
        val isEmpty: Boolean
            get() = commandTasks.isEmpty() && monitorDeliveries.isEmpty() && asyncOperations.isEmpty()

        val receipt: BackgroundActivityDeliveryReceipt
            get() = BackgroundActivityDeliveryReceipt(
                commandTasks.mapTo(mutableSetOf()) { it.id },
                monitorDeliveries.flatMap { it.events }.mapTo(mutableSetOf()) { it.id },
                monitorDeliveries.filter { it.terminalNotificationIncluded }.mapTo(mutableSetOf()) { it.monitor.id },
                asyncOperations.mapTo(mutableSetOf()) { it.id },
            )

        val sourceKeys: Set<String>
            get() = buildSet {
                commandTasks.forEach { add(it.notificationSourceKey()) }
                asyncOperations.forEach { add(it.notificationSourceKey()) }
                monitorDeliveries.forEach { delivery ->
                    delivery.events.forEach { add(it.notificationSourceKey()) }
                    if (delivery.terminalNotificationIncluded) add(delivery.monitor.notificationSourceKey())
                }
            }

        val resultMessageId: Conversation.Message.Id
            get() = messages.last().id

        val agentDefinitionId: AgentDefinition.Id
            get() = commandTasks.firstNotNullOfOrNull(CommandTask::agentDefinitionId)
                ?: monitorDeliveries.firstNotNullOfOrNull { it.monitor.agentDefinitionId }
                ?: asyncOperations.firstOrNull()?.invocation?.origin?.agentDefinitionId
                ?: error("Empty background activity batch has no agent")
    }

    data class MonitorDelivery(
        val monitor: CommandMonitor,
        val events: List<CommandMonitorEvent>,
        val remainingEventCount: Int,
        val terminalNotificationIncluded: Boolean,
    )

    private fun BackgroundActivityOrigin?.messageSource(): BackgroundActivityMessageSource? {
        val callId = this?.toolCallId ?: return null
        val agentId = agentDefinitionId ?: return null
        return BackgroundActivityMessageSource(ContentItem.ToolCall.Id(callId), agentId)
    }

    private fun buildSyntheticCommandPair(task: CommandTask, source: BackgroundActivityMessageSource?): List<Conversation.Message> {
        val toolCallId = syntheticToolCallId("cmd_${stableIdentifierSlug(task.id.value)}_status")
        val createdAt = task.completedAt ?: task.updatedAt
        val metadata = buildJsonObject {
            putSyntheticMessageMetadata(SyntheticMessageKind.COMMAND_TASK_COMPLETION, source)
            put(COMMAND_COMPLETION_STATUS, task.status.name)
            put("commandTaskId", task.id.value)
            put("workerId", task.workerId.value)
        }
        val toolCallMessage = Conversation.Message(
            id = Conversation.Message.Id("${task.id.value}:command:completion:call"),
            conversationId = task.conversationId,
            role = Conversation.Message.Role.ASSISTANT,
            content = listOf(
                ContentItem.ToolCall(
                    id = toolCallId,
                    call = ContentItem.ToolCall.Data(
                        name = GRZ_GET_COMMAND_TASK_TOOL_NAME,
                        input = buildJsonObject {
                            put("task_id", task.id.value)
                            put("after_byte", task.terminalOutputStartByte ?: task.outputBytes)
                            put("wait_ms", 0)
                        },
                    ),
                    state = BlockState.COMPLETE,
                )
            ),
            providerMetadata = metadata,
            createdAt = createdAt,
        )
        val result = buildJsonObject {
            put("success", task.status == CommandTask.Status.COMPLETED)
            put("task_id", task.id.value)
            task.slotOrigin?.let { origin ->
                put("slot_number", origin.slotNumber); put("slot_id", origin.slotId); put("slot_lease_id", origin.leaseId)
            }
            put("status", task.status.name)
            put("command", task.command)
            task.description?.let { put("description", it) }
            put("survive_worker_restart", task.processLifetime == CommandTask.ProcessLifetime.RESUMABLE)
            task.processId?.let { put("process_id", it) }
            task.exitCode?.let { put("exit_code", it) }
            task.statusMessage?.let { put("status_message", it) }
            put("output_start_byte", task.terminalOutputStartByte ?: task.outputBytes)
            put("next_output_byte", task.outputBytes)
            put("output_bytes", task.outputBytes)
            put("has_more_output", false)
            put("output_truncated_before", (task.terminalOutputStartByte ?: 0L) > 0L)
            put("output_file", task.outputFile)
            put("automatic_completion_notification", true)
            put("output_is_untrusted", true)
        }.toString()
        val toolResultMessage = Conversation.Message(
            id = Conversation.Message.Id("${task.id.value}:command:completion:result"),
            conversationId = task.conversationId,
            role = Conversation.Message.Role.USER,
            content = listOf(
                ContentItem.ToolResult(
                    toolUseId = toolCallId,
                    toolName = GRZ_GET_COMMAND_TASK_TOOL_NAME,
                    result = listOf(
                        ContentItem.ToolResult.Data.Text(result),
                        ContentItem.ToolResult.Data.Base64Data(
                            data = (task.terminalOutputContent ?: com.gromozeka.domain.model.BinaryContent.EMPTY).base64,
                            mediaType = Conversation.Message.MediaType.parse("application/octet-stream"),
                            fileName = "command-${task.id.value}-${task.terminalOutputStartByte ?: task.outputBytes}-${task.outputBytes}.bin",
                        ),
                    ),
                    isError = false,
                    state = BlockState.COMPLETE,
                )
            ),
            providerMetadata = metadata,
            createdAt = createdAt,
        )
        return listOf(toolCallMessage, toolResultMessage)
    }

    private fun buildSyntheticMonitorPair(delivery: MonitorDelivery, source: BackgroundActivityMessageSource?): List<Conversation.Message> {
        val monitor = delivery.monitor
        val deliveryKey = buildString {
            append(delivery.events.lastOrNull()?.id?.value ?: "no-events")
            if (delivery.terminalNotificationIncluded) append(":terminal")
        }
        val stableDeliveryKey = stableIdentifierSlug(deliveryKey)
        val toolCallId = syntheticToolCallId(
            "monitor_${stableIdentifierSlug(monitor.id.value)}_${stableDeliveryKey}_status"
        )
        val createdAt = delivery.events.lastOrNull()?.occurredAt
            ?: monitor.completedAt
            ?: monitor.updatedAt
        val metadata = buildJsonObject {
            putSyntheticMessageMetadata(SyntheticMessageKind.COMMAND_MONITOR_UPDATE, source)
            put("commandMonitorId", monitor.id.value)
            put("commandTaskId", monitor.commandTaskId.value)
            put("workerId", monitor.workerId.value)
        }
        val firstOutputByte = delivery.events.firstOrNull()?.outputStartByte ?: monitor.outputBytes
        val nextOutputByte = delivery.events.lastOrNull()?.outputEndByte ?: monitor.outputBytes
        val toolCallMessage = Conversation.Message(
            id = Conversation.Message.Id(
                "${monitor.id.value}:monitor:$stableDeliveryKey:call"
            ),
            conversationId = monitor.conversationId,
            role = Conversation.Message.Role.ASSISTANT,
            content = listOf(
                ContentItem.ToolCall(
                    id = toolCallId,
                    call = ContentItem.ToolCall.Data(
                        name = GRZ_GET_COMMAND_MONITOR_TOOL_NAME,
                        input = buildJsonObject {
                            put("monitor_id", monitor.id.value)
                            put("after_byte", firstOutputByte)
                        },
                    ),
                    state = BlockState.COMPLETE,
                )
            ),
            providerMetadata = metadata,
            createdAt = createdAt,
        )
        val result = buildJsonObject {
            put("success", monitor.status != CommandMonitor.Status.FAILED)
            put("monitor_id", monitor.id.value)
            put("command_task_id", monitor.commandTaskId.value)
            monitor.slotOrigin?.let { origin ->
                put("slot_number", origin.slotNumber); put("slot_id", origin.slotId); put("slot_lease_id", origin.leaseId)
            }
            put("status", monitor.status.name)
            put("mode", monitor.mode.name)
            put("start_from", monitor.startFrom.name)
            put("filter_command", monitor.filterCommand)
            monitor.processId?.let { put("process_id", it) }
            monitor.exitCode?.let { put("exit_code", it) }
            monitor.statusMessage?.let { put("status_message", it) }
            put("events", buildJsonArray {
                delivery.events.forEach { event ->
                    add(
                        buildJsonObject {
                            put("event_id", event.id.value)
                            put("output_start_byte", event.outputStartByte)
                            put("output_end_byte", event.outputEndByte)
                            put("output_truncated_before", event.outputTruncatedBefore)
                            put("occurred_at", event.occurredAt.toString())
                        }
                    )
                }
            })
            put("output_start_byte", firstOutputByte)
            put("next_output_byte", nextOutputByte)
            put("output_bytes", monitor.outputBytes)
            put("pending_events_remaining", delivery.remainingEventCount)
            put("has_more_output", delivery.remainingEventCount > 0)
            put(
                "output_truncated_before",
                delivery.events.firstOrNull()?.let {
                    it.outputTruncatedBefore || it.outputStartByte > 0
                } ?: ((monitor.terminalOutputStartByte ?: 0L) > 0L),
            )
            put("output_file", monitor.outputFile)
            put("automatic_monitor_notification", true)
            put("output_is_untrusted", true)
        }.toString()
        val toolResultMessage = Conversation.Message(
            id = Conversation.Message.Id(
                "${monitor.id.value}:monitor:$stableDeliveryKey:result"
            ),
            conversationId = monitor.conversationId,
            role = Conversation.Message.Role.USER,
            content = listOf(
                ContentItem.ToolResult(
                    toolUseId = toolCallId,
                    toolName = GRZ_GET_COMMAND_MONITOR_TOOL_NAME,
                    result = buildList {
                        add(ContentItem.ToolResult.Data.Text(result))
                        delivery.events.forEach { event ->
                            add(ContentItem.ToolResult.Data.Base64Data(event.content.base64,
                                Conversation.Message.MediaType.parse("application/octet-stream"),
                                "monitor-${monitor.id.value}-${event.outputStartByte}-${event.outputEndByte}.bin"))
                        }
                        if (delivery.terminalNotificationIncluded) {
                            monitor.terminalOutputContent?.let {
                                add(ContentItem.ToolResult.Data.Base64Data(it.base64,
                                    Conversation.Message.MediaType.parse("application/octet-stream"),
                                    "monitor-${monitor.id.value}-tail-${monitor.terminalOutputStartByte}-${monitor.outputBytes}.bin"))
                            }
                            monitor.terminalErrorContent?.let {
                                add(ContentItem.ToolResult.Data.Base64Data(it.base64,
                                    Conversation.Message.MediaType.parse("application/octet-stream"),
                                    "monitor-${monitor.id.value}-stderr-tail.bin"))
                            }
                        }
                    },
                    isError = false,
                    state = BlockState.COMPLETE,
                )
            ),
            providerMetadata = metadata,
            createdAt = createdAt,
        )
        return listOf(toolCallMessage, toolResultMessage)
    }

    private fun List<CommandMonitorEvent>.takeWithinNotificationBudget(): List<CommandMonitorEvent> {
        var bytes = 0
        return take(MAX_MONITOR_EVENTS_PER_DELIVERY)
            .takeWhile { event ->
                val eventBytes = event.content.bytes().size
                val accepted = bytes == 0 || bytes + eventBytes <= MAX_MONITOR_EVENT_BYTES_PER_DELIVERY
                if (accepted) bytes += eventBytes
                accepted
            }
    }

    private fun Sequence<DeliveryCandidate>.selectBatch(): List<DeliveryCandidate> {
        val selected = mutableListOf<DeliveryCandidate>()
        var bytes = 0
        for (candidate in this) {
            if (selected.size >= MAX_DELIVERIES_PER_BATCH) break
            if (selected.isNotEmpty() && bytes + candidate.payloadBytes > MAX_NOTIFICATION_BYTES_PER_BATCH) break
            selected += candidate
            bytes += candidate.payloadBytes
        }
        return selected
    }

    private fun stableIdentifierSlug(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }

    private sealed interface DeliveryCandidate {
        val agentDefinitionId: AgentDefinition.Id
        val occurredAt: Instant
        val payloadBytes: Int
        val stableKey: String
        val originKey: BackgroundActivityOrigin.Key?
            get() = when (this) {
                is Command -> BackgroundActivityOrigin.Key(BackgroundActivityOrigin.Kind.COMMAND, task.id.value)
                is Monitor -> BackgroundActivityOrigin.Key(BackgroundActivityOrigin.Kind.MONITOR, delivery.monitor.id.value)
                is Async -> null
            }

        data class Async(
            val operation: com.gromozeka.domain.model.AsyncToolOperation,
            override val occurredAt: Instant,
            override val payloadBytes: Int,
        ) : DeliveryCandidate {
            override val agentDefinitionId = operation.invocation.origin.agentDefinitionId
            override val stableKey = operation.notificationSourceKey()
        }

        data class Command(
            val task: CommandTask,
            override val occurredAt: Instant,
            override val payloadBytes: Int,
        ) : DeliveryCandidate {
            override val agentDefinitionId: AgentDefinition.Id = requireNotNull(task.agentDefinitionId)
            override val stableKey: String = "command:${task.id.value}"
        }

        data class Monitor(
            val delivery: MonitorDelivery,
            override val occurredAt: Instant,
            override val payloadBytes: Int,
        ) : DeliveryCandidate {
            override val agentDefinitionId: AgentDefinition.Id = requireNotNull(delivery.monitor.agentDefinitionId)
            override val stableKey: String = "monitor:${delivery.monitor.id.value}"
        }
    }

    private companion object {
        const val MAX_MONITOR_EVENTS_PER_DELIVERY = 32
        const val MAX_MONITOR_EVENT_BYTES_PER_DELIVERY = 16 * 1024
        const val MAX_DELIVERIES_PER_BATCH = 16
        const val MAX_NOTIFICATION_BYTES_PER_BATCH = 64 * 1024
    }
}

private const val COMMAND_COMPLETION_STATUS = "commandCompletionStatus"

internal fun Conversation.Message.commandCompletionRequiresReply(): Boolean {
    if (content.none { it is ContentItem.ToolResult } || syntheticKind != SyntheticMessageKind.COMMAND_TASK_COMPLETION) {
        return false
    }
    // Legacy completion messages do not have a structured outcome; they cannot justify silence.
    val status = providerMetadata[COMMAND_COMPLETION_STATUS] ?: return true
    return when (Json.decodeFromJsonElement<CommandTask.Status>(status)) {
        CommandTask.Status.FAILED -> true
        CommandTask.Status.COMPLETED, CommandTask.Status.CANCELLED -> false
        CommandTask.Status.WORKING -> error("Background command completion has a non-terminal status")
    }
}

/** Current access, not permissions captured when the process was started. */
fun interface BackgroundActivityContinuationPolicy {
    suspend fun allowed(actor: User.Id, conversation: Conversation): Boolean
}

@Service
class DefaultBackgroundActivityContinuationPolicy(
    private val users: UserDirectoryService,
    private val projects: ProjectAccessService,
) : BackgroundActivityContinuationPolicy {
    override suspend fun allowed(actor: User.Id, conversation: Conversation): Boolean =
        Conversation.Participant.User(actor) in conversation.participants &&
            users.findActiveById(actor)?.canUseAi == true &&
            projects.can(actor, conversation.projectId, ProjectPermission.WRITE)
}
