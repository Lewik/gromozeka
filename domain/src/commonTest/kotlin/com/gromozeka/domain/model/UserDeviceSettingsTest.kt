package com.gromozeka.domain.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class UserDeviceSettingsTest {
    @Test
    fun `message translation settings default to interface language and support thread overrides`() {
        val settings = UserDeviceSettings.MessageTranslationSettings(
            enabled = true,
            targetLanguage = "en",
            displayMode = UserDeviceSettings.MessageTranslationSettings.DisplayMode.SIDE_BY_SIDE,
            threadOverrides = mapOf(
                "thread" to UserDeviceSettings.MessageTranslationSettings.ThreadOverride(
                    targetLanguage = "ru",
                    displayMode = UserDeviceSettings.MessageTranslationSettings.DisplayMode.REPLACE,
                ),
            ),
        )

        assertEquals("ru", settings.resolve("thread", "he").targetLanguage)
        assertEquals(UserDeviceSettings.MessageTranslationSettings.DisplayMode.REPLACE, settings.resolve("thread", "he").displayMode)
        assertEquals("en", settings.resolve("other", "he").targetLanguage)
        assertEquals("he", UserDeviceSettings.MessageTranslationSettings(enabled = true).resolve("other", "he").targetLanguage)
    }

    @Test
    fun `old device settings JSON receives translation defaults`() {
        val decoded = Json.decodeFromString<UserDeviceSettings>("""{"type":"web"}""")
        assertEquals(false, decoded.messageTranslationSettings.enabled)
        assertEquals(UserDeviceSettings.MessageTranslationSettings.DisplayMode.BELOW, decoded.messageTranslationSettings.displayMode)
    }

    @Test
    fun `invalid translation language is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            UserDeviceSettings.MessageTranslationSettings(targetLanguage = "not a language")
        }
    }
}
