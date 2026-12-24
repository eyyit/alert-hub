package com.impostorlabs.alerthub

import android.app.Application
import android.content.Intent
import com.impostorlabs.alerthub.data.AlertEvent
import com.impostorlabs.alerthub.util.GoogleTaskHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class GoogleTaskHelperTest {
    private val eastern = ZoneId.of("America/New_York")

    @Test
    fun targetsGoogleTasksPackageAndSupportsGenericFallback() {
        val emDash = 0x2014.toChar().toString()
        val targeted = GoogleTaskHelper.buildTaskIntent(
            title = "Inspect SMART alert${emDash}server",
            notes = "Disk wear reached 85%",
            preferGoogleTasksPackage = true
        )
        assertEquals(Intent.ACTION_SEND, targeted.action)
        assertEquals("text/plain", targeted.type)
        assertEquals(GoogleTaskHelper.GOOGLE_TASKS_PACKAGE, targeted.`package`)
        val subject = targeted.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
        val text = targeted.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        assertFalse(subject.contains(emDash))
        assertFalse(text.contains(emDash))
        assertTrue(text.contains("Disk wear reached 85%"))

        val generic = GoogleTaskHelper.buildTaskIntent(
            title = "Inspect SMART alert",
            notes = "Notes",
            preferGoogleTasksPackage = false
        )
        assertNull(generic.`package`)
    }

    @Test
    fun formatsTitleAndNotesWith12hTimeAndNoEmDashes() {
        val emDash = 0x2014.toChar().toString()
        val ts = ZonedDateTime.of(2026, 12, 23, 21, 5, 0, 0, eastern).toEpochSecond()
        val event = AlertEvent(
            eventId = "evt-7",
            incidentId = "inc-7",
            dedupKey = "smart:server:sda",
            channelId = "smart",
            channelLabel = "Storage Alerts",
            tier = "urgent",
            severity = "critical",
            state = "active",
            title = "SMART error${emDash}sdb",
            subtitle = "Reallocated sectors",
            host = "srv-01.example.com",
            output = "SMART overall-health${emDash}FAILED",
            deepLinkUrl = "https://alerthub.example.com/events/evt-7",
            occurredAt = ts,
            updatedAt = ts
        )

        val title = GoogleTaskHelper.formatTaskTitle(event.title, event.host)
        val notes = GoogleTaskHelper.formatTaskNotes(event, "https://alerthub.example.com/", eastern)

        assertFalse(title.contains(emDash))
        assertTrue(title.contains("srv-01.example.com"))
        assertFalse(notes.contains(emDash))
        assertTrue(notes.contains("9:05 PM"))
        assertTrue(notes.contains("Storage Alerts"))
        assertTrue(notes.contains("https://alerthub.example.com/events/evt-7"))
    }
}
