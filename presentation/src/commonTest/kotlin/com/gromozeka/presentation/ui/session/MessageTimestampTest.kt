package com.gromozeka.presentation.ui.session

import com.gromozeka.presentation.services.translation.data.Translation
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class MessageTimestampTest {
    private val english = Translation.builtIn.getValue("en")
    private val jerusalem = TimeZone.of("Asia/Jerusalem")

    @Test
    fun localDayAndTimeFollowTheViewingDeviceZone() {
        val createdAt = Instant.parse("2026-12-24T22:03:04Z")
        val now = Instant.parse("2026-12-25T00:05:04Z")

        assertEquals(
            MessageTimestamp("00:03", "2 hours ago", "2026-12-25 00:03:04 (UTC+02:00)"),
            formatMessageTimestamp(createdAt, now, jerusalem, english),
        )
        assertEquals(
            MessageTimestamp("2026-12-24 22:03", "2 hours ago", "2026-12-24 22:03:04 (UTC)"),
            formatMessageTimestamp(createdAt, now, TimeZone.UTC, english),
        )
    }

    @Test
    fun olderMessagesShowTheirDateAndKeepTheirRelativeAge() {
        val createdAt = Instant.parse("2026-12-15T15:41:00Z")
        val now = Instant.parse("2026-12-25T15:41:00Z")

        assertEquals(
            MessageTimestamp("2026-12-15 17:41", "10 дней назад", "2026-12-15 17:41:00 (UTC+02:00)"),
            formatMessageTimestamp(createdAt, now, jerusalem, Translation.builtIn.getValue("ru")),
        )
    }

    @Test
    fun theExactTimeDistinguishesRepeatedLocalHours() {
        val now = Instant.parse("2026-11-01T08:00:00Z")
        val newYork = TimeZone.of("America/New_York")
        val summerTime = formatMessageTimestamp(Instant.parse("2026-11-01T05:30:00Z"), now, newYork, english)
        val standardTime = formatMessageTimestamp(Instant.parse("2026-11-01T06:30:00Z"), now, newYork, english)

        assertEquals("01:30", summerTime.localTime)
        assertEquals(summerTime.localTime, standardTime.localTime)
        assertEquals("2026-11-01 01:30:00 (UTC-04:00)", summerTime.exactTime)
        assertEquals("2026-11-01 01:30:00 (UTC-05:00)", standardTime.exactTime)
    }

    @Test
    fun aClockSkewDoesNotProduceNegativeAge() {
        val createdAt = Instant.parse("2026-12-25T10:04:04Z")
        val now = Instant.parse("2026-12-25T10:03:04Z")
        assertEquals("now", formatMessageTimestamp(createdAt, now, jerusalem, english).age)
    }
}
