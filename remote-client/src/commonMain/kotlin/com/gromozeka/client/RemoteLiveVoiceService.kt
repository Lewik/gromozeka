package com.gromozeka.client

import com.gromozeka.domain.model.Artifact
import com.gromozeka.domain.model.ArtifactUpload
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.service.ConversationRuntimeService
import com.gromozeka.remote.protocol.CaptureLiveScreenDirective
import com.gromozeka.remote.protocol.CloseLiveVoiceRequest
import com.gromozeka.remote.protocol.LiveVoiceStartedResponse
import com.gromozeka.remote.protocol.OperationResultResponse
import com.gromozeka.remote.protocol.StartLiveVoiceRequest
import com.gromozeka.remote.protocol.SubmitLiveScreenRequest
import com.gromozeka.remote.protocol.SubmitLiveVoiceTextRequest
import kotlinx.coroutines.flow.filterIsInstance

class RemoteLiveVoiceService internal constructor(
    private val client: GromozekaWsClient,
    private val runtime: ConversationRuntimeService,
) {
    private val artifacts = RemoteArtifactTransferService(client)
    val screenRequests = client.presentationDirectives.filterIsInstance<CaptureLiveScreenDirective>()

    suspend fun replyWithScreen(request: SubmitLiveScreenRequest) {
        // A late result is discarded by the Server if the tool or the call already ended.
        client.requestTyped<SubmitLiveScreenRequest, OperationResultResponse>(request)
    }

    suspend fun attachScreen(conversationId: Conversation.Id, jpeg: ByteArray): Artifact.Reference =
        artifacts.upload(conversationId, ArtifactUpload("Live screen.jpg", "image/jpeg", jpeg, Artifact.Purpose.USER_SCREENSHOT))
    fun observeOperator(conversationId: Conversation.Id) = runtime.observeConversation(conversationId)

    suspend fun start(request: StartLiveVoiceRequest): LiveVoiceStartedResponse =
        client.requestTyped<StartLiveVoiceRequest, LiveVoiceStartedResponse>(request)

    suspend fun submit(request: SubmitLiveVoiceTextRequest) {
        check(client.requestTyped<SubmitLiveVoiceTextRequest, OperationResultResponse>(request).success) {
            "The Operator conversation did not accept Live input"
        }
    }

    suspend fun close(sessionId: String) {
        check(client.requestTyped<CloseLiveVoiceRequest, OperationResultResponse>(CloseLiveVoiceRequest(sessionId)).success) {
            "Could not release the bound Live call"
        }
    }
}
