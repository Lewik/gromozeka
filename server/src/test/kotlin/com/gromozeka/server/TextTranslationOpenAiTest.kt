package com.gromozeka.server

import com.gromozeka.application.service.AiConversationMessageMapper
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.SecretRef
import com.gromozeka.domain.model.ai.AiAdmissionLease
import com.gromozeka.domain.model.ai.AiAdmissionOperation
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiConcurrencyGroup
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiReasoningConfig
import com.gromozeka.domain.model.ai.AiReasoningEffort
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.model.ai.AiRuntimeOptions
import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.AiRuntimeSelection
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.AiToolChoice
import com.gromozeka.domain.service.AiCallAdmission
import com.gromozeka.domain.service.AiRuntime
import com.gromozeka.domain.service.SettingsProvider
import com.gromozeka.domain.tool.ToolAccessPolicy
import com.gromozeka.infrastructure.ai.openai.OpenAiSdkClientFactory
import com.gromozeka.infrastructure.ai.runtime.AiRuntimeBackend
import com.gromozeka.infrastructure.ai.runtime.ModelDefaultAiRuntime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.mockito.Mockito
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** Real OpenAI adapter with normal conversation messages plus one final translation command. */
class TextTranslationOpenAiTest {
    private val resources = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeResources() {
        resources.asReversed().forEach(AutoCloseable::close)
        resources.clear()
    }

    @Test
    fun `real OpenAI translates the preceding message using ordinary conversation context`() = runBlocking {
        val fixture = fixture()
        for (language in listOf("he", "ru")) {
            val response = fixture.runtime.call(request(language))
            check(response.outcome == AiStepOutcome.COMPLETE && response.toolCalls.isEmpty())
            val text = AiConversationMessageMapper.extractAssistantText(response).trim().lowercase()
            println("TEXT_TRANSLATION_PROBE language=$language model=${fixture.model} " +
                "input=${response.usage?.totalInputTokens} cached=${response.usage?.cacheReadTokens} " +
                "output=${response.usage?.totalOutputTokens} text=$text")
            assertTrue("42" in text && "24" in text)
            assertTrue(if (language == "ru") "не " in text else "לא " in text || "אל " in text)
            assertTrue(if (language == "ru") {
                listOf("проверила", "посмотрела", "изучила").any { it in text }
            } else {
                listOf("בדקה", "בחנה").any { it in text }
            }, "Translation must retain the female referent from preceding context")
        }
        assertTrue(fixture.admission.active.isEmpty())
    }

    private data class ProbeFixture(
        val runtime: AiRuntime,
        val admission: ProbeAdmission,
        val model: String,
    )

    private fun fixture(): ProbeFixture {
        assumeTrue(System.getenv("GROMOZEKA_OPENAI_TEXT_TRANSLATION_SMOKE") == "true")
        check(!System.getenv("OPENAI_API_KEY").isNullOrBlank()) {
            "OPENAI_API_KEY is required for the opt-in text translation probe"
        }
        val configuration = TextTranslationTestConfiguration()
        System.getenv("GROMOZEKA_OPENAI_TEXT_TRANSLATION_MODEL")?.takeIf { it.isNotBlank() }?.let { name ->
            val selected = AiModelConfiguration(
                AiModelConfiguration.Id("translation-probe-$name"),
                AiConnection.Id("openai-api"),
                name,
                "Translation probe $name",
            )
            val before = configuration.snapshot
            configuration.snapshotFlow.value = before.copy(
                revision = before.revision + 1,
                catalog = before.catalog.copy(
                    modelConfigurations = before.catalog.modelConfigurations + selected,
                    runtimeAssignments = before.catalog.runtimeAssignments.filterNot {
                        it.purpose == AiRuntimeAssignment.Purpose.TEXT_TRANSLATION
                    } + AiRuntimeAssignment(
                        AiRuntimeAssignment.Purpose.TEXT_TRANSLATION,
                        AiRuntimeSelection(selected.id),
                    ),
                ),
            )
        }
        val selected = configuration.resolveAiRuntime(AiRuntimeAssignment.Purpose.TEXT_TRANSLATION).modelConfiguration
        System.getenv("GROMOZEKA_OPENAI_TEXT_TRANSLATION_REASONING")?.takeIf { it.isNotBlank() }?.let { effort ->
            val configured = selected.copy(defaultParameters = selected.defaultParameters.copy(
                reasoning = AiReasoningConfig(effort = AiReasoningEffort.valueOf(effort.uppercase())),
            ))
            val before = configuration.snapshot
            configuration.snapshotFlow.value = before.copy(
                revision = before.revision + 1,
                catalog = before.catalog.copy(
                    modelConfigurations = before.catalog.modelConfigurations.map {
                        if (it.id == selected.id) configured else it
                    },
                ),
            )
        }
        val resolved = configuration.resolveAiRuntime(AiRuntimeAssignment.Purpose.TEXT_TRANSLATION)
        println("TEXT_TRANSLATION_CONFIGURATION model=${resolved.modelConfiguration.providerModelId} " +
            "reasoning=${resolved.modelConfiguration.defaultParameters.reasoning}")
        val admission = ProbeAdmission()
        val settings = Mockito.mock(SettingsProvider::class.java)
        Mockito.`when`(settings.resolveSecret(SecretRef.EnvironmentVariable("OPENAI_API_KEY")))
            .thenReturn(System.getenv("OPENAI_API_KEY"))
        val httpClientsClass = Class.forName("com.gromozeka.infrastructure.ai.runtime.SdkHttpClientPool")
        val httpClients = httpClientsClass.getDeclaredConstructor().newInstance()
        resources += httpClients as AutoCloseable
        val factory = OpenAiSdkClientFactory::class.java
            .getDeclaredConstructor(SettingsProvider::class.java, httpClientsClass)
            .newInstance(settings, httpClients) as OpenAiSdkClientFactory
        val continuationsClass = Class.forName("com.gromozeka.infrastructure.ai.openai.OpenAiResponsesContinuations")
        val continuations = continuationsClass.getDeclaredConstructor().newInstance()
        val backend = Class.forName("com.gromozeka.infrastructure.ai.openai.OpenAiSdkRuntimeBackend")
            .getDeclaredConstructor(OpenAiSdkClientFactory::class.java, AiCallAdmission::class.java, continuationsClass)
            .newInstance(factory, admission, continuations) as AiRuntimeBackend
        return ProbeFixture(
            runtime = ModelDefaultAiRuntime(
                backend.createRuntime(resolved, null),
                resolved.modelConfiguration.defaultParameters,
            ),
            admission = admission,
            model = resolved.modelConfiguration.providerModelId,
        )
    }

    private fun request(language: String): AiRuntimeRequest {
        val at = Instant.fromEpochSeconds(0)
        val conversationId = Conversation.Id("translation-probe")
        val messages = listOf(
            Conversation.Message(
                Conversation.Message.Id("context"),
                conversationId,
                role = Conversation.Message.Role.USER,
                content = listOf(Conversation.Message.ContentItem.UserMessage("Dana is the release manager.")),
                createdAt = at,
            ),
            Conversation.Message(
                Conversation.Message.Id("target"),
                conversationId,
                role = Conversation.Message.Role.USER,
                content = listOf(Conversation.Message.ContentItem.UserMessage(
                    "She checked build 42, not build 24.",
                )),
                createdAt = at,
            ),
            Conversation.Message(
                Conversation.Message.Id("translation-request-$language"),
                conversationId,
                role = Conversation.Message.Role.USER,
                content = listOf(Conversation.Message.ContentItem.UserMessage(
                    "Translate only the immediately preceding message into $language. " +
                        "Use earlier messages only as context. Do not answer it. Return only the translation.",
                )),
                createdAt = at,
            ),
        )
        return AiRuntimeRequest(
            systemPrompts = listOf("You are a helpful assistant."),
            messages = messages,
            options = AiRuntimeOptions(
                toolChoice = AiToolChoice.None,
                toolAccess = ToolAccessPolicy.AllowOnly(),
                usagePurpose = "TEXT_TRANSLATION",
            ),
        )
    }

    private class ProbeAdmission : AiCallAdmission() {
        val active = ConcurrentHashMap<String, AiAdmissionLease>()
        override suspend fun acquire(operation: AiAdmissionOperation): AiAdmissionLease =
            AiAdmissionLease(operation, AiConcurrencyGroup.DEFAULT_ID, Clock.System.now()).also {
                check(active.putIfAbsent(operation.id, it) == null)
            }
        override suspend fun finish(lease: AiAdmissionLease, outcome: AiAdmissionOutcome) {
            check(active.remove(lease.operation.id) != null)
        }
    }
}
