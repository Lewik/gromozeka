package com.gromozeka.presentation.ui.session

import com.gromozeka.presentation.services.translation.data.Translation
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class MessageTimestampDstTest {
    @Test
    fun theExactTimeDistinguishesRepeatedLocalHours() {
        val english = Translation.builtIn.getValue("en")
        val now = Instant.parse("2026-11-01T08:00:00Z")
        val newYork = TimeZone.of("America/New_York")
        val summerTime = formatMessageTimestamp(Instant.parse("2026-11-01T05:30:00Z"), now, newYork, english)
        val standardTime = formatMessageTimestamp(Instant.parse("2026-11-01T06:30:00Z"), now, newYork, english)

        assertEquals("01:30", summerTime.localTime)
        assertEquals(summerTime.localTime, standardTime.localTime)
        assertEquals("2026-11-01 01:30:00 (UTC-04:00)", summerTime.exactTime)
        assertEquals("2026-11-01 01:30:00 (UTC-05:00)", standardTime.exactTime)
    }
}
