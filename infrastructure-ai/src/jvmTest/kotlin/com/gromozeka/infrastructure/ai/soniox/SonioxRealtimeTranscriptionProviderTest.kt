package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.AppMode
import com.gromozeka.domain.model.SecretRef
import com.gromozeka.domain.model.SpeechAvailabilityFailure
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.AiAdmissionLease
import com.gromozeka.domain.model.ai.AiAdmissionOperation
import com.gromozeka.domain.model.ai.AiAdmissionOutcome
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiModelSpec
import com.gromozeka.domain.service.AiCallAdmission
import com.gromozeka.domain.service.RealtimeTranscriptionEvent
import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.service.SettingsProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SonioxRealtimeTranscriptionProviderTest {
    @Test
    fun `availability detects a missing Soniox credential without opening a session`() {
        val secret = SecretRef.EnvironmentVariable("MISSING_SONIOX_TEST_KEY")
        val settings = TestSettingsProvider(secretValue = null)
        val provider = SonioxRealtimeTranscriptionProvider(settings, UnusedAdmission)
        val runtime = runtime(secret)

        val missing = provider.availabilityFailure(runtime)
        assertEquals(SpeechAvailabilityFailure.Code.UNAVAILABLE, missing?.code)
        settings.secretValue = "synthetic-key"
        assertNull(provider.availabilityFailure(runtime))
    }

    @Test
    fun `Live configuration sends raw pcm language hints diarization and endpointing`() {
        val configuration = SonioxRealtimeSttConfiguration(
            baseUrl = "https://stt-rt.eu.soniox.com",
            apiKey = "synthetic",
            model = "stt-rt-v6",
            languages = listOf("he", "en", "ru"),
            enableLanguageIdentification = true,
            enableSpeakerDiarization = true,
            enableEndpointDetection = true,
            nativeTranslationLanguage = "ru",
        )

        assertEquals("wss://stt-rt.eu.soniox.com/transcribe-websocket", configuration.endpoint().toString())
        val request = Json.parseToJsonElement(configuration.startRequest()).jsonObject
        assertEquals("stt-rt-v6", request.getValue("model").jsonPrimitive.content)
        assertEquals("pcm_s16be", request.getValue("audio_format").jsonPrimitive.content)
        assertEquals("true", request.getValue("enable_language_identification").jsonPrimitive.content)
        assertEquals("true", request.getValue("enable_speaker_diarization").jsonPrimitive.content)
        assertEquals("true", request.getValue("enable_endpoint_detection").jsonPrimitive.content)
        assertEquals("true", request.getValue("enable_reconnect").jsonPrimitive.content)
        val translation = request.getValue("translation").jsonObject
        assertEquals("one_way", translation.getValue("type").jsonPrimitive.content)
        assertEquals("ru", translation.getValue("target_language").jsonPrimitive.content)
        assertTrue(configuration.requestHeaders().getValue("Authorization").startsWith("Bearer "))
    }

    @Test
    fun `regional language tags map to Soniox ISO 639-1 codes before configuration`() {
        assertEquals("pt", normalizeSonioxLanguageCode("pt-BR"))
        assertEquals("zh", normalizeSonioxLanguageCode("zh-Hant"))
        assertEquals("en", normalizeSonioxLanguageCode("EN"))
        assertEquals("en", normalizeSonioxLanguageCode("eng-US"))
        assertEquals("fr", normalizeSonioxLanguageCode("fra"))
        assertEquals("de", normalizeSonioxLanguageCode("deu"))
        assertEquals("he", normalizeSonioxLanguageCode("heb"))
        assertEquals("id", normalizeSonioxLanguageCode("ind"))
        assertFailsWith<IllegalArgumentException> { normalizeSonioxLanguageCode("zzz") }
        assertFailsWith<IllegalArgumentException> {
            SonioxRealtimeSttConfiguration(
                baseUrl = "https://stt-rt.soniox.com",
                apiKey = "synthetic",
                model = "stt-rt-v6",
                    languages = listOf("pt-br"),
                enableLanguageIdentification = true,
                enableSpeakerDiarization = true,
                enableEndpointDetection = false,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SonioxRealtimeSttConfiguration(
                baseUrl = "https://stt-rt.soniox.com",
                apiKey = "synthetic",
                model = "stt-rt-v6",
                    languages = emptyList(),
                enableLanguageIdentification = true,
                enableSpeakerDiarization = true,
                enableEndpointDetection = false,
                nativeTranslationLanguage = "zh-hant",
            )
        }
    }

    @Test
    fun `provisional text is replaced by one immutable speaker final`() {
        val assembler = SonioxTranscriptAssembler(maximumSegmentMillis = 8_000)
        val first = assembler.accept(listOf(
            token(" Hel", false, 0, 200, "1"),
            token("lo", false, 200, 400, "1"),
        ))
        assertIs<RealtimeTranscriptionEvent.Committed>(first[0])
        assertEquals(" Hello", assertIs<RealtimeTranscriptionEvent.Transcript>(first[1]).text)
        assertEquals(false, assertIs<RealtimeTranscriptionEvent.Transcript>(first[1]).isFinal)

        val completed = assembler.accept(listOf(
            token("Hello", true, 0, 400, "1"),
            token(".", true, 400, 500, "1"),
        ))
        val final = assertIs<RealtimeTranscriptionEvent.Transcript>(completed.single())
        assertEquals("Hello.", final.text)
        assertTrue(final.isFinal)
        assertEquals("1", final.speakerId)
        assertEquals("en", final.language)
        assertEquals(0L, final.startMillis)
        assertEquals(500L, final.endMillis)
        assertTrue(assembler.finish().isEmpty())
    }

    @Test
    fun `replaced provisional language does not contaminate final metadata`() {
        val assembler = SonioxTranscriptAssembler()
        val provisional = assembler.accept(listOf(
            token("bon", false, 0, 200, "1", language = "fr"),
        ))
        assertEquals(
            "fr",
            provisional.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().single().language,
        )

        val completed = assembler.accept(listOf(
            token("hello", true, 0, 300, "1", language = "en"),
            token(".", true, 300, 400, "1", language = "en"),
        ))

        val final = completed.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().single { it.isFinal }
        assertEquals("hello.", final.text)
        assertEquals("en", final.language)
    }

    @Test
    fun `provisional speaker label may stabilize before finalization`() {
        val assembler = SonioxTranscriptAssembler()
        assembler.accept(listOf(token("draft", false, 0, 300, "1")))
        val events = assembler.accept(listOf(
            token("final", true, 0, 300, "2"),
            token(".", true, 300, 400, "2"),
        ))
        assertEquals("2", events.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().single { it.isFinal }.speakerId)
    }

    @Test
    fun `native provisional speaker label is replaced before deciding to split`() {
        val assembler = SonioxTranscriptAssembler(nativeTranslationLanguage = "en")
        assembler.accept(listOf(
            token("draft", false, 0, 300, "1", language = "en", translationStatus = "original"),
        ))

        val events = assembler.accept(listOf(
            token("final", true, 0, 300, "2", language = "en", translationStatus = "original"),
            token(".", true, 300, 400, "2", language = "en", translationStatus = "original"),
        ))
        val final = events.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().single { it.isFinal }
        assertEquals("soniox-0", final.itemId)
        assertEquals("final.", final.text)
        assertEquals("2", final.speakerId)
        assertTrue(events.none { it is RealtimeTranscriptionEvent.Committed })
        assertTrue(assembler.finish().isEmpty())
    }

    @Test
    fun `native provisional start time is replaced by the first final token`() {
        val assembler = SonioxTranscriptAssembler(nativeTranslationLanguage = "en")
        assembler.accept(listOf(
            token("draft", false, 0, 300, "1", language = "en", translationStatus = "original"),
        ))

        val events = assembler.accept(listOf(
            token("final", true, 500, 800, "1", language = "en", translationStatus = "original"),
            token(".", true, 800, 900, "1", language = "en", translationStatus = "original"),
        ))
        val final = events.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().single { it.isFinal }
        assertEquals(500L, final.startMillis)
        assertEquals(900L, final.endMillis)
        assertTrue(assembler.finish().isEmpty())
    }

    @Test
    fun `native sentence boundary finalizes source while the continuation remains live`() {
        val assembler = SonioxTranscriptAssembler(nativeTranslationLanguage = "ru")
        val source = assembler.accept(listOf(
            token("Hello", true, 0, 300, "1", language = "en", translationStatus = "original"),
            token(".", true, 300, 400, "1", language = "en", translationStatus = "original"),
            token(" continuing", true, 400, 800, "1", language = "en", translationStatus = "original"),
        ))
        assertEquals(
            listOf("Hello."),
            source.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().filter { it.isFinal }.map { it.text },
        )
        val continuation = source.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().single { !it.isFinal }
        assertEquals("soniox-1", continuation.itemId)
        assertEquals(" continuing", continuation.text)

        val firstTranslation = assembler.accept(listOf(
            token("Привет.", true, speaker = "1", language = "ru", sourceLanguage = "en",
                translationStatus = "translation"),
        )).filterIsInstance<RealtimeTranscriptionEvent.Translation>().last()
        assertEquals("soniox-0", firstTranslation.itemId)
        assertTrue(firstTranslation.isFinal)

        val secondTranslation = assembler.accept(listOf(
            token(" продолжение", true, speaker = "1", language = "ru", sourceLanguage = "en",
                translationStatus = "translation"),
        )).filterIsInstance<RealtimeTranscriptionEvent.Translation>().last()
        assertEquals("soniox-1", secondTranslation.itemId)
        assertFalse(secondTranslation.isFinal)
        val finished = assembler.finish()
        assertEquals(
            listOf(" continuing"),
            finished.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().filter { it.isFinal }.map { it.text },
        )
        assertEquals("soniox-1", finished.filterIsInstance<RealtimeTranscriptionEvent.Translation>().single().itemId)
    }

    @Test
    fun `endpoint tokens close unpunctuated utterances without entering visible text`() {
        val assembler = SonioxTranscriptAssembler()

        val events = assembler.accept(listOf(
            token("First thought", true, 0, 500, "1"),
            token("<end>", true, 500, 500, "1"),
            token("Second thought", true, 600, 1_100, "1"),
            token("<end>", true, 1_100, 1_100, "1"),
        ))

        val commits = events.filterIsInstance<RealtimeTranscriptionEvent.Committed>()
        val finals = events.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().filter { it.isFinal }
        assertEquals(listOf("First thought", "Second thought"), finals.map { it.text })
        assertEquals(listOf("soniox-0", "soniox-1"), commits.map { it.itemId })
        assertEquals(listOf(null, "soniox-0"), commits.map { it.previousItemId })
        assertTrue(events.none { it is RealtimeTranscriptionEvent.Transcript && "<end>" in it.text })
        assertTrue(assembler.finish().isEmpty())
    }

    @Test
    fun `native translation endpoint closes the same diarized source item`() {
        val assembler = SonioxTranscriptAssembler(nativeTranslationLanguage = "ru")
        val source = assembler.accept(listOf(
            token("Hello", true, 0, 400, "2", language = "en", translationStatus = "original"),
            token("<end>", true, 400, 400, "2", language = "en", translationStatus = "original"),
        ))
        val translated = assembler.accept(listOf(
            token("Привет", true, speaker = "2", language = "ru", sourceLanguage = "en",
                translationStatus = "translation"),
            token("<end>", true, speaker = "2", language = "ru", sourceLanguage = "en",
                translationStatus = "translation"),
        ))

        assertEquals("Hello", source.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().single { it.isFinal }.text)
        val final = translated.filterIsInstance<RealtimeTranscriptionEvent.Translation>().single { it.isFinal }
        assertEquals("soniox-0", final.itemId)
        assertEquals("Привет", final.text)
        assertEquals("2", final.speakerId)
        assertTrue(assembler.finish().isEmpty())
    }

    @Test
    fun `speaker change creates ordered final segments without endpoint controls`() {
        val assembler = SonioxTranscriptAssembler(maximumSegmentMillis = 8_000)
        val events = assembler.accept(listOf(
            token("First", true, 0, 300, "1"),
            token(" speaker", true, 300, 700, "1"),
            token("Second", true, 800, 1_100, "2"),
            token(" speaker", true, 1_100, 1_500, "2"),
            token(".", true, 1_500, 1_600, "2"),
        ))
        val commits = events.filterIsInstance<RealtimeTranscriptionEvent.Committed>()
        val finals = events.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().filter { it.isFinal }
        assertEquals(listOf("soniox-0", "soniox-1"), commits.map { it.itemId })
        assertEquals(listOf(null, "soniox-0"), commits.map { it.previousItemId })
        assertEquals(listOf("First speaker", "Second speaker."), finals.map { it.text })
        assertEquals(listOf("1", "2"), finals.map { it.speakerId })
    }

    @Test
    fun `long finalized speech is segmented without forcing provider finalization`() {
        val assembler = SonioxTranscriptAssembler(maximumSegmentMillis = 1_000)
        val events = assembler.accept(listOf(
            token("one ", true, 0, 400, "1"),
            token("two ", true, 400, 800, "1"),
            token("three", true, 800, 1_200, "1"),
            token(" four", true, 1_200, 1_600, "1"),
        )) + assembler.finish()
        assertEquals(listOf("one two three", " four"),
            events.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().filter { it.isFinal }.map { it.text })
    }

    @Test
    fun `native long finalized speech uses the same duration segmentation`() {
        val assembler = SonioxTranscriptAssembler(maximumSegmentMillis = 1_000, nativeTranslationLanguage = "ru")
        val source = assembler.accept(listOf(
            token("one ", true, 0, 400, "1", language = "en", translationStatus = "original"),
            token("two ", true, 400, 800, "1", language = "en", translationStatus = "original"),
            token("three", true, 800, 1_200, "1", language = "en", translationStatus = "original"),
            token(" four", true, 1_200, 1_600, "1", language = "en", translationStatus = "original"),
        ))
        val firstTranslation = assembler.accept(listOf(
            token("один два три", true, speaker = "1", language = "ru", sourceLanguage = "en",
                translationStatus = "translation"),
        ))
        val secondTranslation = assembler.accept(listOf(
            token(" четыре", true, speaker = "1", language = "ru", sourceLanguage = "en",
                translationStatus = "translation"),
        ))
        val events = source + firstTranslation + secondTranslation + assembler.finish()
        assertEquals(listOf("one two three", " four"),
            events.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().filter { it.isFinal }.map { it.text })
        val translations = events.filterIsInstance<RealtimeTranscriptionEvent.Translation>().filter { it.isFinal }
        assertEquals(listOf("soniox-0", "soniox-1"), translations.map { it.itemId })
        assertEquals(listOf("один два три", " четыре"), translations.map { it.text })
    }

    @Test
    fun `a provisional hypothesis that disappears closes its committed item with an empty final`() {
        val assembler = SonioxTranscriptAssembler()
        assembler.accept(listOf(token("wrong", false, 0, 300, "1")))
        assembler.accept(emptyList())
        val final = assertIs<RealtimeTranscriptionEvent.Transcript>(assembler.finish().single())
        assertTrue(final.isFinal)
        assertEquals("", final.text)
    }

    @Test
    fun `a vanished provisional source does not create an orphan native translation`() {
        val assembler = SonioxTranscriptAssembler(nativeTranslationLanguage = "ru")
        assembler.accept(listOf(token("wrong", false, 0, 300, "1", language = "he", translationStatus = "original")))
        assembler.accept(emptyList())
        val finished = assembler.finish()
        assertEquals(1, finished.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().size)
        assertTrue(finished.none { it is RealtimeTranscriptionEvent.Translation })
    }

    @Test
    fun `duration segmentation waits for a word boundary instead of splitting subword tokens`() {
        val assembler = SonioxTranscriptAssembler(maximumSegmentMillis = 500)
        val events = assembler.accept(listOf(
            token("art", true, 0, 300, "1"),
            token("ific", true, 300, 600, "1"),
            token("ial", true, 600, 900, "1"),
            token(" intelligence", true, 900, 1_200, "1"),
        )) + assembler.finish()
        assertEquals(listOf("artificial", " intelligence"),
            events.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().filter { it.isFinal }.map { it.text })
    }

    @Test
    fun `native final does not republish the previous provisional source as another segment`() {
        val assembler = SonioxTranscriptAssembler(nativeTranslationLanguage = "ru")
        assembler.accept(listOf(
            token("Hel", false, 0, 200, "1", language = "en", translationStatus = "original"),
        ))

        val completed = assembler.accept(listOf(
            token("Hello", true, 0, 400, "1", language = "en", translationStatus = "original"),
            token(".", true, 400, 500, "1", language = "en", translationStatus = "original"),
        ))

        assertTrue(completed.none { it is RealtimeTranscriptionEvent.Committed })
        assertEquals(
            listOf("Hello."),
            completed.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().filter { it.isFinal }.map { it.text },
        )
    }

    @Test
    fun `mixed source languages keep native translation in source order`() {
        val assembler = SonioxTranscriptAssembler(nativeTranslationLanguage = "en")
        val source = assembler.accept(listOf(
            token("hola ", true, 0, 300, "1", language = "es", translationStatus = "original"),
            token("world", true, 300, 600, "1", language = "en", translationStatus = "original"),
            token(".", true, 600, 700, "1", language = "en", translationStatus = "original"),
        ))
        assertTrue(source.none { it is RealtimeTranscriptionEvent.Translation })
        assertEquals(
            null,
            source.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().single { it.isFinal }.language,
        )

        val translated = assembler.accept(listOf(
            token("hello ", true, speaker = "1", language = "en", sourceLanguage = "es", translationStatus = "translation"),
        )).filterIsInstance<RealtimeTranscriptionEvent.Translation>()

        assertEquals("hello world.", translated.last().text)
        assertEquals(null, translated.last().sourceLanguage)
        assertTrue(translated.last().isFinal)
        assertTrue(assembler.finish().isEmpty())
    }

    @Test
    fun `native translation is bound to the diarized source segment and finalized after it`() {
        val assembler = SonioxTranscriptAssembler(nativeTranslationLanguage = "ru")
        val source = assembler.accept(listOf(
            token("Hello", true, 0, 300, "2", language = "en", translationStatus = "original"),
            token(".", true, 300, 400, "2", language = "en", translationStatus = "original"),
        ))
        assertEquals("Hello.", source.filterIsInstance<RealtimeTranscriptionEvent.Transcript>().single { it.isFinal }.text)
        assertTrue(source.none { it is RealtimeTranscriptionEvent.Translation })

        val translated = assembler.accept(listOf(
            token("При", true, speaker = "2", language = "ru", sourceLanguage = "en", translationStatus = "translation"),
            token("вет.", true, speaker = "2", language = "ru", sourceLanguage = "en", translationStatus = "translation"),
        )).filterIsInstance<RealtimeTranscriptionEvent.Translation>()
        val final = translated.last()
        assertEquals("soniox-0", final.itemId)
        assertEquals("Привет.", final.text)
        assertTrue(final.isFinal)
        assertEquals("ru", final.targetLanguage)
        assertEquals("en", final.sourceLanguage)
        assertEquals("2", final.speakerId)
        assertTrue(assembler.finish().isEmpty())
    }

    @Test
    fun `speech already in target language is passed through without waiting for translation tokens`() {
        val events = SonioxTranscriptAssembler(nativeTranslationLanguage = "en").accept(listOf(
            token("Already", true, 0, 300, "1", language = "en", translationStatus = "original"),
            token(" English.", true, 300, 600, "1", language = "en", translationStatus = "original"),
        ))
        val translation = events.filterIsInstance<RealtimeTranscriptionEvent.Translation>().single()
        assertEquals("Already English.", translation.text)
        assertTrue(translation.isFinal)
    }

    @Test
    fun `provisional native translation is replaced before the immutable final`() {
        val assembler = SonioxTranscriptAssembler(nativeTranslationLanguage = "ru")
        assembler.accept(listOf(token("Hello", true, 0, 300, "1", language = "en", translationStatus = "original")))
        val partial = assembler.accept(listOf(token("При", false, speaker = "1", language = "ru",
            sourceLanguage = "en", translationStatus = "translation")))
            .filterIsInstance<RealtimeTranscriptionEvent.Translation>().single()
        assertEquals("При", partial.text)
        assertFalse(partial.isFinal)
        val stable = assembler.accept(listOf(token("Привет", true, speaker = "1", language = "ru",
            sourceLanguage = "en", translationStatus = "translation")))
            .filterIsInstance<RealtimeTranscriptionEvent.Translation>()
        assertEquals("Привет", stable.last().text)
        assertFalse(stable.last().isFinal)
        val finished = assembler.finish().filterIsInstance<RealtimeTranscriptionEvent.Translation>().single()
        assertEquals("Привет", finished.text)
        assertTrue(finished.isFinal)
    }

    @Test
    fun `stream cannot finish while provider still has provisional tokens`() {
        val assembler = SonioxTranscriptAssembler()
        assembler.accept(listOf(token("draft", false, 0, 300, "1")))
        assertFailsWith<IllegalStateException> { assembler.finish() }
    }

    private class TestSettingsProvider(var secretValue: String?) : SettingsProvider {
        override val userProfile = UserProfile()
        override val userDeviceSettings = UserDeviceSettings.Desktop()
        override val mode = AppMode.TEST
        override val homeDirectory = "/tmp"
        override fun resolveSecret(secretRef: SecretRef?): String? = secretValue
    }

    private object UnusedAdmission : AiCallAdmission() {
        override suspend fun acquire(operation: AiAdmissionOperation): AiAdmissionLease = error("Not used")
        override suspend fun finish(lease: AiAdmissionLease, outcome: AiAdmissionOutcome) = error("Not used")
    }

    private fun runtime(secret: SecretRef): ResolvedAiRuntime {
        val connection = AiConnection.SonioxApi(
            id = AiConnection.Id("soniox-live"),
            displayName = "Soniox Live",
            enabled = true,
            apiKey = secret,
        )
        val configuration = AiModelConfiguration(
            id = AiModelConfiguration.Id("soniox-live-model"),
            connectionId = connection.id,
            providerModelId = "stt-rt-v6",
            displayName = "Soniox Live",
        )
        return ResolvedAiRuntime(
            connection,
            configuration,
            AiModelSpec(
                id = configuration.providerModelId,
                provider = AiProvider.SONIOX,
                capabilities = setOf(
                    AiModelCapability.REALTIME_TRANSCRIPTION,
                    AiModelCapability.SPEAKER_DIARIZATION,
                ),
            ),
        )
    }

    private fun token(
        text: String,
        final: Boolean,
        start: Long = 0,
        end: Long = 0,
        speaker: String,
        language: String = "en",
        sourceLanguage: String? = null,
        translationStatus: String? = null,
    ) = SonioxRealtimeToken(
        text = text,
        isFinal = final,
        startMillis = if (translationStatus == "translation") null else start,
        endMillis = if (translationStatus == "translation") null else end,
        confidence = 0.9,
        speaker = speaker,
        language = language,
        sourceLanguage = sourceLanguage,
        translationStatus = translationStatus,
    )
}
