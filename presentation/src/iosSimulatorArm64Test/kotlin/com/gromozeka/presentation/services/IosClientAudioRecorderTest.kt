package com.gromozeka.presentation.services

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosClientAudioRecorderTest {
    @Test
    fun `iOS recorder exposes streaming PCM capture`() {
        val recorder = IosClientAudioRecorder()

        assertTrue(recorder.supportsStreamingAudioChunks)
        assertNull(recorder.streamingUnavailableReason)
    }
}
