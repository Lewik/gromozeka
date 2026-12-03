package com.gromozeka.domain.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AudioInputTest {
    @Test
    fun `selected client audio input survives settings serialization`() {
        val selected = AudioInput.Id("browser-device-id")
        val settings = Settings(
            userDeviceSettings = UserDeviceSettings.Web(
                voiceInputSettings = UserDeviceSettings.VoiceInputSettings(audioInputId = selected),
            ),
        )

        val restored = Json.decodeFromString<Settings>(Json.encodeToString(settings))

        assertEquals(selected, restored.userDeviceSettings.voiceInputSettings.audioInputId)
    }

    @Test
    fun `client audio input defaults to the system microphone`() {
        assertEquals(
            AudioInput.SystemDefault.id,
            UserDeviceSettings.VoiceInputSettings().audioInputId,
        )
    }

    @Test
    fun `audio input id cannot be blank`() {
        assertFailsWith<IllegalArgumentException> { AudioInput.Id("") }
    }
}
