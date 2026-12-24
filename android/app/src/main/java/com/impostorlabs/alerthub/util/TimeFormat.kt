package com.impostorlabs.alerthub.util

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class SnoozePreset(val label: String) {
    MINUTES_30("30m"),
    HOURS_1("1h"),
    HOURS_2("2h"),
    TONIGHT_8PM("Tonight 8:00 PM"),
    TOMORROW_8AM("Tomorrow 8:00 AM")
}

object TimeFormat {
    private val TIME_12H_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val MONTH_DAY_TIME_12H_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US)
    private val YEAR_MONTH_DAY_TIME_12H_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a", Locale.US)

    fun formatTime12h(
        epochSeconds: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        if (epochSeconds <= 0L) return ""
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), zoneId)
        return zdt.format(TIME_12H_FMT)
    }

    fun formatDateTime12h(
        epochSeconds: Long,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        if (epochSeconds <= 0L) return ""
        val target = ZonedDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), zoneId)
        val now = ZonedDateTime.ofInstant(Instant.ofEpochSecond(nowSeconds), zoneId)
        val targetDate: LocalDate = target.toLocalDate()
        val nowDate: LocalDate = now.toLocalDate()
        val timePart = target.format(TIME_12H_FMT)
        return when {
            targetDate == nowDate -> "Today $timePart"
            targetDate == nowDate.minusDays(1) -> "Yesterday $timePart"
            targetDate == nowDate.plusDays(1) -> "Tomorrow $timePart"
            target.year == now.year -> target.format(MONTH_DAY_TIME_12H_FMT)
            else -> target.format(YEAR_MONTH_DAY_TIME_12H_FMT)
        }
    }

    fun formatDuration(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        if (safe < 60L) return "${safe}s"
        val minutes = safe / 60L
        if (minutes < 60L) return "${minutes}m"
        val hours = minutes / 60L
        val remMinutes = minutes % 60L
        if (hours < 24L) {
            return if (remMinutes == 0L) "${hours}h" else "${hours}h ${remMinutes}m"
        }
        val days = hours / 24L
        val remHours = hours % 24L
        return if (remHours == 0L) "${days}d" else "${days}d ${remHours}h"
    }

    fun formatRelativeTime(
        epochSeconds: Long,
        nowSeconds: Long = System.currentTimeMillis() / 1000L
    ): String {
        if (epochSeconds <= 0L) return ""
        val diff = nowSeconds - epochSeconds
        if (diff < 0L) {
            return "in ${formatDuration(-diff)}"
        }
        if (diff < 45L) return "Just now"
        return "${formatDuration(diff)} ago"
    }

    fun computeSnoozePresetMinutes(
        preset: SnoozePreset,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Int {
        val now = ZonedDateTime.ofInstant(Instant.ofEpochSecond(nowEpochSeconds), zoneId)
        return when (preset) {
            SnoozePreset.MINUTES_30 -> 30
            SnoozePreset.HOURS_1 -> 60
            SnoozePreset.HOURS_2 -> 120
            SnoozePreset.TONIGHT_8PM -> {
                val tonight = ZonedDateTime.of(now.toLocalDate(), LocalTime.of(20, 0), zoneId)
                val target = if (tonight.isAfter(now.plusMinutes(5))) {
                    tonight
                } else {
                    tonight.plusDays(1)
                }
                Duration.between(now, target).toMinutes().toInt().coerceAtLeast(15)
            }
            SnoozePreset.TOMORROW_8AM -> {
                val tomorrow = ZonedDateTime.of(
                    now.toLocalDate().plusDays(1),
                    LocalTime.of(8, 0),
                    zoneId
                )
                Duration.between(now, tomorrow).toMinutes().toInt().coerceAtLeast(15)
            }
        }
    }

    fun stripEmDashes(input: String): String {
        val emDash = 0x2014.toChar().toString()
        return input.replace(emDash, " - ").replace("  -  ", " - ")
    }
}
