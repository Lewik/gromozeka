package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.service.RealtimeTranscriptionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SonioxReconnectStateTest {
    @Test
    fun `pong releases only messages sent before its ping`() {
        val state = state()
        state.negotiate("token-1", "wss://stt-rt.soniox.com/reconnect", 1)
        state.record(SonioxOutboundMessage.Audio(ByteArray(10)))
        state.record(SonioxOutboundMessage.Audio(ByteArray(20)))
        val ping = state.nextPing(2)
        state.record(SonioxOutboundMessage.Audio(ByteArray(30)))

        state.acceptPong(ping.id, 3)

        assertEquals(30, state.retainedAudioBytes())
        assertEquals(listOf(3L), state.unconfirmedMessages().map(SonioxNumberedMessage::number))
    }

    @Test
    fun `reconnect acknowledgement drops received prefix and keeps the original order`() {
        val state = state()
        state.negotiate("token-1", "wss://stt-rt.soniox.com/reconnect", 1)
        state.record(SonioxOutboundMessage.Audio(byteArrayOf(1)))
        state.record(SonioxOutboundMessage.Audio(byteArrayOf(2)))
        state.record(SonioxOutboundMessage.Text(""))

        state.acceptReconnected(lastRequest = 1, reconnectToken = "token-2", nowNanos = 2)

        assertEquals(listOf(2L, 3L), state.unconfirmedMessages().map(SonioxNumberedMessage::number))
        assertEquals("token-2", state.prepareReconnect().token)
    }

    @Test
    fun `response replay is ignored but a sequence gap fails explicitly`() {
        val state = state()
        state.negotiate("token", "wss://stt-rt.soniox.com/reconnect", 1)

        assertTrue(state.acceptResponseSequence(1, 2))
        assertFalse(state.acceptResponseSequence(1, 3))
        assertFailsWith<RealtimeTranscriptionException> { state.acceptResponseSequence(3, 4) }
    }

    @Test
    fun `retained audio is bounded by duration based capacity`() {
        val state = SonioxReconnectState(idleTimeoutNanos = 1_000, maximumRetainedAudioBytes = 4)
        state.negotiate("token", "wss://stt-rt.soniox.com/reconnect", 1)
        state.record(SonioxOutboundMessage.Audio(ByteArray(4)))

        val error = assertFailsWith<RealtimeTranscriptionException> {
            state.record(SonioxOutboundMessage.Audio(ByteArray(2)))
        }

        assertTrue(error.retryable)
        assertEquals(4, state.retainedAudioBytes())
        assertEquals(listOf(1L), state.unconfirmedMessages().map(SonioxNumberedMessage::number))
    }

    @Test
    fun `tiny messages cannot bypass the reconnect journal bound`() {
        val state = SonioxReconnectState(
            idleTimeoutNanos = 1_000,
            maximumRetainedAudioBytes = 100,
            maximumRetainedMessages = 2,
        )
        state.negotiate("token", "wss://stt-rt.soniox.com/reconnect", 1)
        state.record(SonioxOutboundMessage.Audio(ByteArray(2)))
        state.record(SonioxOutboundMessage.Audio(ByteArray(2)))

        assertFailsWith<RealtimeTranscriptionException> {
            state.record(SonioxOutboundMessage.Audio(ByteArray(2)))
        }
        assertEquals(listOf(1L, 2L), state.unconfirmedMessages().map(SonioxNumberedMessage::number))
    }

    @Test
    fun `server cannot acknowledge a request number the client never created`() {
        val state = state()
        state.negotiate("token", "wss://stt-rt.soniox.com/reconnect", 1)
        state.record(SonioxOutboundMessage.Audio(ByteArray(2)))

        assertFailsWith<IllegalArgumentException> {
            state.acceptReconnected(lastRequest = 2, reconnectToken = "next", nowNanos = 2)
        }
    }

    private fun state() = SonioxReconnectState(idleTimeoutNanos = 20_000_000_000L)
}
