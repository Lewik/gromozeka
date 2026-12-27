package com.gromozeka.presentation.services

import com.gromozeka.client.RemoteLiveVoiceService
import com.gromozeka.domain.model.Artifact
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults
import com.gromozeka.domain.service.ConversationHistoryMutationKind
import com.gromozeka.domain.service.ConversationRuntimeCompletion
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.domain.service.ConversationRuntimeTurnId
import com.gromozeka.remote.protocol.LiveVoiceTextKind
import com.gromozeka.remote.protocol.StartLiveVoiceRequest
import com.gromozeka.remote.protocol.SubmitLiveScreenRequest
import com.gromozeka.remote.protocol.SubmitLiveVoiceTextRequest
import com.gromozeka.shared.uuid.uuid7
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.time.TimeSource

interface LiveVoiceMedia {
    val events: Flow<String>
    suspend fun createOffer(): String
    suspend fun acceptAnswer(sdp: String)
    fun send(event: String)
    suspend fun shareScreen()
    suspend fun stopScreen()
    suspend fun screenJpegBase64(): String?
    fun close()
}

internal class LiveVoiceController(
    private val service: RemoteLiveVoiceService,
    private val createMedia: () -> LiveVoiceMedia,
    private val scope: CoroutineScope,
) {
    enum class Phase { STARTING, CONNECTED, STOPPING }
    data class State(
        val conversationId: Conversation.Id? = null,
        val phase: Phase? = null,
        val error: String? = null,
        val screenShared: Boolean = false,
        val screenChanging: Boolean = false,
    )
    private class Call(val conversationId: Conversation.Id, val voice: String) {
        val ready = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        var job: Job? = null
        var media: LiveVoiceMedia? = null
        var openingOnServer = false
    }

    private val log = KLoggers.logger(this)
    private val mutable = MutableStateFlow(State())
    val state = mutable.asStateFlow()
    private var active: Call? = null

    fun start(conversationId: Conversation.Id, voice: String) {
        check(active == null) { "Stop the current Live call first" }
        val call = Call(conversationId, voice)
        active = call
        mutable.value = State(conversationId, Phase.STARTING)
        call.job = scope.launch(start = CoroutineStart.UNDISPATCHED) { runCall(call) }
    }

    fun stop() {
        val call = active ?: return
        val wasConnected = mutable.value.phase == Phase.CONNECTED
        if (mutable.value.phase == Phase.STOPPING) return
        mutable.value = mutable.value.copy(phase = Phase.STOPPING)
        call.stop.complete(Unit)
        if (!wasConnected) {
            if (!call.openingOnServer) call.job?.cancel()
        }
    }

    fun toggleScreen() {
        val call = active ?: return
        val current = mutable.value
        val media = call.media ?: return
        if (current.phase != Phase.CONNECTED || current.screenChanging) return
        mutable.value = current.copy(error = null, screenChanging = true)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (current.screenShared) media.stopScreen() else media.shareScreen()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (active === call) mutable.value = mutable.value.copy(error = error.message ?: "Screen sharing failed")
            } finally {
                if (active === call) mutable.value = mutable.value.copy(screenChanging = false)
            }
        }
    }

    fun shutdown() { active?.job?.cancel() }

    private suspend fun runCall(call: Call) {
        var sessionId: String? = null
        var media: LiveVoiceMedia? = null
        var failure: String? = null
        try {
            val connection = createMedia().also { media = it; call.media = it }
            val offer = connection.createOffer()
            if (call.stop.isCompleted) return
            call.openingOnServer = true
            val started = service.start(StartLiveVoiceRequest(call.conversationId, call.voice, offer))
            sessionId = started.sessionId
            if (call.stop.isCompleted) return
            connection.acceptAnswer(started.answerSdp)
            if (call.stop.isCompleted) return
            exchange(call, connection, started.sessionId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: "Live call failed"
            log.warn { "LIVE_VOICE call failed: ${error::class.simpleName}" }
        } finally {
            media?.close()
            sessionId?.let { id ->
                withContext(NonCancellable) {
                    try { withTimeout(3_000) { service.close(id) } }
                    catch (error: Exception) {
                        log.warn { "LIVE_VOICE could not release call: ${error::class.simpleName}" }
                        if (failure == null) failure = "Could not release the Live call on the server"
                    }
                }
            }
            active = null
            mutable.value = State(error = failure)
        }
    }

    private suspend fun exchange(call: Call, media: LiveVoiceMedia, sessionId: String) = coroutineScope {
        val transcript = LiveVoiceTranscript()
        var connected = false
        val operatorFeedback = LiveOperatorFeedback(call.conversationId)
        val operatorSubscribed = CompletableDeferred<Unit>()
        var compactionStatus: String? = null
        val transcriptFlushes = mutableMapOf<LiveVoiceTextKind, Job>()
        val delegations = mutableSetOf<String>()
        var lastDelegation: Job? = null
        var lastCallerFragment = TimeSource.Monotonic.markNow()
        suspend fun post(kind: LiveVoiceTextKind, text: String, id: String = uuid7(), screen: Artifact.Reference? = null): Conversation.Message.Id {
            val submission = SubmitLiveVoiceTextRequest(sessionId, id, kind, text, screen)
            if (kind == LiveVoiceTextKind.DELEGATION) operatorFeedback.registerDelegation(submission.messageId, id)
            service.submit(submission)
            return submission.messageId
        }
        suspend fun captureScreen(): String? = try {
            media.screenJpegBase64()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log.warn { "LIVE_VOICE screen capture failed: ${error::class.simpleName}" }
            mutable.value = mutable.value.copy(error = error.message ?: "Could not read the shared screen")
            null
        }
        val screenshots = launch(start = CoroutineStart.UNDISPATCHED) {
            service.screenRequests.collect { request ->
                if (request.sessionId == sessionId) {
                    service.replyWithScreen(SubmitLiveScreenRequest(sessionId, request.captureId, captureScreen()))
                }
            }
        }
        suspend fun postTranscript(utterance: LiveVoiceTranscript.Utterance?) {
            if (utterance != null) post(utterance.kind, utterance.text)
        }
        fun appendQuietly(content: String, delegation: String?) {
            media.send(buildJsonObject {
                put("type", "session.thinking.append")
                put("event_id", uuid7())
                put("delegation_id", delegation)
                put("content", content)
            }.toString())
        }
        fun thinking(text: String, delegation: String? = null) {
            val parts = text.liveContextParts()
            parts.forEachIndexed { index, part ->
                appendQuietly(if (parts.size == 1) part else "Часть ${index + 1}/${parts.size}:\n$part", delegation)
            }
        }
        val runtime = launch {
            service.observeOperator(call.conversationId).collect { event ->
                when (event) {
                    is ConversationRuntimeEvent.ReplayCompleted -> operatorSubscribed.complete(Unit)
                    is ConversationRuntimeEvent.SnapshotUpdated -> if (connected && operatorSubscribed.isCompleted) {
                        val status = event.snapshot.proactiveCompaction?.status?.name
                        if (status != compactionStatus) {
                            compactionStatus = status
                            when (status) {
                                "RUNNING" -> thinking("Оператор готовит компакт контекста в фоне. Это не означает, что ответ ждёт его.")
                                "FAILED" -> thinking("Фоновый компакт Оператора не удался.")
                            }
                        }
                    }
                    is ConversationRuntimeEvent.CompactionWaitChanged -> if (connected && operatorSubscribed.isCompleted) {
                        thinking(if (event.waiting) "Ответ Оператора ждёт завершения компакта контекста."
                        else "Ответ Оператора больше не ждёт компакт контекста.")
                    }
                    is ConversationRuntimeEvent.HistoryChanged -> if (connected && operatorSubscribed.isCompleted &&
                        event.kind == ConversationHistoryMutationKind.COMPACT
                    ) thinking("Оператор применил компакт контекста.")
                    is ConversationRuntimeEvent.MessageEmitted,
                    is ConversationRuntimeEvent.AgentResponseCompleted,
                    is ConversationRuntimeEvent.AgentTurnFailed ->
                        if (connected && operatorSubscribed.isCompleted) {
                            operatorFeedback.onEvent(event)?.let { update ->
                                if (update.delegationIds.isEmpty()) thinking(update.text)
                                else update.delegationIds.forEach { thinking(update.text, it) }
                            }
                        }
                    else -> Unit
                }
            }
        }
        val startup = launch {
            check(withTimeoutOrNull(20_000) { call.ready.await(); true } == true) { "Live did not confirm startup" }
        }
        val stopper = launch {
            call.stop.await()
            call.ready.await()
            media.send(buildJsonObject { put("type", "session.close"); put("event_id", uuid7()) }.toString())
            check(withTimeoutOrNull(8_000) { call.closed.await(); true } == true) { "Live did not confirm that the call ended" }
        }
        try {
            media.events.first { raw ->
                val event = Json.parseToJsonElement(raw).jsonObject
                when (event.getValue("type").jsonPrimitive.content) {
                    "session.started" -> {
                        val session = event.getValue("session").jsonObject
                        check(session.getValue("id").jsonPrimitive.content == sessionId) { "Unexpected Live session" }
                        check(session["delegation"]?.jsonObject?.get("type")?.jsonPrimitive?.content == "client") {
                            "Live did not confirm client delegation"
                        }
                        check(session["audio"]?.jsonObject?.get("output")?.jsonObject?.get("voice")?.jsonPrimitive?.content == call.voice) {
                            "Live did not confirm the selected voice"
                        }
                        connected = true
                        if (!call.stop.isCompleted) mutable.value = State(call.conversationId, Phase.CONNECTED)
                        call.ready.complete(Unit)
                    }
                    "client.screen_changed" -> {
                        val sharing = event.getValue("sharing").jsonPrimitive.boolean
                        mutable.value = mutable.value.copy(screenShared = sharing)
                        media.send(buildJsonObject {
                            put("type", "session.instructions.append")
                            put("event_id", uuid7()); put("delegation_id", null as String?)
                            put("content", if (sharing) "Screen sharing is on. Use the video to observe layout or movement. For exact reading, delegate to Operator. Do not announce this update."
                            else "Screen sharing is off. Previous frames are history. Do not claim to see the current screen or announce this update.")
                        }.toString())
                    }
                    "session.input_transcript.delta", "session.output_transcript.delta" -> if (event["client_event_id"]?.jsonPrimitive?.contentOrNull == null) {
                        val kind = if (event.getValue("type").jsonPrimitive.content == "session.input_transcript.delta")
                            LiveVoiceTextKind.CALLER_TRANSCRIPT else LiveVoiceTextKind.LIVE_TRANSCRIPT
                        val delta = event.getValue("delta").jsonPrimitive.content
                        if (kind == LiveVoiceTextKind.CALLER_TRANSCRIPT && delta.isNotBlank()) lastCallerFragment = TimeSource.Monotonic.markNow()
                        val complete = transcript.append(kind, delta,
                            event["start_ms"]?.jsonPrimitive?.longOrNull, event["end_ms"]?.jsonPrimitive?.longOrNull)
                        transcriptFlushes.remove(kind)?.cancel()
                        postTranscript(complete)
                        transcriptFlushes[kind] = launch {
                            delay(1_250)
                            transcriptFlushes.remove(kind)
                            postTranscript(transcript.flush(kind))
                        }
                    }
                    "session.delegation.created" -> {
                        val delegation = event.getValue("delegation").jsonObject
                        check(delegation.getValue("target").jsonPrimitive.content == "client") { "Unexpected Live delegation mode" }
                        val id = delegation.getValue("id").jsonPrimitive.content
                        val offsetMs = requireNotNull(event["offset_ms"]?.jsonPrimitive?.longOrNull) { "Missing Live delegation offset" }
                        if (delegations.add(id)) {
                            appendQuietly("", id)
                            val previous = lastDelegation
                            val requestedAt = TimeSource.Monotonic.markNow()
                            val sharing = mutable.value.screenShared
                            val capture = if (sharing) async(start = CoroutineStart.UNDISPATCHED) { captureScreen() } else null
                            lastDelegation = launch {
                                // Live may announce a delegation before the last timed transcript fragment reaches us.
                                delay(300)
                                while (lastCallerFragment.elapsedNow().inWholeMilliseconds < 300 &&
                                    requestedAt.elapsedNow().inWholeMilliseconds < 1_200
                                ) delay(50)
                                previous?.join()
                                if (call.stop.isCompleted) return@launch
                                val utterance = transcript.takeCallerForDelegation(offsetMs)
                                if (utterance == null) {
                                    thinking("Нет новой расшифровки для отдельного поручения. Если нужно, попроси уточнить.", id)
                                } else {
                                    withTimeout(10_000) { operatorSubscribed.await() }
                                    val frame = capture?.await()
                                    val screen = if (frame == null) null else try {
                                        service.attachScreen(call.conversationId, Base64.decode(frame))
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        mutable.value = mutable.value.copy(error = error.message ?: "Could not attach the Live screen")
                                        null
                                    }
                                    if (call.stop.isCompleted) return@launch
                                    val messageId = post(LiveVoiceTextKind.DELEGATION, utterance, id, screen)
                                    if (operatorFeedback.awaitsDelivery(messageId)) {
                                        thinking(if (sharing && screen == null) "Поручение принято без снимка: свежий кадр недоступен."
                                        else "Поручение принято в очередь Оператора.", id)
                                    }
                                }
                            }
                        }
                    }
                    "session.usage.updated" -> log.info { "LIVE_VOICE usage session=$sessionId usage=${event["usage"]}" }
                    "session.closed" -> {
                        log.info { "LIVE_VOICE final usage session=$sessionId usage=${event["usage"]}" }
                        transcriptFlushes.values.forEach { it.cancel() }
                        transcript.flushRemaining().forEach { postTranscript(it) }
                        call.closed.complete(Unit)
                        return@first true
                    }
                    "error" -> error(event["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull ?: "Live reported an error")
                }
                false
            }
        } finally {
            transcriptFlushes.values.forEach { it.cancel() }
            runtime.cancel()
            screenshots.cancel()
            startup.cancel()
            stopper.cancel()
        }
    }
}

internal class LiveVoiceTranscript {
    data class Utterance(val kind: LiveVoiceTextKind, val text: String, val startMs: Long?)

    private val caller = PendingSpeech()
    private val voice = PendingSpeech()
    private var callerForDelegation: SpeechFragment? = null

    fun takeCallerForDelegation(offsetMs: Long): String? {
        if (caller.startMs?.let { it <= offsetMs } != false) flush(LiveVoiceTextKind.CALLER_TRANSCRIPT)
        val utterance = callerForDelegation?.takeIf { it.startMs?.let { start -> start <= offsetMs } != false } ?: return null
        callerForDelegation = null
        return utterance.text.trim()
    }

    fun append(kind: LiveVoiceTextKind, delta: String, startMs: Long?, endMs: Long?): Utterance? {
        if (delta.isEmpty()) return null
        val pending = pendingSpeech(kind)
        val utterance = if (pauseMs(pending.endMs, startMs)?.let { it > MAX_UTTERANCE_GAP_MS } == true) flush(kind) else null
        pending.append(delta, startMs, endMs)
        return utterance
    }

    fun flush(kind: LiveVoiceTextKind): Utterance? {
        val fragment = pendingSpeech(kind).drain() ?: return null
        if (kind == LiveVoiceTextKind.CALLER_TRANSCRIPT) rememberCaller(fragment)
        val text = fragment.text.trim()
        return if (text.isBlank()) null else Utterance(kind, text, fragment.startMs)
    }

    fun flushRemaining(): List<Utterance> =
        listOfNotNull(flush(LiveVoiceTextKind.CALLER_TRANSCRIPT), flush(LiveVoiceTextKind.LIVE_TRANSCRIPT)).sortedBy { it.startMs }

    private fun rememberCaller(fragment: SpeechFragment) {
        // A timer may have saved the first part to history before an adjacent fragment arrived.
        val previous = callerForDelegation
        val adjacent = pauseMs(previous?.endMs, fragment.startMs)?.let { it <= MAX_UTTERANCE_GAP_MS } == true
        val utterance = if (previous != null && adjacent) {
            SpeechFragment(previous.text + fragment.text, previous.startMs, fragment.endMs)
        } else fragment
        if (utterance.text.isNotBlank()) callerForDelegation = utterance
    }

    private fun pendingSpeech(kind: LiveVoiceTextKind): PendingSpeech = when (kind) {
        LiveVoiceTextKind.CALLER_TRANSCRIPT -> caller
        LiveVoiceTextKind.LIVE_TRANSCRIPT -> voice
        LiveVoiceTextKind.DELEGATION -> error("A delegation is not transcript input")
    }

    private data class SpeechFragment(val text: String, val startMs: Long?, val endMs: Long?)

    private class PendingSpeech {
        private val text = StringBuilder()
        var startMs: Long? = null
            private set
        var endMs: Long? = null
            private set

        fun append(delta: String, startMs: Long?, endMs: Long?) {
            if (this.startMs == null) this.startMs = startMs
            this.endMs = endMs
            text.append(delta)
        }

        fun drain(): SpeechFragment? {
            if (text.isEmpty()) return null
            val fragment = SpeechFragment(text.toString(), startMs, endMs)
            text.clear()
            startMs = null
            endMs = null
            return fragment
        }
    }

    private companion object {
        const val MAX_UTTERANCE_GAP_MS = 900L

        fun pauseMs(previousEnd: Long?, nextStart: Long?): Long? =
            if (previousEnd != null && nextStart != null) nextStart - previousEnd else null
    }
}

internal class LiveOperatorFeedback(private val conversationId: Conversation.Id) {
    data class Update(val text: String, val delegationIds: List<String>)

    private data class Delegation(val id: String, var appliedTurnId: ConversationRuntimeTurnId? = null)

    private val delegations = mutableMapOf<Conversation.Message.Id, Delegation>()
    private val sent = mutableMapOf<Conversation.Message.Id, String>()

    fun registerDelegation(messageId: Conversation.Message.Id, delegationId: String) {
        check(messageId !in delegations) { "Live delegation has already been registered" }
        delegations[messageId] = Delegation(delegationId)
    }

    fun awaitsDelivery(messageId: Conversation.Message.Id): Boolean =
        delegations[messageId]?.let { it.appliedTurnId == null } == true

    fun onEvent(event: ConversationRuntimeEvent): Update? {
        if (event.conversationId != conversationId) return null
        return when (event) {
            is ConversationRuntimeEvent.MessageEmitted -> onMessage(event)
            is ConversationRuntimeEvent.AgentResponseCompleted -> {
                delegations.entries.removeAll { it.value.appliedTurnId == event.turnId }
                null
            }
            is ConversationRuntimeEvent.AgentTurnFailed -> onFailure(event)
            else -> null
        }
    }

    private fun onMessage(event: ConversationRuntimeEvent.MessageEmitted): Update? {
        delegations[event.message.id]?.let { delegation ->
            if (event.turnId != null) delegation.appliedTurnId = event.turnId
            return null
        }
        val text = newOperatorText(event.message) ?: return null
        val targets = event.turnId?.let { turnId ->
            delegations.values.filter { it.appliedTurnId == turnId }.map { it.id }
        }.orEmpty()
        return Update(text, targets)
    }

    private fun onFailure(event: ConversationRuntimeEvent.AgentTurnFailed): Update? {
        val affected = delegations.filter { (messageId, delegation) ->
            delegation.appliedTurnId?.let { it == event.turnId } ?: (messageId.value == event.taskId.value)
        }
        if (affected.isEmpty()) return null
        affected.keys.forEach { delegations.remove(it) }
        val text = when (event.reason) {
            ConversationRuntimeCompletion.Reason.MODEL_ERROR -> "Запрос к модели Оператора завершился ошибкой."
            ConversationRuntimeCompletion.Reason.MODEL_RESPONSE_INCOMPLETE -> "Модель Оператора не вернула полный ответ."
            ConversationRuntimeCompletion.Reason.MODEL_REFUSED -> "Модель Оператора отказалась выполнять запрос."
            ConversationRuntimeCompletion.Reason.DELIVERY_FAILED -> "Оператору не удалось запустить шаг работы."
            ConversationRuntimeCompletion.Reason.EXECUTION_OUTCOME_UNKNOWN -> "Исход шага Оператора неизвестен. Не считай действие выполненным и не повторяй его без проверки."
            else -> "Оператор не смог завершить ход."
        }
        return Update(text, affected.values.map { it.id })
    }

    private fun newOperatorText(message: Conversation.Message): String? {
        if ((message.author as? Conversation.Message.Author.Agent)?.agentDefinitionId != RuntimeCatalogTemplateDefaults.operatorAgentId) return null
        val text = message.content.filterIsInstance<Conversation.Message.ContentItem.AssistantMessage>()
            .map { it.structured.fullText }.filter(String::isNotBlank).joinToString("\n")
        if (text.isBlank()) return null
        val previous = sent.put(message.id, text) ?: return "Оператор написал:\n$text"
        if (text == previous) return null
        if (!text.startsWith(previous)) return "Оператор обновил своё сообщение:\n$text"
        return "Оператор продолжил:\n${text.substring(previous.length)}"
    }
}

internal fun String.liveContextParts(): List<String> {
    if (isBlank()) return emptyList()
    val bytes = encodeToByteArray()
    return buildList {
        var start = 0
        while (start < bytes.size) {
            var end = minOf(start + 400, bytes.size)
            while (end < bytes.size && (bytes[end].toInt() and 0xc0) == 0x80) end--
            add(bytes.decodeToString(start, end))
            start = end
        }
    }
}
