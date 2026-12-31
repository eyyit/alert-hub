package com.impostorlabs.alerthub.data

enum class SwipeAction(
    val prefValue: String,
    val label: String,
    val shortLabel: String
) {
    ACKNOWLEDGE("acknowledge", "Acknowledge", "Ack"),
    GOOGLE_TASK("google_task", "-> Google Task", "-> Task"),
    SNOOZE_1H("snooze_1h", "Snooze 1h", "Snooze 1h"),
    SILENCE_30M("silence_30m", "Silence 30m", "Silence"),
    DISABLED("disabled", "Disabled", "Off");

    companion object {
        fun fromPref(value: String?, default: SwipeAction = DISABLED): SwipeAction {
            if (value.isNullOrBlank()) return default
            return entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) } ?: default
        }

        fun fromLabel(label: String?): SwipeAction? {
            if (label.isNullOrBlank()) return null
            return entries.firstOrNull { it.label == label }
        }
    }
}

data class FirebaseConfig(
    val projectId: String,
    val appId: String,
    val apiKey: String,
    val senderId: String
) {
    fun isValid(): Boolean {
        return projectId.isNotBlank() &&
            appId.isNotBlank() &&
            apiKey.isNotBlank() &&
            senderId.isNotBlank()
    }
}

data class AlertChannel(
    val id: String,
    val label: String,
    val tier: String,
    val activeCount: Int,
    val tickCount7d: Int,
    val mutedUntil: Long? = null
)

data class AlertEvent(
    val eventId: String,
    val incidentId: String,
    val dedupKey: String,
    val channelId: String,
    val channelLabel: String,
    val tier: String,
    val severity: String,
    val state: String,
    val title: String,
    val subtitle: String,
    val host: String,
    val output: String,
    val deepLinkUrl: String,
    val occurredAt: Long,
    val updatedAt: Long,
    val snoozedUntil: Long? = null,
    val resolvedAt: Long? = null,
    val ackedAt: Long? = null,
    val plainBody: String = "",
    val htmlBody: String = "",
    val detailsJson: String = "{}",
    val timelineJson: String = "[]"
)

data class TimelineEntry(
    val epochSeconds: Long,
    val label: String,
    val detail: String
)

data class HealthResponse(
    val ok: Boolean,
    val serverTime: Long,
    val mode: String,
    val fcmConfigured: Boolean,
    val tasksApiConfigured: Boolean
)

data class PairResponse(
    val ok: Boolean,
    val deviceId: String,
    val deviceToken: String,
    val serverUrl: String,
    val firebaseConfig: FirebaseConfig?
)

data class SyncResponse(
    val ok: Boolean,
    val serverTime: Long,
    val firebaseConfig: FirebaseConfig?,
    val mobileConfigAllowed: Boolean = false,
    val channels: List<AlertChannel>,
    val active: List<AlertEvent>,
    val snoozed: List<AlertEvent>,
    val ticks: List<AlertEvent>
)

data class ChannelConfig(
    val id: String,
    val label: String,
    val tier: String,
    val groupMode: String = "individual",
    val fallbackMode: String = "inherit"
)

data class RoutingRule(
    val id: String,
    val description: String = "",
    val enabled: Boolean = true,
    val sources: List<String> = emptyList(),
    val pattern: String = "",
    val states: List<String> = emptyList(),
    val severities: List<String> = emptyList(),
    val tier: String = "active_warning",
    val channel: String = "{source}",
    val flapHoldSec: Int = 0,
    val autoClearPollSec: Int = 0,
    val recipients: List<String> = emptyList()
)

data class RoutingConfig(
    val mode: String = "parallel_shadow",
    val receiptAckTimeoutSec: Int = 45,
    val fallbackEmailEnabled: Boolean = true,
    val mobileConfigEnabled: Boolean = false,
    val channels: MutableMap<String, ChannelConfig> = linkedMapOf(),
    val rules: MutableList<RoutingRule> = mutableListOf()
)

data class RecipientSummary(
    val key: String,
    val kind: String,
    val label: String,
    val targetMasked: String
)

data class HubConfigResponse(
    val ok: Boolean,
    val serverTime: Long,
    val mode: String,
    val routing: RoutingConfig,
    val channels: List<AlertChannel>,
    val recipients: List<RecipientSummary>,
    val fcmConfigured: Boolean,
    val tasksApiConfigured: Boolean
)

data class ConfigSaveResponse(
    val ok: Boolean,
    val mode: String,
    val routing: RoutingConfig,
    val diff: String
)

data class RuleMatchResult(
    val title: String,
    val source: String,
    val ruleId: String,
    val channelId: String,
    val tier: String,
    val flapHoldSec: Int,
    val autoClearPollSec: Int
)

data class MuteChannelResponse(
    val ok: Boolean,
    val channelId: String,
    val mutedUntil: Long
)

data class TestPushResponse(
    val ok: Boolean,
    val disposition: String,
    val channelId: String,
    val tier: String
)

data class ActionResponse(
    val ok: Boolean,
    val action: String,
    val createdVia: String? = null,
    val taskTitle: String? = null,
    val taskNotes: String? = null,
    val taskId: String? = null,
    val message: String? = null,
    val event: AlertEvent? = null
)

sealed class FeedItem {
    data class SectionHeader(
        val id: String,
        val title: String,
        val count: Int,
        val collapsible: Boolean = false,
        val expanded: Boolean = true,
        val actionLabel: String? = null
    ) : FeedItem()

    data class EventRow(
        val event: AlertEvent,
        val section: String
    ) : FeedItem()

    data class EmptyRow(
        val id: String,
        val message: String
    ) : FeedItem()
}
