package com.gromozeka.client

import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.ThreadVoiceSession
import com.gromozeka.remote.protocol.ErrorResponse
import com.gromozeka.remote.protocol.GetThreadVoiceSessionAvailabilityRequest
import com.gromozeka.remote.protocol.StartThreadVoiceSessionRequest
import com.gromozeka.remote.protocol.ThreadVoiceSessionAvailabilityResponse
import com.gromozeka.remote.protocol.ThreadVoiceSessionEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

interface ThreadVoiceClient {
    suspend fun availability(): ThreadVoiceSessionAvailabilityResponse
    suspend fun start(request: StartThreadVoiceSessionRequest): ThreadVoiceClientSession
    suspend fun cancel(sessionId: ThreadVoiceSession.Id)
}

interface ThreadVoiceClientSession {
    val initialState: ThreadVoiceSession
    val events: Flow<ThreadVoiceSessionEvent>
    suspend fun send(chunk: PcmAudioChunk)
    suspend fun stop()
    suspend fun cancel()
    suspend fun close()
}

/** Client boundary for one server-owned voice session attached to a conversation thread. */
class RemoteThreadVoiceService internal constructor(
    private val client: GromozekaWsClient,
) : ThreadVoiceClient {
    override suspend fun availability(): ThreadVoiceSessionAvailabilityResponse =
        when (val response = client.request(GetThreadVoiceSessionAvailabilityRequest)) {
            is ThreadVoiceSessionAvailabilityResponse -> response
            is ErrorResponse -> error(response.message)
            else -> error("Unexpected thread voice availability response: ${response::class.simpleName}")
        }

    override suspend fun start(request: StartThreadVoiceSessionRequest): ThreadVoiceClientSession {
        val started = client.startThreadVoiceSession(request)
        return RemoteThreadVoiceSession(client, started.session, started.channel.receiveAsFlow())
    }

    override suspend fun cancel(sessionId: ThreadVoiceSession.Id) {
        client.cancelThreadVoiceSession(sessionId)
    }
}

private class RemoteThreadVoiceSession(
    private val client: GromozekaWsClient,
    override val initialState: ThreadVoiceSession,
    override val events: Flow<ThreadVoiceSessionEvent>,
) : ThreadVoiceClientSession {
    override suspend fun send(chunk: PcmAudioChunk) = client.sendThreadVoiceAudioChunk(initialState.id, chunk)

    override suspend fun stop() = client.stopThreadVoiceSession(initialState.id)

    override suspend fun cancel() = client.cancelThreadVoiceSession(initialState.id)

    override suspend fun close() = client.closeThreadVoiceSession(initialState.id)
}
