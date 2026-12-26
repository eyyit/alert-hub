package com.impostorlabs.alerthub.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.impostorlabs.alerthub.data.AlertDatabaseHelper
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.HubApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val eventId = intent.getStringExtra(NotificationHelper.EXTRA_EVENT_ID).orEmpty()
        val dedupKey = intent.getStringExtra(NotificationHelper.EXTRA_DEDUP_KEY).orEmpty()
        val channelId = intent.getStringExtra(NotificationHelper.EXTRA_CHANNEL_ID).orEmpty()
        if (action == NotificationHelper.ACTION_CLEAR_CHANNEL) {
            if (channelId.isBlank()) return
        } else if (eventId.isBlank() && dedupKey.isBlank()) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prefs = AppPrefs(appContext)
                val db = AlertDatabaseHelper(appContext)
                val apiClient = HubApiClient(prefs)
                val now = System.currentTimeMillis() / 1000L

                when (action) {
                    NotificationHelper.ACTION_CLEAR_CHANNEL -> {
                        NotificationHelper.cancelChannelNotification(appContext, db, channelId)
                    }
                    NotificationHelper.ACTION_ACK -> {
                        if (dedupKey.isNotBlank()) {
                            db.updateEventState(dedupKey, state = "acked", ackedAt = now, updatedAt = now)
                            NotificationHelper.cancelEventNotification(appContext, db, dedupKey)
                        }
                        if (eventId.isNotBlank() && prefs.isPaired()) {
                            apiClient.sendEventAction(eventId, "ack")
                        }
                    }
                    NotificationHelper.ACTION_SNOOZE_1H -> {
                        if (dedupKey.isNotBlank()) {
                            db.updateEventState(
                                dedupKey,
                                state = "snoozed",
                                snoozedUntil = now + 3600L,
                                updatedAt = now
                            )
                            NotificationHelper.cancelEventNotification(appContext, db, dedupKey)
                        }
                        if (eventId.isNotBlank() && prefs.isPaired()) {
                            apiClient.sendEventAction(eventId, "snooze", snoozeMinutes = 60)
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
