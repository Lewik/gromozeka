package com.gromozeka.infrastructure.ai

import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiCatalogSnapshot
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiExecutionTarget
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.service.AiConfigurationProvider
import com.gromozeka.domain.service.RealtimeTranscriptionEvent
import com.gromozeka.domain.service.RealtimeTranscriptionSession
import com.gromozeka.domain.service.RealtimeTranscriptionTurnDetection
import com.gromozeka.domain.service.ResolvedAiRuntime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RealtimeTranscriptionRoutingTest {
    private val selection = AiRuntimeSelection(AiModelConfiguration.Id("live-configuration"))

    @Test
    fun `availability rejects disabled and worker-targeted connections before the backend`() {
        val backend = RecordingBackend()

        assertEquals(
            SpeechAvailabilityFailure.Code.CONNECTION_DISABLED,
            provider(runtime(enabled = false), backend).availabilityFailure(selection)?.code,
        )
        assertEquals(
            SpeechAvailabilityFailure.Code.REALTIME_REQUIRES_SERVER,
            provider(runtime(executionTarget = AiExecutionTarget.Worker("worker-1")), backend)
                .availabilityFailure(selection)?.code,
        )
        assertEquals(0, backend.availabilityChecks)
    }

    @Test
    fun `availability preserves the matching backend configuration failure`() {
        val expected = SpeechAvailabilityFailure(SpeechAvailabilityFailure.Code.UNAVAILABLE, diagnostic = "missing credential")
        val backend = RecordingBackend(expected)

        assertEquals(expected, provider(runtime(), backend).availabilityFailure(selection))
        assertEquals(1, backend.availabilityChecks)
    }

    @Test
    fun `available runtime and backend produce no failure`() {
        val backend = RecordingBackend()

        assertNull(provider(runtime(), backend).availabilityFailure(selection))
        assertEquals(1, backend.availabilityChecks)
    }

    @Test
    fun `open forwards Soniox endpoint detection to the selected backend`() = runTest {
        val backend = RecordingBackend()

        provider(runtime(), backend).open(
            userStableId = "user-1",
            selection = selection,
            languages = listOf("he", "en", "ru"),
            sonioxEndpointDetectionEnabled = true,
        )

        assertTrue(backend.lastSonioxEndpointDetectionEnabled)
    }

    private fun provider(runtime: ResolvedAiRuntime, backend: RecordingBackend): RoutingRealtimeTranscriptionProvider {
        val configurations = object : AiConfigurationProvider {
            override val snapshotFlow = MutableStateFlow<AiCatalogSnapshot?>(null)
            override val snapshot: AiCatalogSnapshot get() = error("Not used")

            override fun resolveAiRuntime(selection: AiRuntimeSelection): ResolvedAiRuntime {
                check(selection == this@RealtimeTranscriptionRoutingTest.selection)
                return runtime
            }
        }
        return RoutingRealtimeTranscriptionProvider(configurations, listOf(backend))
    }

    private fun runtime(
        enabled: Boolean = true,
        executionTarget: AiExecutionTarget = AiExecutionTarget.Server,
    ): ResolvedAiRuntime {
        val connection = AiConnection.OpenAiApi(
            id = AiConnection.Id("live-connection"),
            displayName = "Live",
            enabled = enabled,
            executionTarget = executionTarget,
        )
        val configuration = AiModelConfiguration(
            id = selection.modelConfigurationId,
            connectionId = connection.id,
            providerModelId = "gpt-transcribe",
            displayName = "Live",
        )
        return ResolvedAiRuntime(
            connection,
            configuration,
            AiModelSpec(
                id = configuration.providerModelId,
                provider = AiProvider.OPENAI,
                capabilities = setOf(AiModelCapability.REALTIME_TRANSCRIPTION),
            ),
        )
    }

    private class RecordingBackend(
        private val failure: SpeechAvailabilityFailure? = null,
    ) : RealtimeTranscriptionBackend {
        var availabilityChecks = 0
        var lastSonioxEndpointDetectionEnabled = false

        override fun supports(runtime: ResolvedAiRuntime): Boolean = true

        override fun availabilityFailure(runtime: ResolvedAiRuntime): SpeechAvailabilityFailure? {
            availabilityChecks += 1
            return failure
        }

        override suspend fun open(
            userStableId: String,
            runtime: ResolvedAiRuntime,
            languages: List<String>,
            nativeTranslationLanguage: String?,
            sonioxEndpointDetectionEnabled: Boolean,
        ): RealtimeTranscriptionSession {
            lastSonioxEndpointDetectionEnabled = sonioxEndpointDetectionEnabled
            return object : RealtimeTranscriptionSession {
                override val events = emptyFlow<RealtimeTranscriptionEvent>()
                override val turnDetection = RealtimeTranscriptionTurnDetection.PROVIDER
                override suspend fun appendAudio(pcm: ByteArray) = Unit
                override suspend fun commit() = Unit
                override suspend fun finishInput() = Unit
                override suspend fun close(outcome: AiAdmissionOutcome) = Unit
            }
        }
    }
}
