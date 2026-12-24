package com.impostorlabs.alerthub.util

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import com.impostorlabs.alerthub.data.AlertEvent
import java.time.ZoneId

object GoogleTaskHelper {
    const val GOOGLE_TASKS_PACKAGE = "com.google.android.apps.tasks"

    fun formatTaskTitle(rawTitle: String, host: String? = null): String {
        val cleaned = TimeFormat.stripEmDashes(rawTitle).trim().ifBlank { "Home Alert" }
        val cleanHost = host?.let { TimeFormat.stripEmDashes(it).trim() }.orEmpty()
        return if (cleanHost.isNotEmpty() && !cleaned.contains(cleanHost, ignoreCase = true)) {
            "$cleaned ($cleanHost)"
        } else {
            cleaned
        }
    }

    fun formatTaskNotes(
        event: AlertEvent,
        serverUrl: String,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        val parts = mutableListOf<String>()
        if (event.channelLabel.isNotBlank()) {
            parts.add("Channel: ${TimeFormat.stripEmDashes(event.channelLabel)}")
        }
        if (event.host.isNotBlank()) {
            parts.add("Host: ${TimeFormat.stripEmDashes(event.host)}")
        }
        if (event.severity.isNotBlank()) {
            parts.add("Severity: ${event.severity.uppercase()}")
        }
        if (event.occurredAt > 0L) {
            val ts = TimeFormat.formatDateTime12h(
                epochSeconds = event.occurredAt,
                nowSeconds = event.occurredAt,
                zoneId = zoneId
            )
            parts.add("Occurred: $ts")
        }
        if (event.output.isNotBlank()) {
            val snippet = TimeFormat.stripEmDashes(event.output.trim()).take(400)
            parts.add("Output: $snippet")
        }
        if (event.deepLinkUrl.isNotBlank()) {
            parts.add("Link: ${event.deepLinkUrl.trim()}")
        }
        val trimmedServer = serverUrl.trimEnd('/')
        if (trimmedServer.isNotBlank() && event.eventId.isNotBlank()) {
            parts.add("Hub: $trimmedServer/events/${event.eventId}")
        }
        return parts.joinToString("\n")
    }

    fun buildTaskIntent(
        title: String,
        notes: String,
        preferGoogleTasksPackage: Boolean = true
    ): Intent {
        val cleanTitle = TimeFormat.stripEmDashes(title).trim().ifBlank { "Home Alert" }
        val cleanNotes = TimeFormat.stripEmDashes(notes).trim()
        val combinedText = if (cleanNotes.isNotEmpty()) {
            "$cleanTitle\n\n$cleanNotes"
        } else {
            cleanTitle
        }
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, cleanTitle)
            putExtra(Intent.EXTRA_TEXT, combinedText)
            if (preferGoogleTasksPackage) {
                setPackage(GOOGLE_TASKS_PACKAGE)
            }
        }
    }

    fun launchTaskIntent(context: Context, title: String, notes: String): Boolean {
        val targeted = buildTaskIntent(title, notes, preferGoogleTasksPackage = true)
        if (context !is Activity) {
            targeted.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pm = context.packageManager
        val targetToLaunch = if (targeted.resolveActivity(pm) != null) {
            targeted
        } else {
            val generic = buildTaskIntent(title, notes, preferGoogleTasksPackage = false)
            Intent.createChooser(generic, "Send to Google Task").apply {
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }
        return try {
            context.startActivity(targetToLaunch)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}
