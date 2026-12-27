package com.gromozeka.domain.model

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class UserIdentityTest {
    @Test
    fun `voice speaker identity round trips with a stable key`() {
        val identity: UserIdentity = UserIdentity.VoiceSpeaker(
            voiceSessionId = "session-a",
            speakerId = "speaker-1",
        )

        assertEquals("voice:9:session-a:speaker-1", identity.key)
        assertEquals(identity, Json.decodeFromString<UserIdentity>(Json.encodeToString(identity)))
    }

    @Test
    fun `voice speaker key cannot collide across session and speaker boundaries`() {
        val first = UserIdentity.VoiceSpeaker(voiceSessionId = "a:b", speakerId = "c")
        val second = UserIdentity.VoiceSpeaker(voiceSessionId = "a", speakerId = "b:c")

        assertNotEquals(first.key, second.key)
    }

    @Test
    fun `voice speaker identity rejects invalid identifiers`() {
        for ((sessionId, speakerId) in listOf(
            "" to "speaker",
            "session" to "",
            "x".repeat(UserIdentity.VoiceSpeaker.MAX_VOICE_SESSION_ID_LENGTH + 1) to "speaker",
            "session" to "x".repeat(UserIdentity.VoiceSpeaker.MAX_SPEAKER_ID_LENGTH + 1),
            "session\u0000" to "speaker",
            "session" to "speaker\u0000",
        )) {
            assertFailsWith<IllegalArgumentException> {
                UserIdentity.VoiceSpeaker(sessionId, speakerId)
            }
        }
    }
}
