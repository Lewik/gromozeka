package com.gromozeka.domain.model.ai

import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.SecretRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AiCatalogTest {
    @Test
    fun checksPurposeSupportFromModelSpecCapabilities() {
        val catalog = testCatalog()
        val chatModel = catalog.modelConfigurations.first { it.id == CHAT_CONFIGURATION_ID }
        val speechModel = catalog.modelConfigurations.first { it.id == SPEECH_CONFIGURATION_ID }
        val embeddingModel = catalog.modelConfigurations.first { it.id == EMBEDDING_CONFIGURATION_ID }

        assertTrue(catalog.supportsPurpose(chatModel, AiRuntimeAssignment.Purpose.DEFAULT_CHAT))
        assertFalse(catalog.supportsPurpose(speechModel, AiRuntimeAssignment.Purpose.DEFAULT_CHAT))
        assertTrue(catalog.supportsPurpose(speechModel, AiRuntimeAssignment.Purpose.SPEECH_TO_TEXT))
        assertTrue(catalog.supportsPurpose(embeddingModel, AiRuntimeAssignment.Purpose.MEMORY_EMBEDDINGS))
        assertFalse(catalog.supportsPurpose(chatModel, AiRuntimeAssignment.Purpose.MEMORY_EMBEDDINGS))
    }

    @Test
    fun runtimeEnvironmentCanEnableAStoredDisabledConnection() {
        val catalog = testCatalog(connectionEnabled = false)
        val chatModel = catalog.modelConfigurations.first { it.id == CHAT_CONFIGURATION_ID }
        val snapshot = AiCatalogSnapshot(
            catalog = catalog,
            revision = 2,
            runtimeEnabledConnectionIds = setOf(CONNECTION_ID),
        )

        assertFalse(catalog.supportsPurpose(chatModel, AiRuntimeAssignment.Purpose.DEFAULT_CHAT))
        assertTrue(snapshot.supportsPurpose(chatModel, AiRuntimeAssignment.Purpose.DEFAULT_CHAT))
        assertFalse(catalog.connections.single().enabled)
    }

    @Test
    fun unavailableRuntimeSelectionIsResolvedWithoutThrowing() {
        val catalog = testCatalog(connectionEnabled = false)
        val selection = AiRuntimeSelection(CHAT_CONFIGURATION_ID)
        val unavailableSnapshot = AiCatalogSnapshot(catalog = catalog, revision = 1)
        val runtimeEnabledSnapshot = unavailableSnapshot.copy(
            runtimeEnabledConnectionIds = setOf(CONNECTION_ID),
        )

        assertNull(unavailableSnapshot.resolveRuntimeIfAvailable(selection))
        assertEquals(selection, runtimeEnabledSnapshot.availableRuntimeSelectionFor(AiRuntimeAssignment.Purpose.DEFAULT_CHAT))
        assertEquals(
            CHAT_CONFIGURATION_ID,
            runtimeEnabledSnapshot.resolveRuntimeIfAvailable(selection)?.modelConfiguration?.id,
        )
    }

    @Test
    fun resolvedRuntimeCarriesTheExactCatalogModelSpec() {
        val catalog = testCatalog()
        val runtime = catalog.resolveRuntime(AiRuntimeSelection(CHAT_CONFIGURATION_ID))

        assertEquals(catalog.modelSpecFor(runtime.modelConfiguration), runtime.modelSpec)
    }

    @Test
    fun rejectsAssignmentToModelWithoutRequiredCapability() {
        val catalog = testCatalog()

        assertFailsWith<IllegalArgumentException> {
            catalog.copy(
                runtimeAssignments = catalog.runtimeAssignments.map { assignment ->
                    if (assignment.purpose == AiRuntimeAssignment.Purpose.DEFAULT_CHAT) {
                        assignment.copy(selection = AiRuntimeSelection(SPEECH_CONFIGURATION_ID))
                    } else {
                        assignment
                    }
                },
            )
        }
    }

    @Test
    fun resolvesOptionalMemoryStageAssignmentThroughFallbackPurpose() {
        val catalog = testCatalog()
        val writeSelection = catalog.runtimeSelectionFor(AiRuntimeAssignment.Purpose.MEMORY_WRITE)

        assertEquals(
            writeSelection,
            catalog.runtimeSelectionFor(AiRuntimeAssignment.Purpose.MEMORY_WRITE_ROUTER),
        )
        assertEquals(
            writeSelection,
            catalog.runtimeSelectionFor(AiRuntimeAssignment.Purpose.MEMORY_WRITE_CLAIM_EXTRACTOR),
        )
    }

    @Test
    fun acceptsExplicitOptionalMemoryStageAssignment() {
        val catalog = testCatalog()
        val stageSelection = AiRuntimeSelection(CHAT_CONFIGURATION_ID)
        val updated = catalog.copy(
            runtimeAssignments = catalog.runtimeAssignments +
                AiRuntimeAssignment(AiRuntimeAssignment.Purpose.MEMORY_WRITE_ROUTER, stageSelection),
        )

        assertEquals(
            stageSelection,
            updated.runtimeSelectionFor(AiRuntimeAssignment.Purpose.MEMORY_WRITE_ROUTER),
        )
    }

    @Test
    fun unavailableOptionalStageAssignmentFallsBackToAvailableParent() {
        val catalog = testCatalog()
        val disabledConnection = AiConnection.OpenAiApi(
            id = AiConnection.Id("disabled-openai"),
            displayName = "Disabled OpenAI",
            enabled = false,
        )
        val disabledConfiguration = configuration(
            id = AiModelConfiguration.Id("disabled-chat"),
            providerModelId = "chat",
        ).copy(connectionId = disabledConnection.id)
        val stagePurpose = AiRuntimeAssignment.Purpose.MEMORY_WRITE_ROUTER
        val updated = catalog.copy(
            connections = catalog.connections + disabledConnection,
            modelConfigurations = catalog.modelConfigurations + disabledConfiguration,
            runtimeAssignments = catalog.runtimeAssignments + AiRuntimeAssignment(
                purpose = stagePurpose,
                selection = AiRuntimeSelection(disabledConfiguration.id),
            ),
        )
        val snapshot = AiCatalogSnapshot(updated, revision = 1)

        assertEquals(
            AiRuntimeSelection(disabledConfiguration.id),
            updated.runtimeSelectionFor(stagePurpose),
        )
        assertEquals(
            updated.runtimeSelectionFor(AiRuntimeAssignment.Purpose.MEMORY_WRITE),
            snapshot.availableRuntimeSelectionFor(stagePurpose),
        )
    }

    @Test
    fun acceptsRequestedDimensionsForEmbeddingModel() {
        val catalog = testCatalog()

        val updated = catalog.copy(
            modelConfigurations = catalog.modelConfigurations.map { configuration ->
                if (configuration.id == EMBEDDING_CONFIGURATION_ID) {
                    configuration.copy(requestedEmbeddingDimensions = 1_024)
                } else {
                    configuration
                }
            }
        )

        assertEquals(
            1_024,
            updated.modelConfigurations
                .single { it.id == EMBEDDING_CONFIGURATION_ID }
                .requestedEmbeddingDimensions,
        )
    }

    @Test
    fun rejectsRequestedDimensionsForNonEmbeddingModel() {
        val catalog = testCatalog()

        assertFailsWith<IllegalArgumentException> {
            catalog.copy(
                modelConfigurations = catalog.modelConfigurations.map { configuration ->
                    if (configuration.id == CHAT_CONFIGURATION_ID) {
                        configuration.copy(requestedEmbeddingDimensions = 1_024)
                    } else {
                        configuration
                    }
                }
            )
        }
    }

    @Test
    fun rejectsClaudeCodeWebToolsBackedByAnotherProvider() {
        val catalog = testCatalog()

        assertFailsWith<IllegalArgumentException> {
            catalog.copy(
                webTools = AiWebToolConfiguration(
                    claudeCode = AiWebToolConfiguration.ClaudeCode(
                        modelConfigurationId = CHAT_CONFIGURATION_ID,
                        searchEnabled = true,
                    )
                )
            )
        }
    }

    @Test
    fun redactsInlineSecretsWithoutLosingConfiguredSecretState() {
        val inlineKey = SecretRef.Inline("inline-secret")
        val environmentKey = SecretRef.EnvironmentVariable("JINA_API_KEY")
        val catalog = testCatalog().copy(
            connections = testCatalog().connections.map { connection ->
                assertIs<AiConnection.OpenAiApi>(connection).copy(apiKey = inlineKey)
            },
            webTools = AiWebToolConfiguration(
                braveSearch = AiWebToolConfiguration.BraveSearch(
                    enabled = true,
                    apiKey = inlineKey,
                ),
                jinaReader = AiWebToolConfiguration.JinaReader(
                    enabled = true,
                    apiKey = environmentKey,
                ),
            ),
        )

        val redacted = AiCatalogSnapshot(catalog, revision = 1).redactInlineSecrets()

        assertNull(
            assertIs<AiConnection.OpenAiApi>(redacted.catalog.connections.single()).apiKey
        )
        assertNull(redacted.catalog.webTools.braveSearch.apiKey)
        assertEquals(environmentKey, redacted.catalog.webTools.jinaReader.apiKey)
        assertEquals(
            AiCatalogSecretState.Source.INLINE,
            redacted.secretStates.single {
                it.slot == AiCatalogSecretSlot.ConnectionApiKey(CONNECTION_ID)
            }.source,
        )
        assertEquals(
            "JINA_API_KEY",
            redacted.secretStates.single {
                it.slot == AiCatalogSecretSlot.JinaReaderApiKey
            }.environmentVariableName,
        )
    }

    @Test
    fun validatesCompactionLimitsAndModelReferences() {
        val catalog = testCatalog()
        fun configured(policy: AiModelConfiguration.Compaction) = catalog.copy(modelConfigurations = catalog.modelConfigurations.map {
            if (it.id == CHAT_CONFIGURATION_ID) it.copy(compaction = policy) else it
        })
        assertEquals(100_000, configured(AiModelConfiguration.Compaction(100_000)).modelConfigurations.first().compaction.thresholdTokens)
        assertFailsWith<IllegalArgumentException> { configured(AiModelConfiguration.Compaction(128_000)) }
        assertFailsWith<IllegalArgumentException> { configured(AiModelConfiguration.Compaction(200_000)) }
        assertFailsWith<IllegalArgumentException> { configured(AiModelConfiguration.Compaction(compactionModelConfigurationId = EMBEDDING_CONFIGURATION_ID)) }
        assertFailsWith<IllegalArgumentException> { configured(AiModelConfiguration.Compaction(compactionModelConfigurationId = AiModelConfiguration.Id("missing"))) }
        assertFailsWith<IllegalArgumentException> { catalog.copy(modelConfigurations = catalog.modelConfigurations.map {
            if (it.id == EMBEDDING_CONFIGURATION_ID) it.copy(compaction = AiModelConfiguration.Compaction(100)) else it
        }) }
        val second = catalog.modelConfigurations.first().copy(id = AiModelConfiguration.Id("compactor"))
        val withCompactor = catalog.copy(modelConfigurations = catalog.modelConfigurations + second)
        val used = withCompactor.copy(modelConfigurations = withCompactor.modelConfigurations.map {
            if (it.id == CHAT_CONFIGURATION_ID) it.copy(compaction = AiModelConfiguration.Compaction(100_000, compactionModelConfigurationId = second.id)) else it
        })
        assertFailsWith<IllegalArgumentException> { used.copy(modelConfigurations = used.modelConfigurations.filterNot { it.id == second.id }) }
        assertFailsWith<IllegalArgumentException> { used.copy(modelConfigurations = used.modelConfigurations.map {
            if (it.id == second.id) it.copy(enabled = false) else it
        }) }
    }

    @Test
    fun acceptsZaiTpmPolicy() {
        val catalog = testCatalog()
        val group = AiTpmGroup(
            id = AiTpmGroup.Id("zai-tpm"),
            key = "zai/shared",
            displayName = "Z.AI shared quota",
            tokenLimit = 1_000_000,
        )
        val policy = AiTpmPolicy(
            group = AiTpmGroupSelector.Fixed(group.id),
            calculator = AiQuotaCalculator.BuiltIn(),
            feedback = AiTpmFeedbackPolicy.Fields(
                remaining = AiQuotaValueSource.Header("x-ratelimit-remaining-tokens"),
            ),
        )

        val configured = catalog.copy(
            connections = listOf(
                AiConnection.ZaiApi(
                    id = CONNECTION_ID,
                    displayName = "Test Z.AI",
                )
            ),
            modelSpecs = catalog.modelSpecs.map { it.copy(provider = AiProvider.ZAI) },
            modelConfigurations = catalog.modelConfigurations.map { configuration ->
                if (configuration.id == CHAT_CONFIGURATION_ID) configuration.copy(tpm = policy) else configuration
            },
            tpmGroups = listOf(group),
        )

        assertEquals(
            policy,
            configured.modelConfigurations.single { it.id == CHAT_CONFIGURATION_ID }.tpm,
        )
    }

    @Test
    fun validatesTokenCounterReferencesWithoutFollowingTheirOwnCountingPolicy() {
        val catalog = testCatalog()
        val main = catalog.modelConfigurations.first { it.id == CHAT_CONFIGURATION_ID }
        val counter = main.copy(id = AiModelConfiguration.Id("counter"))
        val policy = AiModelConfiguration.TokenCounting(AiModelConfiguration.TokenCounting.Mode.MODEL_CONFIGURATION, counter.id)
        fun use(id: AiModelConfiguration.Id) = main.copy(compaction = main.compaction.copy(tokenCounting = policy.copy(modelConfigurationId = id)))
        val configured = catalog.copy(modelConfigurations = catalog.modelConfigurations.map { if (it.id == main.id) use(counter.id) else it } + counter)
        assertEquals(policy, configured.modelConfigurations.first { it.id == main.id }.compaction.tokenCounting)
        for (id in listOf(main.id, EMBEDDING_CONFIGURATION_ID, AiModelConfiguration.Id("missing"))) {
            assertFailsWith<IllegalArgumentException> { catalog.copy(modelConfigurations = catalog.modelConfigurations.map { if (it.id == main.id) use(id) else it }) }
        }
        assertFailsWith<IllegalArgumentException> { configured.copy(modelConfigurations = configured.modelConfigurations.filterNot { it.id == counter.id }) }
        assertFailsWith<IllegalArgumentException> { configured.copy(modelConfigurations = configured.modelConfigurations.map { if (it.id == counter.id) it.copy(enabled = false) else it }) }
        val noApi = AiConnection.OpenAiCompatible(AiConnection.Id("no-count"), "No count", baseUrl = "https://example.test")
        assertFailsWith<IllegalArgumentException> { configured.copy(connections = configured.connections + noApi,
            modelSpecs = configured.modelSpecs + configured.modelSpecFor(main)!!.copy(provider = com.gromozeka.domain.model.AiProvider.CUSTOM),
            modelConfigurations = configured.modelConfigurations.map { if (it.id == counter.id) it.copy(connectionId = noApi.id) else it }) }
        val responsesWithoutCount = (configured.connections.single() as AiConnection.OpenAiApi)
            .copy(responsesInputTokenCountEnabled = false)
        assertFailsWith<IllegalArgumentException> { configured.copy(connections = listOf(responsesWithoutCount)) }
        // References choose an endpoint/model, not a recursive policy chain.
        configured.copy(modelConfigurations = configured.modelConfigurations.map { if (it.id == counter.id)
            it.copy(compaction = it.compaction.copy(tokenCounting = policy.copy(modelConfigurationId = main.id))) else it })
    }

    private fun testCatalog(connectionEnabled: Boolean = true): AiCatalog {
        val realtimeId = AiModelConfiguration.Id("live-transcription")
        val configurations = listOf(
            configuration(CHAT_CONFIGURATION_ID, "chat"),
            configuration(EMBEDDING_CONFIGURATION_ID, "embedding"),
            configuration(SPEECH_CONFIGURATION_ID, "speech"),
            configuration(TTS_CONFIGURATION_ID, "tts"),
            configuration(realtimeId, "realtime-speech"),
        )
        val selectionsByCapability = mapOf(
            AiModelCapability.TEXT_GENERATION to AiRuntimeSelection(CHAT_CONFIGURATION_ID),
            AiModelCapability.EMBEDDINGS to AiRuntimeSelection(EMBEDDING_CONFIGURATION_ID),
            AiModelCapability.SPEECH_TO_TEXT to AiRuntimeSelection(SPEECH_CONFIGURATION_ID),
            AiModelCapability.TEXT_TO_SPEECH to AiRuntimeSelection(TTS_CONFIGURATION_ID),
            AiModelCapability.REALTIME_TRANSCRIPTION to AiRuntimeSelection(realtimeId),
        )
        return AiCatalog(
            connections = listOf(
                AiConnection.OpenAiApi(
                    id = CONNECTION_ID,
                    displayName = "Test OpenAI",
                    enabled = connectionEnabled,
                )
            ),
            modelSpecs = listOf(
                spec("chat", AiModelCapability.TEXT_GENERATION),
                spec("embedding", AiModelCapability.EMBEDDINGS),
                spec("speech", AiModelCapability.SPEECH_TO_TEXT),
                spec("tts", AiModelCapability.TEXT_TO_SPEECH),
                spec("realtime-speech", AiModelCapability.REALTIME_TRANSCRIPTION),
            ),
            modelConfigurations = configurations,
            runtimeAssignments = AiRuntimeAssignment.Purpose.entries
                .filter { it.requiresExplicitAssignment }
                .map { purpose ->
                    val capability = purpose.requiredCapabilities.single()
                    AiRuntimeAssignment(purpose, selectionsByCapability.getValue(capability))
                },
            defaultAgentId = AgentDefinition.Id("test-agent"),
        )
    }

    private fun configuration(
        id: AiModelConfiguration.Id,
        providerModelId: String,
    ): AiModelConfiguration =
        AiModelConfiguration(
            id = id,
            connectionId = CONNECTION_ID,
            providerModelId = providerModelId,
            displayName = providerModelId,
        )

    private fun spec(
        modelId: String,
        capability: AiModelCapability,
    ): AiModelSpec =
        AiModelSpec(
            id = modelId,
            provider = AiProvider.OPENAI,
            capabilities = setOf(capability),
            limits = when (capability) {
                AiModelCapability.TEXT_GENERATION -> AiModelSpec.Limits(
                    textGeneration = AiModelSpec.Limits.TextGeneration(contextWindowTokens = 128_000)
                )
                AiModelCapability.EMBEDDINGS -> AiModelSpec.Limits(
                    embeddings = AiModelSpec.Limits.Embeddings(dimensions = 1_536)
                )
                else -> AiModelSpec.Limits()
            },
        )

    private companion object {
        val CONNECTION_ID = AiConnection.Id("test-openai")
        val CHAT_CONFIGURATION_ID = AiModelConfiguration.Id("test-chat")
        val EMBEDDING_CONFIGURATION_ID = AiModelConfiguration.Id("test-embedding")
        val SPEECH_CONFIGURATION_ID = AiModelConfiguration.Id("test-speech")
        val TTS_CONFIGURATION_ID = AiModelConfiguration.Id("test-tts")
    }
}
