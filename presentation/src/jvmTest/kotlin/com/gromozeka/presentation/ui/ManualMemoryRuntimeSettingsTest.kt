package com.gromozeka.presentation.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.RuntimeCatalogTemplates
import com.gromozeka.domain.model.ai.*
import com.gromozeka.domain.service.*
import com.gromozeka.presentation.services.OpenAiSiwcSignInService
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class ManualMemoryRuntimeSettingsTest {
    @Test
    fun `manual memory can select and clear a model on a named connection`() = runDesktopComposeUiTest(width = 950, height = 980) {
        val fixture = CatalogFixture()
        setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AiCatalogSettings(fixture, fixture, fixture, fixture, fixture,
                        canManageCatalog = true, coroutineScope = rememberCoroutineScope())
                }
            }
        }

        val assignmentTag = "ai-runtime-assignment:${manualMemory.name}"
        val row = onNodeWithTag(assignmentTag)
        fun picker(label: String) = onNode(hasText(label) and hasClickAction() and hasAnyAncestor(hasTestTag(assignmentTag)))
        fun save() = onNodeWithText("Save").performScrollTo().assertIsEnabled().performClick()

        row.performScrollTo().assertIsDisplayed()
        onNodeWithText("Manual memory / Embeddings").assertIsDisplayed()
        onNodeWithText("The selected connection receives Frame details", substring = true).assertIsDisplayed()
        picker("Not configured").performClick()
        onNodeWithText("Shared embeddings · embedding-test · Personal API").assertIsDisplayed()
        onNodeWithText("Shared embeddings · embedding-test · Chat subscription").assertDoesNotExist()
        onNodeWithText("Shared embeddings · embedding-test · Work gateway").assertIsDisplayed().performClick()
        picker("Shared embeddings · Work gateway").assertIsDisplayed()
        val screenshot = File("build/test-screenshots/manual-memory-runtime.png")
        screenshot.parentFile.mkdirs()
        Image.makeFromBitmap(row.captureToImage().asSkiaBitmap()).use { image ->
            checkNotNull(image.encodeToData()).use { screenshot.writeBytes(it.bytes) }
        }
        save()
        runOnIdle {
            val saved = fixture.snapshot.catalog
            val selection = checkNotNull(saved.runtimeSelectionFor(manualMemory))
            assertEquals(fixture.workEmbedding, selection.modelConfigurationId)
            assertEquals(fixture.workConnection, fixture.resolveAiRuntime(selection).connection.id)
            assertEquals(fixture.personalEmbedding, saved.runtimeSelectionFor(legacyMemory)?.modelConfigurationId)
        }

        row.performScrollTo()
        picker("Shared embeddings · Work gateway").performClick()
        onNode(hasText("Not configured") and hasAnyAncestor(isPopup())).performClick()
        save()
        runOnIdle {
            assertNull(fixture.snapshot.catalog.runtimeSelectionFor(manualMemory))
            assertEquals(fixture.personalEmbedding, fixture.snapshot.catalog.runtimeSelectionFor(legacyMemory)?.modelConfigurationId)
        }
    }

    private class CatalogFixture : AiConfigurationService, RuntimeCatalogTemplateService, WorkerCatalogService,
        CurrentUserAiCredentialService, OpenAiSiwcSignInService {
        private val personal = AiConnection.OpenAiApi(AiConnection.Id("personal"), "Personal API", enabled = true)
        val workConnection = AiConnection.Id("work")
        private val work = AiConnection.OpenAiCompatible(workConnection, "Work gateway", baseUrl = "https://example.invalid/v1")
        private val subscription = AiConnection.OpenAiSubscription(AiConnection.Id("subscription"), "Chat subscription", enabled = true)
        val personalEmbedding = AiModelConfiguration.Id("personal-embedding")
        val workEmbedding = AiModelConfiguration.Id("work-embedding")
        private val chat = AiModelConfiguration.Id("test-runtime")
        private val runtimePurposes = AiRuntimeAssignment.Purpose.entries.filter { it.requiresExplicitAssignment }
        private val initialCatalog = AiCatalog(
            connections = listOf(personal, work, subscription),
            modelSpecs = listOf(
                AiModelSpec("embedding-test", AiProvider.OPENAI, setOf(AiModelCapability.EMBEDDINGS),
                    AiModelSpec.Limits(embeddings = AiModelSpec.Limits.Embeddings(dimensions = 1536))),
                AiModelSpec("embedding-test", AiProvider.CUSTOM, setOf(AiModelCapability.EMBEDDINGS),
                    AiModelSpec.Limits(embeddings = AiModelSpec.Limits.Embeddings(dimensions = 1536))),
                AiModelSpec("runtime-test", AiProvider.OPENAI,
                    runtimePurposes.filterNot { it == legacyMemory }.flatMap { it.requiredCapabilities }.toSet(),
                    AiModelSpec.Limits(textGeneration = AiModelSpec.Limits.TextGeneration(8192))),
            ),
            modelConfigurations = listOf(
                AiModelConfiguration(personalEmbedding, personal.id, "embedding-test", "Shared embeddings"),
                AiModelConfiguration(workEmbedding, work.id, "embedding-test", "Shared embeddings"),
                AiModelConfiguration(AiModelConfiguration.Id("subscription-embedding"), subscription.id, "embedding-test", "Shared embeddings"),
                AiModelConfiguration(chat, personal.id, "runtime-test", "Default test runtime"),
            ),
            runtimeAssignments = runtimePurposes.map { purpose ->
                AiRuntimeAssignment(purpose, AiRuntimeSelection(if (purpose == legacyMemory) personalEmbedding else chat))
            },
            defaultAgentId = AgentDefinition.Id("test-agent"),
        )
        override val snapshotFlow = MutableStateFlow<AiCatalogSnapshot?>(AiCatalogSnapshot(revision = 1, catalog = initialCatalog))
        override val snapshot: AiCatalogSnapshot get() = checkNotNull(snapshotFlow.value)
        override fun resolveAiRuntime(selection: AiRuntimeSelection): ResolvedAiRuntime =
            checkNotNull(snapshot.resolveRuntimeIfAvailable(selection))
        override suspend fun replaceCatalog(catalog: AiCatalog, expectedRevision: Long, secretMutations: List<AiCatalogSecretMutation>): AiCatalogSnapshot {
            assertEquals(snapshot.revision, expectedRevision)
            assertEquals(emptyList(), secretMutations)
            return snapshot.copy(revision = expectedRevision + 1, catalog = catalog).also { snapshotFlow.value = it }
        }
        override suspend fun reload(): AiCatalogSnapshot = snapshot
        override suspend fun refreshIfChanged() = Unit
        override suspend fun listWorkers(): List<WorkerCatalogEntry> = emptyList()
        override fun getTemplates(): RuntimeCatalogTemplates = RuntimeCatalogTemplates(initialCatalog, emptyList(), emptyList())

        override suspend fun status(connectionId: AiConnection.Id): Nothing = error("Unexpected credential request")
        override suspend fun configure(connectionId: AiConnection.Id, secret: String): Nothing = error("Unexpected credential request")
        override suspend fun remove(connectionId: AiConnection.Id): Nothing = error("Unexpected credential request")
        override val interactiveSignInAvailable = false
        override suspend fun session(): Nothing = error("Unexpected sign-in request")
        override suspend fun signIn(): Nothing = error("Unexpected sign-in request")
        override suspend fun acknowledgePlanUsageNotice(): Nothing = error("Unexpected sign-in request")
        override suspend fun resumePlanUsage(): Nothing = error("Unexpected sign-in request")
    }

    private companion object {
        val manualMemory = AiRuntimeAssignment.Purpose.MANUAL_MEMORY_EMBEDDINGS
        val legacyMemory = AiRuntimeAssignment.Purpose.MEMORY_EMBEDDINGS
    }
}
