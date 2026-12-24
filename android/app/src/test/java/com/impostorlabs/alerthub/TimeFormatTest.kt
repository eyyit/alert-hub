package com.impostorlabs.alerthub

import com.impostorlabs.alerthub.util.SnoozePreset
import com.impostorlabs.alerthub.util.TimeFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class TimeFormatTest {
    private val eastern = ZoneId.of("America/New_York")

    @Test
    fun formats12HourAmPmNever24Hour() {
        val morning = ZonedDateTime.of(2026, 12, 23, 9, 5, 0, 0, eastern).toEpochSecond()
        val afternoon = ZonedDateTime.of(2026, 12, 23, 14, 41, 0, 0, eastern).toEpochSecond()
        val night = ZonedDateTime.of(2026, 12, 23, 21, 0, 0, 0, eastern).toEpochSecond()
        val midnight = ZonedDateTime.of(2026, 12, 23, 0, 15, 0, 0, eastern).toEpochSecond()

        assertEquals("9:05 AM", TimeFormat.formatTime12h(morning, eastern))
        assertEquals("2:41 PM", TimeFormat.formatTime12h(afternoon, eastern))
        assertEquals("9:00 PM", TimeFormat.formatTime12h(night, eastern))
        assertEquals("12:15 AM", TimeFormat.formatTime12h(midnight, eastern))
    }

    @Test
    fun formatsDateTimeRelativeToNow() {
        val now = ZonedDateTime.of(2026, 12, 23, 15, 0, 0, 0, eastern).toEpochSecond()
        val today = ZonedDateTime.of(2026, 12, 23, 14, 41, 0, 0, eastern).toEpochSecond()
        val yesterday = ZonedDateTime.of(2026, 12, 22, 21, 0, 0, 0, eastern).toEpochSecond()
        val older = ZonedDateTime.of(2026, 12, 10, 8, 30, 0, 0, eastern).toEpochSecond()

        assertEquals("Today 2:41 PM", TimeFormat.formatDateTime12h(today, now, eastern))
        assertEquals("Yesterday 9:00 PM", TimeFormat.formatDateTime12h(yesterday, now, eastern))
        assertEquals("Dec 10, 8:30 AM", TimeFormat.formatDateTime12h(older, now, eastern))
    }

    @Test
    fun formatsDurationsAndRelativeTimes() {
        assertEquals("0s", TimeFormat.formatDuration(-5))
        assertEquals("45s", TimeFormat.formatDuration(45))
        assertEquals("12m", TimeFormat.formatDuration(720))
        assertEquals("2h", TimeFormat.formatDuration(7200))
        assertEquals("2h 15m", TimeFormat.formatDuration(8100))
        assertEquals("3d 4h", TimeFormat.formatDuration((3 * 24 + 4) * 3600L))

        val now = 1_766_500_000L
        assertEquals("Just now", TimeFormat.formatRelativeTime(now - 20L, now))
        assertEquals("5m ago", TimeFormat.formatRelativeTime(now - 300L, now))
        assertEquals("in 1h", TimeFormat.formatRelativeTime(now + 3600L, now))
    }

    @Test
    fun computesSnoozePresetsCorrectly() {
        val afternoon = ZonedDateTime.of(2026, 12, 23, 15, 0, 0, 0, eastern).toEpochSecond()
        assertEquals(30, TimeFormat.computeSnoozePresetMinutes(SnoozePreset.MINUTES_30, afternoon, eastern))
        assertEquals(60, TimeFormat.computeSnoozePresetMinutes(SnoozePreset.HOURS_1, afternoon, eastern))
        assertEquals(120, TimeFormat.computeSnoozePresetMinutes(SnoozePreset.HOURS_2, afternoon, eastern))
        assertEquals(300, TimeFormat.computeSnoozePresetMinutes(SnoozePreset.TONIGHT_8PM, afternoon, eastern))
        assertEquals(1020, TimeFormat.computeSnoozePresetMinutes(SnoozePreset.TOMORROW_8AM, afternoon, eastern))

        val lateNight = ZonedDateTime.of(2026, 12, 23, 21, 0, 0, 0, eastern).toEpochSecond()
        assertEquals(1380, TimeFormat.computeSnoozePresetMinutes(SnoozePreset.TONIGHT_8PM, lateNight, eastern))
    }

    @Test
    fun stripsEmDashesCleanly() {
        val emDash = 0x2014.toChar().toString()
        val cleaned = TimeFormat.stripEmDashes("Not Paired${emDash}Tap to Setup")
        assertFalse(cleaned.contains(emDash))
        assertEquals("Not Paired - Tap to Setup", cleaned)
    }
}
