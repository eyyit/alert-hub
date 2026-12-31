package com.impostorlabs.alerthub

import android.app.Application
import android.content.Context
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import androidx.recyclerview.widget.RecyclerView
import com.impostorlabs.alerthub.data.AlertDatabaseHelper
import com.impostorlabs.alerthub.data.AlertEvent
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.FeedItem
import com.impostorlabs.alerthub.ui.FeedAdapter
import com.impostorlabs.alerthub.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class AlertFilterTest {
    private lateinit var context: Context
    private lateinit var db: AlertDatabaseHelper

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = AlertDatabaseHelper(context)
        db.clearAll()
        context.getSharedPreferences(AppPrefs.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun sampleEvent(
        dedupKey: String,
        channelId: String = "playing",
        channelLabel: String = "Playing",
        state: String = "tick",
        title: String,
        subtitle: String = "",
        host: String = "",
        output: String = "",
        plainBody: String = "",
        detailsJson: String = "{}",
        occurredAt: Long = 1_766_500_000L
    ): AlertEvent {
        return AlertEvent(
            eventId = "ev-$dedupKey",
            incidentId = "inc-$dedupKey",
            dedupKey = dedupKey,
            channelId = channelId,
            channelLabel = channelLabel,
            tier = if (state == "tick") "silent_tick" else "active_autoclear",
            severity = if (state == "tick") "info" else "warning",
            state = state,
            title = title,
            subtitle = subtitle,
            host = host,
            output = output,
            deepLinkUrl = "",
            occurredAt = occurredAt,
            updatedAt = occurredAt,
            plainBody = plainBody,
            detailsJson = detailsJson
        )
    }

    @Test
    fun filtersPlayingAlertsByUserAndCombinesWithChannel() {
        db.upsertEvents(
            listOf(
                sampleEvent(
                    dedupKey = "play:1",
                    channelId = "playing",
                    channelLabel = "Playing",
                    state = "tick",
                    title = "Alex (1080) Dune: Part Two 198.51.100.10",
                    occurredAt = 1_766_500_300L
                ),
                sampleEvent(
                    dedupKey = "play:2",
                    channelId = "playing",
                    channelLabel = "Playing",
                    state = "tick",
                    title = "Jordan (4K) The Bear S3E1 198.51.100.11",
                    occurredAt = 1_766_500_200L
                ),
                sampleEvent(
                    dedupKey = "play:3",
                    channelId = "playing",
                    channelLabel = "Playing",
                    state = "tick",
                    title = "Alex (1080) Interstellar 198.51.100.10",
                    occurredAt = 1_766_500_100L
                ),
                sampleEvent(
                    dedupKey = "alert:1",
                    channelId = "alert",
                    channelLabel = "Alert",
                    state = "tick",
                    title = "SSH login by alex on nas-01",
                    occurredAt = 1_766_500_050L
                )
            )
        )

        val alexPlaying = db.getTickAndResolvedEvents(channelFilter = "playing", textQuery = "alex")
        assertEquals(listOf("play:1", "play:3"), alexPlaying.map { it.dedupKey })

        val alexAllChannels = db.getTickAndResolvedEvents(channelFilter = null, textQuery = "ALEX")
        assertEquals(listOf("play:1", "play:3", "alert:1"), alexAllChannels.map { it.dedupKey })

        val alexDune = db.getTickAndResolvedEvents(channelFilter = "playing", textQuery = "alex dune")
        assertEquals(listOf("play:1"), alexDune.map { it.dedupKey })
    }

    @Test
    fun matchesAcrossHostOutputPlainBodyAndDetailsJsonAndEscapesWildcards() {
        db.upsertEvents(
            listOf(
                sampleEvent(
                    dedupKey = "active:host",
                    channelId = "alert",
                    channelLabel = "Alert",
                    state = "active",
                    title = "Disk usage high",
                    host = "nas-01.lan",
                    output = "94% full on /mnt/pool"
                ),
                sampleEvent(
                    dedupKey = "snoozed:user",
                    channelId = "playing",
                    channelLabel = "Playing",
                    state = "snoozed",
                    title = "Stream paused",
                    detailsJson = """{"user":"user_1","player":"Apple TV"}"""
                ),
                sampleEvent(
                    dedupKey = "snoozed:other",
                    channelId = "playing",
                    channelLabel = "Playing",
                    state = "snoozed",
                    title = "Stream paused",
                    detailsJson = """{"user":"userX1","player":"Roku"}"""
                )
            )
        )

        assertEquals(
            listOf("active:host"),
            db.getActiveEvents(textQuery = "nas-01 94%").map { it.dedupKey }
        )
        assertEquals(
            listOf("snoozed:user"),
            db.getSnoozedEvents(textQuery = "user_1").map { it.dedupKey }
        )
        assertTrue(db.getSnoozedEvents(textQuery = "nobody").isEmpty())
    }

    private fun awaitFeed(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (predicate()) return
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun mainActivityFilterBarFiltersAndClearsFeed() {
        db.upsertEvents(
            listOf(
                sampleEvent(
                    dedupKey = "play:alex",
                    channelId = "playing",
                    channelLabel = "Playing",
                    state = "tick",
                    title = "Alex (1080) Dune: Part Two",
                    occurredAt = 1_766_500_300L
                ),
                sampleEvent(
                    dedupKey = "play:jordan",
                    channelId = "playing",
                    channelLabel = "Playing",
                    state = "tick",
                    title = "Jordan (4K) The Bear S3E1",
                    occurredAt = 1_766_500_200L
                )
            )
        )

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val etFilter = activity.findViewById<EditText>(R.id.etFilterQuery)
        val btnClear = activity.findViewById<ImageButton>(R.id.btnClearFilter)
        val recycler = activity.findViewById<RecyclerView>(R.id.recyclerFeed)
        val adapter = recycler.adapter as FeedAdapter

        awaitFeed { adapter.currentList.filterIsInstance<FeedItem.EventRow>().size == 2 }
        assertEquals(View.GONE, btnClear.visibility)

        // Filter by user "Alex"
        etFilter.setText("Alex")
        assertEquals(View.VISIBLE, btnClear.visibility)
        awaitFeed { adapter.currentList.filterIsInstance<FeedItem.EventRow>().size == 1 }
        val filteredItems = adapter.currentList
        val filteredEvents = filteredItems.filterIsInstance<FeedItem.EventRow>()
        assertEquals(listOf("play:alex"), filteredEvents.map { it.event.dedupKey })
        val firstHeader = filteredItems.first() as FeedItem.SectionHeader
        assertEquals("Clear", firstHeader.actionLabel)

        // Non-matching query shows empty filtered state
        etFilter.setText("nonexistentuser")
        awaitFeed { adapter.currentList.any { it is FeedItem.EmptyRow && it.id == "empty_filtered" } }
        assertTrue(adapter.currentList.any { it is FeedItem.EmptyRow && it.id == "empty_filtered" })

        // Clear restores full feed
        btnClear.performClick()
        assertEquals("", etFilter.text.toString())
        assertEquals(View.GONE, btnClear.visibility)
        awaitFeed { adapter.currentList.filterIsInstance<FeedItem.EventRow>().size == 2 }
        val restoredEvents = adapter.currentList.filterIsInstance<FeedItem.EventRow>()
        assertEquals(listOf("play:alex", "play:jordan"), restoredEvents.map { it.event.dedupKey })

        controller.pause().stop().destroy()
    }
}
