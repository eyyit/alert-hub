package com.impostorlabs.alerthub

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import com.impostorlabs.alerthub.data.AlertDatabaseHelper
import com.impostorlabs.alerthub.data.AlertEvent
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.HubApiClient
import com.impostorlabs.alerthub.push.NotificationHelper
import com.impostorlabs.alerthub.push.ServerWatchdogWorker
import com.impostorlabs.alerthub.util.BatteryTelemetry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class AlertStoreAndNotificationTest {
    private lateinit var app: Application
    private lateinit var context: Context
    private lateinit var db: AlertDatabaseHelper
    private lateinit var prefs: AppPrefs
    private lateinit var apiClient: HubApiClient
    private lateinit var nm: NotificationManager

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        context = app
        db = AlertDatabaseHelper(context)
        db.clearAll()
        context.getSharedPreferences(AppPrefs.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPrefs(context)
        apiClient = HubApiClient(prefs)
        nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancelAll()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun assignsPersistentCollisionFreeNotifIds() {
        val id1 = db.getOrCreateNotifId("nagios:host-a:disk")
        val id2 = db.getOrCreateNotifId("nagios:host-b:disk")
        val id1Again = db.getOrCreateNotifId("nagios:host-a:disk")

        assertNotEquals(id1, id2)
        assertEquals(id1, id1Again)
        assertTrue(id1 >= 1000)
        assertTrue(id2 >= 1000)
    }

    @Test
    fun createsDynamicChannelsWithExpectedImportance() {
        val urgent = NotificationHelper.ensureChannel(context, "nagios_crit", "Nagios Critical", "urgent")
        val active = NotificationHelper.ensureChannel(context, "docker_warn", "Docker Warnings", "active_ops")
        val tick = NotificationHelper.ensureChannel(context, "cron_ticks", "Cron Ticks", "silent_tick")

        assertEquals(NotificationManager.IMPORTANCE_HIGH, urgent.importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, active.importance)
        assertEquals(NotificationManager.IMPORTANCE_LOW, tick.importance)
        assertFalse(NotificationHelper.shouldPostToShade("silent_tick"))
        assertFalse(NotificationHelper.shouldPostToShade("email_todo_ping"))
        assertTrue(NotificationHelper.shouldPostToShade("urgent"))
        assertTrue(NotificationHelper.shouldPostToShade("active_ops"))
    }

    @Test
    fun notifyThenCancelAutoClearsNotificationAndSendsTelemetryReceipts() {
        val receipts = mutableListOf<Triple<String, BatteryTelemetry, String>>()
        val notifyPayload = mapOf(
            "event_id" to "evt-101",
            "incident_id" to "inc-55",
            "dedup_key" to "nagios:server:disk",
            "push_action" to "notify",
            "channel_id" to "nagios_urgent",
            "channel_label" to "Nagios Urgent",
            "tier" to "urgent",
            "severity" to "critical",
            "state" to "active",
            "title" to "Root disk 94% on srv-01.example.com",
            "subtitle" to "CRITICAL - 6% free",
            "host" to "srv-01.example.com",
            "output" to "DISK CRITICAL - free space: / 12 GB (6%)",
            "deep_link_url" to "https://nagios.example.com",
            "occurred_at" to "1766500000"
        )

        val notifyAction = NotificationHelper.handleFcmDataPayload(
            context = context,
            data = notifyPayload,
            db = db,
            prefs = prefs,
            apiClient = apiClient,
            nowSeconds = 1_766_500_010L,
            receiptSender = { id, telemetry, action ->
                receipts.add(Triple(id, telemetry, action))
            }
        )

        assertEquals("displayed", notifyAction)
        assertEquals(1, receipts.size)
        assertEquals("evt-101", receipts[0].first)
        assertEquals("displayed", receipts[0].third)
        val json = receipts[0].second.toJson()
        assertTrue(json.has("battery_pct"))
        assertTrue(json.has("power_save_mode"))
        assertTrue(json.has("unrestricted_battery"))

        val notifId = db.getNotifId("nagios:server:disk")
        assertNotNull(notifId)
        assertNotNull(shadowOf(nm).getNotification(notifId!!))

        val cancelPayload = mapOf(
            "event_id" to "evt-102",
            "incident_id" to "inc-55",
            "dedup_key" to "nagios:server:disk",
            "push_action" to "cancel",
            "state" to "resolved",
            "title" to "Root disk recovered"
        )

        val cancelAction = NotificationHelper.handleFcmDataPayload(
            context = context,
            data = cancelPayload,
            db = db,
            prefs = prefs,
            apiClient = apiClient,
            nowSeconds = 1_766_500_300L,
            receiptSender = { id, telemetry, action ->
                receipts.add(Triple(id, telemetry, action))
            }
        )

        assertEquals("auto_cleared", cancelAction)
        assertEquals("evt-102", receipts[1].first)
        assertEquals("auto_cleared", receipts[1].third)
        assertNull(shadowOf(nm).getNotification(notifId))
        val stored = db.getEventByDedupKey("nagios:server:disk")
        assertEquals("resolved", stored?.state)
    }

    @Test
    fun tickStoresLocallyWithoutShadePostAndReportsTickStored() {
        val receipts = mutableListOf<String>()
        val tickPayload = mapOf(
            "event_id" to "evt-tick-1",
            "dedup_key" to "borg:nightly",
            "push_action" to "tick",
            "channel_id" to "backups",
            "channel_label" to "Backups",
            "tier" to "silent_tick",
            "severity" to "tick",
            "state" to "tick",
            "title" to "Borg nightly completed",
            "host" to "srv-01.example.com"
        )

        val action = NotificationHelper.handleFcmDataPayload(
            context = context,
            data = tickPayload,
            db = db,
            prefs = prefs,
            apiClient = apiClient,
            nowSeconds = 1_766_500_500L,
            receiptSender = { _, _, a -> receipts.add(a) }
        )

        assertEquals("tick_stored", action)
        assertEquals(listOf("tick_stored"), receipts)
        assertNull(db.getNotifId("borg:nightly"))
        assertEquals(0, shadowOf(nm).allNotifications.size)
        val stored = db.getEventByDedupKey("borg:nightly")
        assertNotNull(stored)
        assertEquals("tick", stored?.state)
    }

    @Test
    fun optionAShadeUsesChannelHeaderAndFullWidthMessageWithoutSubText() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val playing = AlertEvent(
            eventId = "ev-play-1",
            incidentId = "inc-play-1",
            dedupKey = "playing:1",
            channelId = "playing",
            channelLabel = "Playing",
            tier = "silent_tick",
            severity = "info",
            state = "tick",
            title = "User (1080) Sample Movie 198.51.100.10",
            subtitle = "",
            host = "",
            output = "",
            deepLinkUrl = "",
            occurredAt = 1_766_500_600L,
            updatedAt = 1_766_500_600L
        )
        val notifId = NotificationHelper.showEventNotification(context, db, playing, postSilentTicks = true)
        assertNotNull(notifId)
        val posted = shadowOf(nm).allNotifications.single()
        val extras = posted.extras
        assertEquals("Playing", extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString())
        assertEquals("User (1080) Sample Movie 198.51.100.10", extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString())
        assertNull(extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT))

        val nagios = playing.copy(
            eventId = "ev-nag-1",
            dedupKey = "nagios:host1:PING",
            channelId = "nagios",
            channelLabel = "Nagios",
            tier = "active_autoclear",
            severity = "critical",
            state = "firing",
            title = "PING CRITICAL - Packet loss = 100%",
            host = "host-01",
            output = "RTA = 0.00 ms"
        )
        assertEquals("Nagios · host-01", NotificationHelper.buildShadeHeader(nagios))
        assertEquals("PING CRITICAL - Packet loss = 100%\nRTA = 0.00 ms", NotificationHelper.buildShadeExpanded(nagios))
    }

    @Test
    fun chatGroupedChannelReusesSingleNotificationAndClearsAllInOneShot() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ev1 = AlertEvent(
            eventId = "ev-arr-1",
            incidentId = "inc-arr-1",
            dedupKey = "arr:1",
            channelId = "arr",
            channelLabel = "Arr",
            tier = "silent_tick",
            severity = "info",
            state = "tick",
            title = "Movie Downloaded: Sample One [1080p]",
            subtitle = "",
            host = "",
            output = "",
            deepLinkUrl = "",
            occurredAt = 1_766_500_700L,
            updatedAt = 1_766_500_700L
        )
        val ev2 = ev1.copy(
            eventId = "ev-arr-2",
            incidentId = "inc-arr-2",
            dedupKey = "arr:2",
            title = "Episode Grabbed: Sample Show 2x04 [1080p]"
        )

        val id1 = NotificationHelper.showEventNotification(context, db, ev1, postSilentTicks = true, groupMode = "chat")
        val id2 = NotificationHelper.showEventNotification(context, db, ev2, postSilentTicks = true, groupMode = "chat")
        assertNotNull(id1)
        assertEquals(id1, id2)
        assertEquals(1, shadowOf(nm).allNotifications.size)
        val posted = shadowOf(nm).allNotifications.single()
        assertEquals("Arr", posted.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString())
        assertEquals(2, prefs.getChatNotificationLines("arr").size)
        assertNotNull(posted.deleteIntent)

        assertTrue(NotificationHelper.cancelChannelNotification(context, db, "arr"))
        assertEquals(0, shadowOf(nm).allNotifications.size)
        assertTrue(prefs.getChatNotificationLines("arr").isEmpty())
    }

    @Test
    fun incomingFcmPushAutoClearsWatchdogUnreachableNotification() {
        prefs.hubUnreachable = true
        prefs.healthConsecutiveFailures = 3
        prefs.lastHealthOk = false
        NotificationHelper.showWatchdogUnreachableNotification(context, "https://alerthub.example.com")
        assertNotNull(shadowOf(nm).getNotification(NotificationHelper.WATCHDOG_NOTIF_ID))

        val payload = mapOf(
            "event_id" to "evt-rec-1",
            "dedup_key" to "playing:rec",
            "push_action" to "tick",
            "channel_id" to "playing",
            "channel_label" to "Playing",
            "tier" to "silent_tick",
            "severity" to "info",
            "state" to "tick",
            "title" to "Alex started playing Dune"
        )
        val action = NotificationHelper.handleFcmDataPayload(
            context = context,
            data = payload,
            db = db,
            prefs = prefs,
            apiClient = apiClient,
            nowSeconds = 1_766_501_000L,
            receiptSender = { _, _, _ -> }
        )

        assertEquals("tick_stored", action)
        assertFalse(prefs.hubUnreachable)
        assertEquals(0, prefs.healthConsecutiveFailures)
        assertTrue(prefs.lastHealthOk)
        assertNull(shadowOf(nm).getNotification(NotificationHelper.WATCHDOG_NOTIF_ID))
    }

    @Test
    fun watchdogRecoveryBackoffSchedulesFastThenFallsBackToPeriodic() {
        assertNull(ServerWatchdogWorker.recoveryDelayMinutes(1))
        assertEquals(2L, ServerWatchdogWorker.recoveryDelayMinutes(2))
        assertEquals(5L, ServerWatchdogWorker.recoveryDelayMinutes(3))
        assertEquals(10L, ServerWatchdogWorker.recoveryDelayMinutes(4))
        assertNull(ServerWatchdogWorker.recoveryDelayMinutes(5))
    }
}
