package com.gromozeka.infrastructure.ai.openai

import com.gromozeka.domain.model.AppMode
import com.gromozeka.domain.model.SecretRef
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.*
import com.gromozeka.domain.service.AiEmbeddingCache
import com.gromozeka.domain.service.AiEmbeddingRequest
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.infrastructure.ai.runtime.SdkHttpClientPool
import com.gromozeka.infrastructure.ai.runtime.SdkHttpTestServer
import com.gromozeka.infrastructure.ai.runtime.TestAiAdmission
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenAiSdkEmbeddingProviderTest {
    @Test
    fun `uncached embeddings use the selected connection even with a populated cache`() = runBlocking<Unit> {
        SdkHttpTestServer(response(0.1, 0.2)).use { first ->
            SdkHttpTestServer(response(0.3, 0.4)).use { second ->
                SdkHttpClientPool().use { clients ->
                    val cache = RecordingCache()
                    val provider = OpenAiSdkEmbeddingProvider(OpenAiSdkClientFactory(FixtureSettings, clients), cache, TestAiAdmission())
                    val earlier = runtime(AiConnection.OpenAiApi(AiConnection.Id("personal"), "Personal API", enabled = true,
                        baseUrl = first.origin + "/v1", apiKey = fixtureToken))
                    val selected = runtime(AiConnection.OpenAiCompatible(AiConnection.Id("work"), "Work API",
                        baseUrl = second.origin + "/v1", apiKey = fixtureToken))
                    val earlierRequest = AiEmbeddingRequest(AiRuntimeSelection(earlier.modelConfiguration.id), listOf("same quote"))
                    val selectedRequest = AiEmbeddingRequest(AiRuntimeSelection(selected.modelConfiguration.id), listOf("same quote"), useCache = false)

                    assertEquals(listOf(0.1f, 0.2f), provider.embed(earlier, earlierRequest).vectors.single().values)
                    assertEquals(listOf(0.1f, 0.2f), provider.embed(earlier, earlierRequest).vectors.single().values)
                    assertEquals(listOf(0.3f, 0.4f), provider.embed(selected, selectedRequest).vectors.single().values)
                    assertEquals(listOf("/v1/embeddings"), first.requests.map { it.target })
                    assertEquals(listOf("/v1/embeddings"), second.requests.map { it.target })
                    assertEquals(2, cache.reads)
                    assertEquals(1, cache.writes)
                }
            }
        }
    }

    @Test
    fun `only confirmed HTTP input length rejections become a safe token limit error`() = runBlocking<Unit> {
        val replies = listOf(
            """{"error":{"message":"This model's maximum context length is 8192 tokens, however you requested 9000 tokens. private-provider-detail","type":"invalid_request_error","param":null,"code":null}}""",
            """{"error":{"message":"private-provider-detail","type":"invalid_request_error","code":"context_length_exceeded"}}""",
            """{"error":{"message":"Invalid embedding dimensions. private-provider-detail","type":"invalid_request_error","param":"dimensions","code":null}}""",
        )
        SdkHttpTestServer(replies.map { SdkHttpTestServer.Reply(it, 400) }).use { server ->
            SdkHttpClientPool().use { clients ->
                val cache = RecordingCache()
                val provider = OpenAiSdkEmbeddingProvider(OpenAiSdkClientFactory(FixtureSettings, clients), cache, TestAiAdmission())
                val runtime = runtime(AiConnection.OpenAiApi(AiConnection.Id("personal"), "Personal API", enabled = true,
                    baseUrl = server.origin + "/v1", apiKey = fixtureToken))
                val request = AiEmbeddingRequest(AiRuntimeSelection(runtime.modelConfiguration.id), listOf("synthetic quote"), useCache = false)
                for (expectedKind in listOf(AiCallFailure.Kind.INPUT_TOKEN_LIMIT, AiCallFailure.Kind.INPUT_TOKEN_LIMIT, AiCallFailure.Kind.HTTP_ERROR)) {
                    val error = assertFailsWith<AiCallException> { provider.embed(runtime, request) }
                    assertEquals(expectedKind, error.failure.kind)
                    assertEquals(AiCallFailure.Outcome.REJECTED, error.failure.outcome)
                    assertEquals(1, error.failure.attempts)
                    assertNull(error.cause)
                    assertTrue(error.suppressed.isEmpty())
                    assertFalse(error.stackTraceToString().contains("private-provider-detail"))
                }
                assertEquals(List(replies.size) { "/v1/embeddings" }, server.requests.map { it.target })
                assertEquals(0, cache.writes)
            }
        }
    }

    private fun runtime(connection: AiConnection): ResolvedAiRuntime = ResolvedAiRuntime(
        connection,
        AiModelConfiguration(AiModelConfiguration.Id(connection.id.value), connection.id, MODEL, "Embedding model"),
        AiModelSpec(MODEL, connection.kind.provider, setOf(AiModelCapability.EMBEDDINGS),
            AiModelSpec.Limits(embeddings = AiModelSpec.Limits.Embeddings(dimensions = 2))),
    )

    private fun response(x: Double, y: Double): String =
        """{"object":"list","data":[{"object":"embedding","index":0,"embedding":[$x,$y]}],"model":"$MODEL","usage":{"prompt_tokens":3,"total_tokens":3}}"""

    private class RecordingCache : AiEmbeddingCache {
        var reads = 0
            private set
        var writes = 0
            private set
        private var value: FloatArray? = null
        override suspend fun find(text: String, modelId: String, dimensions: Int): FloatArray? {
            reads++
            return value
        }
        override suspend fun store(text: String, modelId: String, dimensions: Int, embedding: FloatArray) {
            writes++
            value = embedding
        }
    }

    private object FixtureSettings : SettingsProvider {
        override val userProfile: UserProfile get() = error("Unexpected profile read")
        override val userDeviceSettings: UserDeviceSettings get() = error("Unexpected device settings read")
        override val mode: AppMode get() = error("Unexpected mode read")
        override val homeDirectory: String get() = error("Unexpected home directory read")
        override fun resolveSecret(secretRef: SecretRef?): String = (secretRef as SecretRef.Inline).value
    }

    private companion object {
        const val MODEL = "embedding-test"
        val fixtureToken = SecretRef.Inline("fixture-token")
    }
    @Test
    fun omitsDimensionsWhenUsingProviderDefault() {
        val params = embeddingCreateParams(
            modelId = "qwen3-embedding-4b",
            inputs = listOf("test"),
            requestedDimensions = null,
        )

        assertTrue(params.dimensions().isEmpty)
    }

    @Test
    fun sendsExplicitRequestedDimensions() {
        val params = embeddingCreateParams(
            modelId = "text-embedding-3-large",
            inputs = listOf("test"),
            requestedDimensions = 1_536,
        )

        assertFalse(params.dimensions().isEmpty)
        assertEquals(1_536L, params.dimensions().get())
    }
}
