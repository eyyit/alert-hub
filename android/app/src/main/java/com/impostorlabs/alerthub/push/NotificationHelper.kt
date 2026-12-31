package com.impostorlabs.alerthub.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.impostorlabs.alerthub.R
import com.impostorlabs.alerthub.data.AlertDatabaseHelper
import com.impostorlabs.alerthub.data.AlertEvent
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.HubApiClient
import com.impostorlabs.alerthub.ui.MainActivity
import com.impostorlabs.alerthub.util.BatteryTelemetry
import com.impostorlabs.alerthub.util.DeviceTelemetry
import com.impostorlabs.alerthub.util.TimeFormat
import java.time.Instant

object NotificationHelper {
    const val WATCHDOG_CHANNEL_ID = "home_alerts_watchdog"
    const val WATCHDOG_NOTIF_ID = 100

    const val ACTION_ACK = "com.impostorlabs.alerthub.ACTION_ACK"
    const val ACTION_SNOOZE_1H = "com.impostorlabs.alerthub.ACTION_SNOOZE_1H"
    const val ACTION_OPEN_TASK = "com.impostorlabs.alerthub.ACTION_OPEN_TASK"
    const val ACTION_CLEAR_CHANNEL = "com.impostorlabs.alerthub.ACTION_CLEAR_CHANNEL"

    const val EXTRA_EVENT_ID = "extra_event_id"
    const val EXTRA_DEDUP_KEY = "extra_dedup_key"
    const val EXTRA_NOTIF_ID = "extra_notif_id"
    const val EXTRA_CHANNEL_ID = "extra_channel_id"
    const val EXTRA_OPEN_TASK_INTENT = "open_task_intent"
    const val EXTRA_OPEN_EVENT_ID = "open_event_id"

    fun importanceForTier(channelId: String, tier: String): Int {
        if (channelId == WATCHDOG_CHANNEL_ID) return NotificationManager.IMPORTANCE_HIGH
        val normalized = tier.lowercase().trim()
        return when {
            normalized == "urgent" -> NotificationManager.IMPORTANCE_HIGH
            normalized.startsWith("active") -> NotificationManager.IMPORTANCE_DEFAULT
            else -> NotificationManager.IMPORTANCE_LOW
        }
    }

    fun shouldPostToShade(tier: String, postSilentTicks: Boolean = false): Boolean {
        val normalized = tier.lowercase().trim()
        if (normalized == "silent_tick" || normalized == "email_todo_ping") {
            return postSilentTicks
        }
        return true
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun ensureChannel(
        context: Context,
        channelId: String,
        channelLabel: String,
        tier: String
    ): NotificationChannel {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val importance = importanceForTier(channelId, tier)
        val safeName = channelLabel.ifBlank { channelId }
        val channel = NotificationChannel(channelId, safeName, importance).apply {
            description = "Alert Hub notifications for $safeName"
            setShowBadge(importance >= NotificationManager.IMPORTANCE_DEFAULT)
            if (importance >= NotificationManager.IMPORTANCE_HIGH) {
                enableVibration(true)
                enableLights(true)
                lightColor = Color.parseColor("#dc2626")
            }
        }
        nm.createNotificationChannel(channel)
        return channel
    }

    fun showEventNotification(
        context: Context,
        db: AlertDatabaseHelper,
        event: AlertEvent,
        postSilentTicks: Boolean = false,
        groupMode: String = "individual"
    ): Int? {
        if (!shouldPostToShade(event.tier, postSilentTicks)) {
            return null
        }
        if (!hasNotificationPermission(context)) {
            return null
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(context, event.channelId, event.channelLabel, event.tier)

        if (groupMode.equals("chat", ignoreCase = true)) {
            return showChatGroupedNotification(context, nm, db, event)
        }

        val notifId = db.getOrCreateNotifId(event.dedupKey)
        val accentColor = accentColorForSeverity(context, event.severity, event.state)

        val contentIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_EVENT_ID, event.eventId)
            putExtra(EXTRA_DEDUP_KEY, event.dedupKey)
        }
        val contentPi = PendingIntent.getActivity(
            context,
            notifId * 10,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val snoozeIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = ACTION_SNOOZE_1H
            putExtra(EXTRA_EVENT_ID, event.eventId)
            putExtra(EXTRA_DEDUP_KEY, event.dedupKey)
            putExtra(EXTRA_NOTIF_ID, notifId)
        }
        val snoozePi = PendingIntent.getBroadcast(
            context,
            notifId * 10 + 1,
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Trampoline through MainActivity so Google Tasks intent works reliably on Android 12+.
        val taskIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_TASK
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TASK_INTENT, true)
            putExtra(EXTRA_EVENT_ID, event.eventId)
            putExtra(EXTRA_DEDUP_KEY, event.dedupKey)
            putExtra(EXTRA_NOTIF_ID, notifId)
        }
        val taskPi = PendingIntent.getActivity(
            context,
            notifId * 10 + 2,
            taskIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val ackIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = ACTION_ACK
            putExtra(EXTRA_EVENT_ID, event.eventId)
            putExtra(EXTRA_DEDUP_KEY, event.dedupKey)
            putExtra(EXTRA_NOTIF_ID, notifId)
        }
        val ackPi = PendingIntent.getBroadcast(
            context,
            notifId * 10 + 3,
            ackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val headerTitle = buildShadeHeader(event)
        val messageBody = TimeFormat.stripEmDashes(event.title.trim())
        val expandedText = buildShadeExpanded(event)

        val isUrgent = event.tier.equals("urgent", ignoreCase = true)
        val priority = if (isUrgent) {
            NotificationCompat.PRIORITY_HIGH
        } else {
            NotificationCompat.PRIORITY_DEFAULT
        }
        val category = if (isUrgent) {
            NotificationCompat.CATEGORY_ALARM
        } else {
            NotificationCompat.CATEGORY_STATUS
        }

        val notification = NotificationCompat.Builder(context, event.channelId)
            .setSmallIcon(R.drawable.ic_stat_home_alerts)
            .setColor(accentColor)
            .setContentTitle(headerTitle)
            .setContentText(messageBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expandedText))
            .setContentIntent(contentPi)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setPriority(priority)
            .setCategory(category)
            .addAction(R.drawable.ic_snooze, context.getString(R.string.action_snooze_1h), snoozePi)
            .addAction(R.drawable.ic_task, context.getString(R.string.action_task), taskPi)
            .addAction(R.drawable.ic_check, context.getString(R.string.action_ack), ackPi)
            .build()

        nm.notify(notifId, notification)
        return notifId
    }

    private fun showChatGroupedNotification(
        context: Context,
        nm: NotificationManager,
        db: AlertDatabaseHelper,
        event: AlertEvent
    ): Int {
        val channelKey = "channel:${event.channelId}"
        val notifId = db.getOrCreateNotifId(channelKey)
        val accentColor = accentColorForSeverity(context, event.severity, event.state)
        val headerTitle = TimeFormat.stripEmDashes(event.channelLabel.trim()).ifEmpty { "Alert Hub" }
        val latestLine = TimeFormat.stripEmDashes(event.title.trim()).ifEmpty { headerTitle }

        val prefs = AppPrefs(context)
        val lines = prefs.appendChatNotificationLine(event.channelId, latestLine)

        val contentIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CHANNEL_ID, event.channelId)
            putExtra(EXTRA_OPEN_EVENT_ID, event.eventId)
        }
        val contentPi = PendingIntent.getActivity(
            context,
            notifId * 10,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val clearIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = ACTION_CLEAR_CHANNEL
            putExtra(EXTRA_CHANNEL_ID, event.channelId)
            putExtra(EXTRA_NOTIF_ID, notifId)
        }
        val clearPi = PendingIntent.getBroadcast(
            context,
            notifId * 10 + 4,
            clearIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val inbox = NotificationCompat.InboxStyle().setBigContentTitle(headerTitle)
        val visible = if (lines.size > 5) lines.takeLast(5) else lines
        for (line in visible) {
            inbox.addLine(line)
        }
        if (lines.size > 5) {
            inbox.setSummaryText("+${lines.size - 5} more")
        } else if (lines.size > 1) {
            inbox.setSummaryText("${lines.size} messages")
        }

        val notification = NotificationCompat.Builder(context, event.channelId)
            .setSmallIcon(R.drawable.ic_stat_home_alerts)
            .setColor(accentColor)
            .setContentTitle(headerTitle)
            .setContentText(latestLine)
            .setNumber(lines.size)
            .setStyle(inbox)
            .setContentIntent(contentPi)
            .setDeleteIntent(clearPi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .addAction(R.drawable.ic_check, context.getString(R.string.action_ack_all), clearPi)
            .build()

        nm.notify(notifId, notification)
        return notifId
    }

    fun cancelChannelNotification(
        context: Context,
        db: AlertDatabaseHelper,
        channelId: String
    ): Boolean {
        val channelKey = "channel:$channelId"
        AppPrefs(context).clearChatNotificationLines(channelId)
        val notifId = db.getNotifId(channelKey) ?: return false
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(notifId)
        db.markNotifCleared(channelKey)
        return true
    }

    internal fun buildShadeHeader(event: AlertEvent): String {
        val label = TimeFormat.stripEmDashes(event.channelLabel.trim())
        val host = TimeFormat.stripEmDashes(event.host.trim())
        if (label.isEmpty()) {
            return TimeFormat.stripEmDashes(event.title.trim()).ifEmpty { "Alert Hub" }
        }
        if (host.isNotEmpty() && !label.contains(host, ignoreCase = true)) {
            return "$label · $host"
        }
        return label
    }

    internal fun buildShadeExpanded(event: AlertEvent): String {
        val title = TimeFormat.stripEmDashes(event.title.trim())
        val output = TimeFormat.stripEmDashes(event.output.trim())
        if (output.isEmpty() || output.equals(title, ignoreCase = true)) {
            return title
        }
        if (title.isEmpty()) return output.take(400)
        return "$title\n${output.take(400)}"
    }

    fun cancelEventNotification(
        context: Context,
        db: AlertDatabaseHelper,
        dedupKey: String
    ): Boolean {
        val notifId = db.getNotifId(dedupKey) ?: return false
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(notifId)
        db.markNotifCleared(dedupKey)
        return true
    }

    fun showWatchdogUnreachableNotification(context: Context, serverUrl: String) {
        if (!hasNotificationPermission(context)) return
        ensureChannel(
            context,
            WATCHDOG_CHANNEL_ID,
            context.getString(R.string.watchdog_channel_name),
            "urgent"
        )
        val host = try {
            Uri.parse(serverUrl).host.orEmpty().ifBlank { serverUrl }
        } catch (_: Throwable) {
            serverUrl
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            WATCHDOG_NOTIF_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, WATCHDOG_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_home_alerts)
            .setColor(ContextCompat.getColor(context, R.color.rail_critical))
            .setContentTitle(context.getString(R.string.watchdog_notif_title))
            .setContentText(context.getString(R.string.watchdog_notif_body, host))
            .setContentIntent(pi)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(WATCHDOG_NOTIF_ID, notif)
    }

    fun cancelWatchdogUnreachableNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(WATCHDOG_NOTIF_ID)
    }

    fun parseFcmEvent(
        data: Map<String, String>,
        nowSeconds: Long = System.currentTimeMillis() / 1000L
    ): AlertEvent {
        val eventId = data["event_id"].orEmpty().trim()
        val incidentId = data["incident_id"].orEmpty().trim().ifBlank { eventId }
        val dedupKey = data["dedup_key"].orEmpty().trim().ifBlank { incidentId }.ifBlank { eventId }
        val occurredAt = parseEpoch(data["occurred_at"], fallback = nowSeconds)
        val channelId = data["channel_id"].orEmpty().trim().ifBlank { "general" }
        val channelLabel = data["channel_label"].orEmpty().trim().ifBlank { channelId }
        val rawState = data["state"].orEmpty().trim().lowercase()
        val pushAction = data["push_action"].orEmpty().trim().lowercase()
        val resolvedState = when {
            pushAction == "cancel" || rawState == "resolved" -> "resolved"
            pushAction == "tick" -> "tick"
            rawState.isNotBlank() -> rawState
            else -> "active"
        }
        return AlertEvent(
            eventId = eventId.ifBlank { dedupKey },
            incidentId = incidentId.ifBlank { dedupKey },
            dedupKey = dedupKey.ifBlank { "event_$nowSeconds" },
            channelId = channelId,
            channelLabel = channelLabel,
            tier = data["tier"].orEmpty().trim().ifBlank { "active" },
            severity = data["severity"].orEmpty().trim().lowercase().ifBlank { "info" },
            state = resolvedState,
            title = data["title"].orEmpty().trim().ifBlank { "Home Alert" },
            subtitle = data["subtitle"].orEmpty().trim(),
            host = data["host"].orEmpty().trim(),
            output = data["output"].orEmpty(),
            deepLinkUrl = data["deep_link_url"].orEmpty().trim(),
            occurredAt = occurredAt,
            updatedAt = nowSeconds,
            resolvedAt = if (resolvedState == "resolved") nowSeconds else null
        )
    }

    fun handleFcmDataPayload(
        context: Context,
        data: Map<String, String>,
        db: AlertDatabaseHelper,
        prefs: AppPrefs,
        apiClient: HubApiClient,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
        receiptSender: (eventId: String, telemetry: BatteryTelemetry, clientAction: String) -> Unit =
            { eventId, telemetry, clientAction ->
                apiClient.sendReceipt(eventId, telemetry, clientAction)
            }
    ): String {
        if (data.isEmpty()) return "ignored"
        if (prefs.hubUnreachable || prefs.healthConsecutiveFailures > 0) {
            prefs.healthConsecutiveFailures = 0
            prefs.hubUnreachable = false
            prefs.lastHealthOk = true
            prefs.lastHealthCheckAt = nowSeconds
            cancelWatchdogUnreachableNotification(context)
            ServerWatchdogWorker.cancelRecoveryCheck(context)
        }
        val pushAction = data["push_action"].orEmpty().trim().lowercase()
        val incomingState = data["state"].orEmpty().trim().lowercase()
        val groupMode = data["group_mode"].orEmpty().trim().lowercase().ifBlank { "individual" }
        val event = parseFcmEvent(data, nowSeconds)
        val telemetry = DeviceTelemetry.collect(context)

        val clientAction = when {
            pushAction == "cancel" || incomingState == "resolved" -> {
                val updated = db.updateEventState(
                    dedupKey = event.dedupKey,
                    state = "resolved",
                    resolvedAt = nowSeconds,
                    updatedAt = nowSeconds
                )
                if (!updated) {
                    db.upsertEvent(event.copy(state = "resolved", resolvedAt = nowSeconds))
                }
                cancelEventNotification(context, db, event.dedupKey)
                "auto_cleared"
            }
            pushAction == "tick" -> {
                db.upsertEvent(event.copy(state = "tick"))
                if (prefs.postSilentTicksToShade) {
                    showEventNotification(context, db, event, postSilentTicks = true, groupMode = groupMode)
                }
                "tick_stored"
            }
            else -> {
                db.upsertEvent(event)
                showEventNotification(
                    context,
                    db,
                    event,
                    postSilentTicks = prefs.postSilentTicksToShade,
                    groupMode = groupMode
                )
                "displayed"
            }
        }

        if (event.eventId.isNotBlank()) {
            receiptSender(event.eventId, telemetry, clientAction)
        }
        return clientAction
    }

    private fun parseEpoch(raw: String?, fallback: Long): Long {
        if (raw.isNullOrBlank()) return fallback
        val trimmed = raw.trim()
        trimmed.toLongOrNull()?.let { value ->
            return if (value > 10_000_000_000L) value / 1000L else value
        }
        return try {
            Instant.parse(trimmed).epochSecond
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun accentColorForSeverity(context: Context, severity: String, state: String): Int {
        val colorRes = when {
            state == "resolved" || severity == "recovery" || severity == "ok" -> R.color.rail_recovery
            severity == "critical" -> R.color.rail_critical
            severity == "warning" -> R.color.rail_warning
            severity == "unknown" -> R.color.rail_unknown
            state == "tick" || severity == "tick" -> R.color.rail_tick
            else -> R.color.rail_tick
        }
        return ContextCompat.getColor(context, colorRes)
    }
}
