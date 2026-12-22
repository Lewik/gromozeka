package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.service.RealtimeTranscriptionException
import java.util.ArrayDeque

internal const val SONIOX_RECONNECT_AUDIO_BUFFER_MILLIS = 20_000L
internal const val SONIOX_RECONNECT_AUDIO_BUFFER_BYTES =
    16_000 * 2 * SONIOX_RECONNECT_AUDIO_BUFFER_MILLIS.toInt() / 1_000 + SONIOX_MAX_AUDIO_FRAME_BYTES
internal const val SONIOX_MAX_RECONNECT_MESSAGES = 4_096

internal sealed interface SonioxOutboundMessage {
    val retainedAudioBytes: Int

    data class Audio(val data: ByteArray) : SonioxOutboundMessage {
        override val retainedAudioBytes: Int = data.size
    }

    data class Text(val text: String) : SonioxOutboundMessage {
        override val retainedAudioBytes: Int = 0
    }
}

internal data class SonioxNumberedMessage(
    val number: Long,
    val payload: SonioxOutboundMessage,
)

internal data class SonioxPing(
    val id: Long,
    val payload: String,
)

internal data class SonioxReconnectSnapshot(
    val token: String,
    val url: String,
    val lastResponseSequence: Long,
    val deadlineNanos: Long,
)

internal class SonioxReconnectState(
    private val idleTimeoutNanos: Long,
    private val maximumRetainedAudioBytes: Int = SONIOX_RECONNECT_AUDIO_BUFFER_BYTES,
    private val maximumRetainedMessages: Int = SONIOX_MAX_RECONNECT_MESSAGES,
) {
    private var token: String? = null
    private var url: String? = null
    private var lastResponseSequence = 0L
    private var lastServerProofNanos = 0L
    private var streamStarted = false
    private var nextRequestNumber = 1L
    private var nextPingId = 1L
    private var retainedAudioBytes = 0
    private var silentReconnects = 0
    private val unconfirmed = ArrayDeque<SonioxNumberedMessage>()
    private val pings = linkedMapOf<Long, Pair<Long, Long>>()

    init {
        require(idleTimeoutNanos > 0 && maximumRetainedAudioBytes > 0 && maximumRetainedMessages > 0) {
            "Soniox reconnect bounds must be positive"
        }
    }

    fun negotiate(reconnectToken: String, reconnectUrl: String, nowNanos: Long) {
        require(token == null && url == null) { "Soniox reconnect was negotiated more than once" }
        require(reconnectToken.isNotBlank() && reconnectToken.length <= 8_192) {
            "Soniox reconnect token is invalid"
        }
        require(reconnectUrl.isNotBlank() && reconnectUrl.length <= 8_192) {
            "Soniox reconnect URL is invalid"
        }
        token = reconnectToken
        url = reconnectUrl
        heardFromServer(nowNanos)
    }

    fun record(payload: SonioxOutboundMessage): SonioxNumberedMessage {
        check(nextRequestNumber > 0) { "Soniox request sequence overflow" }
        if (unconfirmed.size >= maximumRetainedMessages) {
            throw RealtimeTranscriptionException(
                "Soniox reconnect message buffer exceeded $maximumRetainedMessages entries",
                retryable = true,
            )
        }
        val nextRetainedAudioBytes = retainedAudioBytes + payload.retainedAudioBytes
        if (nextRetainedAudioBytes > maximumRetainedAudioBytes) {
            throw RealtimeTranscriptionException(
                "Soniox reconnect audio buffer exceeded ${SONIOX_RECONNECT_AUDIO_BUFFER_MILLIS / 1_000} seconds",
                retryable = true,
            )
        }
        val message = SonioxNumberedMessage(nextRequestNumber++, payload)
        unconfirmed.addLast(message)
        retainedAudioBytes = nextRetainedAudioBytes
        return message
    }

    fun nextPing(nowNanos: Long): SonioxPing {
        check(nextPingId > 0) { "Soniox ping sequence overflow" }
        val id = nextPingId++
        pings[id] = (nextRequestNumber - 1) to nowNanos
        return SonioxPing(id, "{\"type\":\"ping\",\"id\":$id}")
    }

    fun acceptPong(id: Long?, nowNanos: Long) {
        heardFromServer(nowNanos)
        val checkpoint = id?.let(pings::remove) ?: return
        acknowledge(checkpoint.first)
    }

    fun hasOverduePing(nowNanos: Long, timeoutNanos: Long): Boolean =
        streamStarted && pings.values.any { (_, sentAt) -> nowNanos - sentAt > timeoutNanos }

    fun prepareReconnect(): SonioxReconnectSnapshot {
        val reconnectToken = checkNotNull(token) { "Soniox did not provide a reconnect token" }
        val reconnectUrl = checkNotNull(url) { "Soniox did not provide a reconnect URL" }
        pings.clear()
        return SonioxReconnectSnapshot(
            token = reconnectToken,
            url = reconnectUrl,
            lastResponseSequence = lastResponseSequence,
            deadlineNanos = lastServerProofNanos + idleTimeoutNanos,
        )
    }

    fun acceptReconnected(
        lastRequest: Long,
        reconnectToken: String,
        nowNanos: Long,
    ) {
        require(lastRequest >= 0 && lastRequest < nextRequestNumber) {
            "Soniox reconnect acknowledged an invalid request number"
        }
        require(reconnectToken.isNotBlank() && reconnectToken.length <= 8_192) {
            "Soniox reconnect token is invalid"
        }
        acknowledge(lastRequest)
        token = reconnectToken
        pings.clear()
        lastServerProofNanos = nowNanos
        streamStarted = true
        silentReconnects += 1
    }

    fun unconfirmedMessages(): List<SonioxNumberedMessage> = unconfirmed.toList()

    fun acceptResponseSequence(sequence: Long, nowNanos: Long): Boolean {
        require(sequence > 0) { "Soniox response sequence must be positive" }
        heardFromServer(nowNanos)
        if (sequence <= lastResponseSequence) return false
        if (sequence != lastResponseSequence + 1) {
            throw RealtimeTranscriptionException(
                "Soniox realtime response sequence is not contiguous",
                retryable = true,
            )
        }
        lastResponseSequence = sequence
        return true
    }

    fun heardFromServer(nowNanos: Long) {
        lastServerProofNanos = nowNanos
        streamStarted = true
        silentReconnects = 0
    }

    fun reconnectAttemptSucceededWithoutResponse(): Int = silentReconnects

    fun retainedAudioBytes(): Int = retainedAudioBytes

    private fun acknowledge(lastRequest: Long) {
        while (unconfirmed.firstOrNull()?.number?.let { it <= lastRequest } == true) {
            val removed = unconfirmed.removeFirst()
            retainedAudioBytes -= removed.payload.retainedAudioBytes
        }
        check(retainedAudioBytes >= 0) { "Soniox retained audio accounting became negative" }
    }
}
