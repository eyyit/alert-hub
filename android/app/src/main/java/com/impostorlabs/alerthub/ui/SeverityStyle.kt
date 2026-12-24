package com.impostorlabs.alerthub.ui

import com.impostorlabs.alerthub.R

data class SeverityStyle(
    val label: String,
    val railColorRes: Int,
    val badgeBgColorRes: Int,
    val badgeTextColorRes: Int
)

object SeverityStyles {
    fun forEvent(severity: String, state: String): SeverityStyle {
        val sev = severity.lowercase().trim()
        val st = state.lowercase().trim()
        return when {
            st == "resolved" || sev == "recovery" || sev == "ok" -> SeverityStyle(
                label = if (st == "resolved") "RESOLVED" else "RECOVERY",
                railColorRes = R.color.rail_recovery,
                badgeBgColorRes = R.color.status_ok_bg,
                badgeTextColorRes = R.color.status_ok_fg
            )
            sev == "critical" -> SeverityStyle(
                label = "CRITICAL",
                railColorRes = R.color.rail_critical,
                badgeBgColorRes = R.color.rail_critical,
                badgeTextColorRes = R.color.white
            )
            sev == "warning" -> SeverityStyle(
                label = "WARNING",
                railColorRes = R.color.rail_warning,
                badgeBgColorRes = R.color.rail_warning,
                badgeTextColorRes = R.color.white
            )
            sev == "unknown" -> SeverityStyle(
                label = "UNKNOWN",
                railColorRes = R.color.rail_unknown,
                badgeBgColorRes = R.color.status_unknown_bg,
                badgeTextColorRes = R.color.status_unknown_fg
            )
            st == "tick" || sev == "tick" -> SeverityStyle(
                label = "TICK",
                railColorRes = R.color.rail_tick,
                badgeBgColorRes = R.color.status_info_bg,
                badgeTextColorRes = R.color.status_info_fg
            )
            else -> SeverityStyle(
                label = sev.uppercase().ifBlank { "INFO" },
                railColorRes = R.color.rail_tick,
                badgeBgColorRes = R.color.status_info_bg,
                badgeTextColorRes = R.color.status_info_fg
            )
        }
    }
}
