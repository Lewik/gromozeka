package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.service.LiveVoiceConnection
import com.gromozeka.domain.service.LiveVoiceProvider
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.infrastructure.ai.runtime.SdkHttpClientPool
import com.gromozeka.infrastructure.ai.runtime.SdkHttpSupport
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.springframework.stereotype.Component

@Component
class OpenAiLiveVoiceProvider(
    private val clients: OpenAiSdkClientFactory,
    private val httpClients: SdkHttpClientPool,
) : LiveVoiceProvider {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun open(
        runtime: ResolvedAiRuntime,
        instructions: String,
        voice: String,
        offerSdp: String,
    ): LiveVoiceConnection = runInterruptible(Dispatchers.IO) {
        val connection = runtime.connection
        val baseUrl = clients.resolveBaseUrl(connection)
        val settings = SdkHttpSupport.settings(connection)
        val payload = buildJsonObject {
            putJsonObject("session") {
                put("model", runtime.modelConfiguration.providerModelId)
                put("instructions", instructions)
                put("store", false)
                putJsonObject("audio") { putJsonObject("output") { put("voice", voice) } }
                putJsonObject("delegation") {
                    put("type", "client")
                    put("acknowledgement_delay_ms", 800)
                }
            }
            putJsonObject("transport") {
                put("type", "webrtc")
                put("sdp", offerSdp)
            }
        }
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/live/sessions")
            .apply { SdkHttpSupport.headers(settings).forEach { (name, value) -> header(name, value) } }
            .header("Authorization", "Bearer ${clients.resolveApiKey(connection)}")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35)
        httpClients.openTransport(connection, baseUrl, deadline, settings).use { transport ->
            transport.execute(request) {}.get().use { response ->
                check(response.response.code == 201) { "OpenAI Live could not start the call (HTTP ${response.response.code})" }
                val bytes = response.body.readNBytes(MAX_RESPONSE_BYTES + 1)
                check(bytes.size <= MAX_RESPONSE_BYTES) { "The Live SDP response is too large" }
                val result = json.decodeFromString<Answer>(bytes.decodeToString())
                check(result.session.id.isNotBlank() && result.transport.type == "webrtc" && result.transport.sdp.startsWith("v=0")) {
                    "OpenAI Live returned an invalid WebRTC answer"
                }
                LiveVoiceConnection(result.session.id, result.transport.sdp)
            }
        }
    }

    @Serializable
    private data class Answer(val session: Session, val transport: Transport) {
        @Serializable data class Session(val id: String)
        @Serializable data class Transport(val type: String, val sdp: String)
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 256 * 1024
    }
}
