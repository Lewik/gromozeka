package com.gromozeka.client

import com.gromozeka.domain.model.PcmAudioChunk
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.LiveTranscriptionException
import com.gromozeka.remote.protocol.GetRealtimeTranscriptionAvailabilityRequest
import com.gromozeka.remote.protocol.RealtimeTranscriptionAvailabilityResponse
import com.gromozeka.remote.protocol.RealtimeTranscriptionResultMode
import com.gromozeka.remote.protocol.ServerPayload
import com.gromozeka.remote.protocol.StartLiveInterpreterRequest
import com.gromozeka.shared.uuid.uuid7
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface RealtimeTranscriptionClient {
    suspend fun unavailableReason(): SpeechAvailabilityFailure? = null

    suspend fun start(
        languages: List<String>,
        selection: AiRuntimeSelection? = null,
        nativeTranslationLanguage: String? = null,
        sonioxEndpointDetectionEnabled: Boolean = false,
        resultMode: RealtimeTranscriptionResultMode = RealtimeTranscriptionResultMode.SEGMENTS,
        sessionId: String = uuid7(),
    ): RealtimeTranscriptionRemoteSession
}

interface RealtimeTranscriptionRemoteSession {
    val sessionId: String
    val events: Flow<ServerPayload>
    suspend fun sendAudioChunk(chunk: PcmAudioChunk)
    suspend fun stop()
    suspend fun cancel()
    suspend fun close()
}

class RemoteRealtimeTranscriptionService internal constructor(
    private val client: GromozekaWsClient,
) : RealtimeTranscriptionClient {
    override suspend fun unavailableReason(): SpeechAvailabilityFailure? =
        client.requestTyped<GetRealtimeTranscriptionAvailabilityRequest, RealtimeTranscriptionAvailabilityResponse>(
            GetRealtimeTranscriptionAvailabilityRequest
        ).unavailableReason

    override suspend fun start(
        languages: List<String>,
        selection: AiRuntimeSelection?,
        nativeTranslationLanguage: String?,
        sonioxEndpointDetectionEnabled: Boolean,
        resultMode: RealtimeTranscriptionResultMode,
        sessionId: String,
    ): RealtimeTranscriptionRemoteSession {
        val session = try {
            client.startRealtimeTranscription(StartLiveInterpreterRequest(
                sessionId = sessionId,
                languages = languages,
                transcriptionRuntimeSelection = selection,
                nativeTranslationLanguage = nativeTranslationLanguage,
                sonioxEndpointDetectionEnabled = sonioxEndpointDetectionEnabled,
                resultMode = resultMode,
            ))
        } catch (error: RemoteConnectionLostException) {
            throw LiveTranscriptionException("Realtime connection to Gromozeka was lost", retryable = true, cause = error)
        }
        return object : RealtimeTranscriptionRemoteSession {
            private val lifecycleMutex = Mutex()
            private var terminalCommand: TerminalCommand? = null
            private var cancelRequested = false
            private var closed = false
            override val sessionId: String = session.sessionId
            override val events: Flow<ServerPayload> = session.channel.receiveAsFlow().catch { error ->
                if (error is RemoteConnectionLostException) {
                    throw LiveTranscriptionException(
                        "Realtime connection to Gromozeka was lost",
                        retryable = true,
                        cause = error,
                    )
                }
                throw error
            }

            override suspend fun sendAudioChunk(chunk: PcmAudioChunk) =
                client.sendRealtimeTranscriptionAudioChunk(sessionId, chunk)

            override suspend fun stop() = lifecycleMutex.withLock {
                if (closed || cancelRequested || terminalCommand != null) return@withLock
                client.stopRealtimeTranscription(sessionId)
                terminalCommand = TerminalCommand.STOP
            }

            override suspend fun cancel() = lifecycleMutex.withLock {
                if (closed || terminalCommand == TerminalCommand.CANCEL) return@withLock
                cancelRequested = true
                client.cancelRealtimeTranscription(sessionId)
                terminalCommand = TerminalCommand.CANCEL
            }

            override suspend fun close() = lifecycleMutex.withLock {
                if (closed) return@withLock
                try {
                    if (terminalCommand == null || (cancelRequested && terminalCommand != TerminalCommand.CANCEL)) {
                        cancelRequested = true
                        client.cancelRealtimeTranscription(sessionId)
                        terminalCommand = TerminalCommand.CANCEL
                    }
                } finally {
                    client.closeRealtimeTranscriptionSession(sessionId)
                    closed = true
                }
            }
        }
    }
}

private enum class TerminalCommand {
    STOP,
    CANCEL,
}
