package com.gromozeka.application.service

import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.Settings
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.EnterKeyAction
import com.gromozeka.domain.model.KeyboardShortcutSettings
import com.gromozeka.domain.model.KeyboardShortcutAction
import com.gromozeka.domain.model.KeyboardShortcutKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SettingsServiceTest {
    @Test
    fun invalidShortcutIsRejectedBeforeUpdatingSettings() {
        val service = SettingsService()
        val before = service.settings
        val shortcuts = KeyboardShortcutSettings(bindings = KeyboardShortcutSettings.defaultBindings().map {
            if (it.action == KeyboardShortcutAction.PUSH_TO_TALK) it.copy(key = KeyboardShortcutKey.ENTER) else it
        })
        assertFailsWith<IllegalArgumentException> {
            service.saveSettings(Settings(userProfile = UserProfile(keyboardShortcuts = shortcuts)))
        }
        assertEquals(before, service.settings)
    }

    @Test
    fun invalidExistingSettingsFailWithTheirSourceInsteadOfFallingBack() {
        val error = assertFailsWith<IllegalStateException> {
            SettingsService().decodeSettings("{not-json", "/tmp/broken-settings.json")
        }

        assertTrue(error.message.orEmpty().contains("/tmp/broken-settings.json"))
        assertTrue(error.cause != null)
    }

    @Test
    fun migratesLegacySpeechEnginesToCurrentBackends() {
        val service = SettingsService()
        val configured = service.decodeSettings(
            """{"userProfile":{"speechSettings":{"speechToText":{"engine":"OPENAI_API"}}}}""",
            "/tmp/openai-settings.json",
        )
        val local = service.decodeSettings(
            """{"userProfile":{"speechSettings":{"speechToText":{"engine":"LOCAL_WHISPER"}}}}""",
            "/tmp/whisper-settings.json",
        )

        assertEquals(
            UserProfile.SpeechSettings.SpeechToText.Backend.CONFIGURED_MODEL,
            configured.userProfile.speechSettings.speechToText.backend,
        )
        assertEquals(
            UserProfile.SpeechSettings.SpeechToText.Backend.LOCAL_WHISPER,
            local.userProfile.speechSettings.speechToText.backend,
        )
    }

    @Test
    fun migratesRemovedLiveVoiceShortcutBeforeDecodingSettings() {
        val decoded = SettingsService().decodeSettings(
            preThreadVoiceSettings(),
            "/tmp/pre-thread-voice-settings.json",
        )

        assertEquals(
            listOf(KeyboardShortcutAction.PUSH_TO_TALK, KeyboardShortcutAction.NEW_CONVERSATION),
            decoded.userProfile.keyboardShortcuts.bindings.map { it.action },
        )
        assertEquals(EnterKeyAction.SEND_MESSAGE, decoded.userProfile.keyboardShortcuts.enterKeyAction)
        assertEquals(
            UserProfile.SpeechSettings.SpeechToText.Backend.LOCAL_WHISPER,
            decoded.userProfile.speechSettings.speechToText.backend,
        )
    }

    @Test
    fun removedShortcutMigrationDoesNotHideOtherUnknownActions() {
        val error = assertFailsWith<IllegalStateException> {
            SettingsService().decodeSettings(
                preThreadVoiceSettings().replace("TOGGLE_LIVE_VOICE", "FUTURE_SHORTCUT"),
                "/tmp/future-shortcut-settings.json",
            )
        }

        assertTrue(error.message.orEmpty().contains("/tmp/future-shortcut-settings.json"))
    }

    @Test
    fun parsesRuntimeEnabledAiConnectionIds() {
        assertEquals(
            linkedSetOf(
                AiConnection.Id("openai-subscription"),
                AiConnection.Id("openai-api"),
            ),
            SettingsService.parseRuntimeEnabledAiConnectionIds("openai-subscription, openai-api"),
        )
    }

    @Test
    fun rejectsMalformedRuntimeEnabledAiConnectionIds() {
        assertFailsWith<IllegalArgumentException> {
            SettingsService.parseRuntimeEnabledAiConnectionIds("")
        }
        assertFailsWith<IllegalArgumentException> {
            SettingsService.parseRuntimeEnabledAiConnectionIds("openai-subscription,,openai-api")
        }
        assertFailsWith<IllegalArgumentException> {
            SettingsService.parseRuntimeEnabledAiConnectionIds("openai-subscription,openai-subscription")
        }
    }

    private fun preThreadVoiceSettings(): String = requireNotNull(
        javaClass.classLoader.getResource("settings/pre-thread-voice-settings.json"),
    ).readText()
}
