package com.impostorlabs.alerthub.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class AlertDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS events (
                dedup_key TEXT PRIMARY KEY,
                event_id TEXT NOT NULL,
                incident_id TEXT NOT NULL,
                channel_id TEXT NOT NULL,
                channel_label TEXT NOT NULL,
                tier TEXT NOT NULL,
                severity TEXT NOT NULL,
                state TEXT NOT NULL,
                title TEXT NOT NULL,
                subtitle TEXT NOT NULL,
                host TEXT NOT NULL,
                output TEXT NOT NULL,
                deep_link_url TEXT NOT NULL,
                occurred_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                snoozed_until INTEGER,
                resolved_at INTEGER,
                acked_at INTEGER,
                plain_body TEXT NOT NULL,
                html_body TEXT NOT NULL,
                details_json TEXT NOT NULL,
                timeline_json TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_state ON events(state, occurred_at DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_id ON events(event_id)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS channels (
                id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                tier TEXT NOT NULL,
                active_count INTEGER NOT NULL,
                tick_count_7d INTEGER NOT NULL,
                muted_until INTEGER
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS notification_map (
                dedup_key TEXT PRIMARY KEY,
                notif_id INTEGER NOT NULL UNIQUE,
                created_at INTEGER NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meta (
                key TEXT PRIMARY KEY,
                value INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "INSERT OR IGNORE INTO meta (key, value) VALUES (?, ?)",
            arrayOf(META_NEXT_NOTIF_ID, FIRST_EVENT_NOTIF_ID)
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Schema version 1 baseline.
    }

    @Synchronized
    fun getOrCreateNotifId(dedupKey: String): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.rawQuery(
                "SELECT notif_id FROM notification_map WHERE dedup_key = ?",
                arrayOf(dedupKey)
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val existing = cursor.getInt(0)
                    val cv = ContentValues().apply { put("is_active", 1) }
                    db.update("notification_map", cv, "dedup_key = ?", arrayOf(dedupKey))
                    db.setTransactionSuccessful()
                    return existing
                }
            }
            var nextId = FIRST_EVENT_NOTIF_ID
            db.rawQuery(
                "SELECT value FROM meta WHERE key = ?",
                arrayOf(META_NEXT_NOTIF_ID)
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    nextId = cursor.getInt(0).coerceAtLeast(FIRST_EVENT_NOTIF_ID)
                }
            }
            val metaValues = ContentValues().apply {
                put("key", META_NEXT_NOTIF_ID)
                put("value", nextId + 1)
            }
            db.insertWithOnConflict("meta", null, metaValues, SQLiteDatabase.CONFLICT_REPLACE)
            val mapValues = ContentValues().apply {
                put("dedup_key", dedupKey)
                put("notif_id", nextId)
                put("created_at", System.currentTimeMillis() / 1000L)
                put("is_active", 1)
            }
            db.insertWithOnConflict("notification_map", null, mapValues, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
            return nextId
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun getNotifId(dedupKey: String): Int? {
        val db = readableDatabase
        db.rawQuery(
            "SELECT notif_id FROM notification_map WHERE dedup_key = ?",
            arrayOf(dedupKey)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else null
        }
    }

    @Synchronized
    fun markNotifCleared(dedupKey: String) {
        val cv = ContentValues().apply { put("is_active", 0) }
        writableDatabase.update("notification_map", cv, "dedup_key = ?", arrayOf(dedupKey))
    }

    @Synchronized
    fun getActiveNotifDedupKeys(): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT dedup_key FROM notification_map WHERE is_active = 1",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(cursor.getString(0))
            }
        }
        return out
    }

    @Synchronized
    fun upsertEvent(event: AlertEvent) {
        val db = writableDatabase
        db.insertWithOnConflict("events", null, eventToValues(event), SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun upsertEvents(events: List<AlertEvent>) {
        if (events.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (event in events) {
                db.insertWithOnConflict(
                    "events",
                    null,
                    eventToValues(event),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun replaceSyncedState(
        channels: List<AlertChannel>,
        active: List<AlertEvent>,
        snoozed: List<AlertEvent>,
        ticks: List<AlertEvent>,
        fullSnapshot: Boolean = true,
        nowSeconds: Long = System.currentTimeMillis() / 1000L
    ): List<String> {
        val autoClearedKeys = mutableListOf<String>()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("channels", null, null)
            for (ch in channels) {
                val cv = ContentValues().apply {
                    put("id", ch.id)
                    put("label", ch.label)
                    put("tier", ch.tier)
                    put("active_count", ch.activeCount)
                    put("tick_count_7d", ch.tickCount7d)
                    if (ch.mutedUntil != null) put("muted_until", ch.mutedUntil) else putNull("muted_until")
                }
                db.insertWithOnConflict("channels", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            val liveKeys = HashSet<String>()
            for (ev in active) {
                liveKeys.add(ev.dedupKey)
                db.insertWithOnConflict("events", null, eventToValues(ev), SQLiteDatabase.CONFLICT_REPLACE)
            }
            for (ev in snoozed) {
                liveKeys.add(ev.dedupKey)
                db.insertWithOnConflict("events", null, eventToValues(ev), SQLiteDatabase.CONFLICT_REPLACE)
            }
            for (ev in ticks) {
                db.insertWithOnConflict("events", null, eventToValues(ev), SQLiteDatabase.CONFLICT_REPLACE)
            }

            if (fullSnapshot) {
                db.rawQuery(
                    "SELECT dedup_key FROM events WHERE state IN ('active', 'snoozed')",
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val key = cursor.getString(0)
                        if (key !in liveKeys) {
                            autoClearedKeys.add(key)
                        }
                    }
                }
                for (key in autoClearedKeys) {
                    val cv = ContentValues().apply {
                        put("state", "resolved")
                        put("resolved_at", nowSeconds)
                        put("updated_at", nowSeconds)
                    }
                    db.update("events", cv, "dedup_key = ?", arrayOf(key))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return autoClearedKeys
    }

    @Synchronized
    fun updateEventState(
        dedupKey: String,
        state: String,
        snoozedUntil: Long? = null,
        resolvedAt: Long? = null,
        ackedAt: Long? = null,
        updatedAt: Long = System.currentTimeMillis() / 1000L
    ): Boolean {
        val cv = ContentValues().apply {
            put("state", state)
            put("updated_at", updatedAt)
            if (snoozedUntil != null) put("snoozed_until", snoozedUntil) else putNull("snoozed_until")
            if (resolvedAt != null) put("resolved_at", resolvedAt) else putNull("resolved_at")
            if (ackedAt != null) put("acked_at", ackedAt) else putNull("acked_at")
        }
        return writableDatabase.update("events", cv, "dedup_key = ?", arrayOf(dedupKey)) > 0
    }

    @Synchronized
    fun getEventByDedupKey(dedupKey: String): AlertEvent? {
        readableDatabase.rawQuery(
            "SELECT * FROM events WHERE dedup_key = ? LIMIT 1",
            arrayOf(dedupKey)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursorToEvent(cursor) else null
        }
    }

    @Synchronized
    fun getEventById(eventId: String): AlertEvent? {
        readableDatabase.rawQuery(
            "SELECT * FROM events WHERE event_id = ? LIMIT 1",
            arrayOf(eventId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursorToEvent(cursor) else null
        }
    }

    @Synchronized
    fun getActiveEvents(channelFilter: String? = null, textQuery: String? = null): List<AlertEvent> {
        return queryEventsByStates(listOf("active"), channelFilter, limit = 200, textQuery = textQuery)
    }

    @Synchronized
    fun getSnoozedEvents(channelFilter: String? = null, textQuery: String? = null): List<AlertEvent> {
        return queryEventsByStates(listOf("snoozed"), channelFilter, limit = 200, textQuery = textQuery)
    }

    @Synchronized
    fun getTickAndResolvedEvents(
        channelFilter: String? = null,
        limit: Int = 100,
        textQuery: String? = null
    ): List<AlertEvent> {
        return queryEventsByStates(
            listOf("tick", "resolved", "acked"),
            channelFilter,
            limit = limit,
            textQuery = textQuery
        )
    }

    private fun queryEventsByStates(
        states: List<String>,
        channelFilter: String?,
        limit: Int,
        textQuery: String? = null
    ): List<AlertEvent> {
        val placeholders = states.joinToString(",") { "?" }
        val args = mutableListOf<String>()
        args.addAll(states)
        val tokens = parseFilterTokens(textQuery)
        val sql = buildString {
            append("SELECT * FROM events WHERE state IN ($placeholders)")
            if (!channelFilter.isNullOrBlank()) {
                append(" AND channel_id = ?")
                args.add(channelFilter)
            }
            for (token in tokens) {
                val pattern = "%${escapeLike(token)}%"
                append(
                    " AND (" +
                        "LOWER(title) LIKE ? ESCAPE '\\' OR " +
                        "LOWER(subtitle) LIKE ? ESCAPE '\\' OR " +
                        "LOWER(host) LIKE ? ESCAPE '\\' OR " +
                        "LOWER(output) LIKE ? ESCAPE '\\' OR " +
                        "LOWER(plain_body) LIKE ? ESCAPE '\\' OR " +
                        "LOWER(channel_label) LIKE ? ESCAPE '\\' OR " +
                        "LOWER(details_json) LIKE ? ESCAPE '\\'" +
                        ")"
                )
                repeat(7) { args.add(pattern) }
            }
            append(" ORDER BY occurred_at DESC, updated_at DESC LIMIT $limit")
        }
        val list = mutableListOf<AlertEvent>()
        readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursorToEvent(cursor))
            }
        }
        return list
    }

    @Synchronized
    fun getChannels(): List<AlertChannel> {
        val list = mutableListOf<AlertChannel>()
        readableDatabase.rawQuery(
            "SELECT * FROM channels ORDER BY active_count DESC, label ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val mutedIdx = cursor.getColumnIndexOrThrow("muted_until")
                list.add(
                    AlertChannel(
                        id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
                        label = cursor.getString(cursor.getColumnIndexOrThrow("label")),
                        tier = cursor.getString(cursor.getColumnIndexOrThrow("tier")),
                        activeCount = cursor.getInt(cursor.getColumnIndexOrThrow("active_count")),
                        tickCount7d = cursor.getInt(cursor.getColumnIndexOrThrow("tick_count_7d")),
                        mutedUntil = if (cursor.isNull(mutedIdx)) null else cursor.getLong(mutedIdx)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun getTotalActiveCount(): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM events WHERE state = 'active'",
            null
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    @Synchronized
    fun getActiveCountByChannel(): Map<String, Int> {
        val counts = linkedMapOf<String, Int>()
        readableDatabase.rawQuery(
            "SELECT channel_id, COUNT(*) FROM events WHERE state = 'active' GROUP BY channel_id",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                counts[cursor.getString(0)] = cursor.getInt(1)
            }
        }
        return counts
    }

    @Synchronized
    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("events", null, null)
            db.delete("channels", null, null)
            db.delete("notification_map", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun eventToValues(event: AlertEvent): ContentValues {
        return ContentValues().apply {
            put("dedup_key", event.dedupKey)
            put("event_id", event.eventId)
            put("incident_id", event.incidentId)
            put("channel_id", event.channelId)
            put("channel_label", event.channelLabel)
            put("tier", event.tier)
            put("severity", event.severity)
            put("state", event.state)
            put("title", event.title)
            put("subtitle", event.subtitle)
            put("host", event.host)
            put("output", event.output)
            put("deep_link_url", event.deepLinkUrl)
            put("occurred_at", event.occurredAt)
            put("updated_at", event.updatedAt)
            if (event.snoozedUntil != null) put("snoozed_until", event.snoozedUntil) else putNull("snoozed_until")
            if (event.resolvedAt != null) put("resolved_at", event.resolvedAt) else putNull("resolved_at")
            if (event.ackedAt != null) put("acked_at", event.ackedAt) else putNull("acked_at")
            put("plain_body", event.plainBody)
            put("html_body", event.htmlBody)
            put("details_json", event.detailsJson)
            put("timeline_json", event.timelineJson)
        }
    }

    private fun cursorToEvent(cursor: Cursor): AlertEvent {
        fun nullableLong(name: String): Long? {
            val idx = cursor.getColumnIndexOrThrow(name)
            return if (cursor.isNull(idx)) null else cursor.getLong(idx)
        }
        return AlertEvent(
            dedupKey = cursor.getString(cursor.getColumnIndexOrThrow("dedup_key")),
            eventId = cursor.getString(cursor.getColumnIndexOrThrow("event_id")),
            incidentId = cursor.getString(cursor.getColumnIndexOrThrow("incident_id")),
            channelId = cursor.getString(cursor.getColumnIndexOrThrow("channel_id")),
            channelLabel = cursor.getString(cursor.getColumnIndexOrThrow("channel_label")),
            tier = cursor.getString(cursor.getColumnIndexOrThrow("tier")),
            severity = cursor.getString(cursor.getColumnIndexOrThrow("severity")),
            state = cursor.getString(cursor.getColumnIndexOrThrow("state")),
            title = cursor.getString(cursor.getColumnIndexOrThrow("title")),
            subtitle = cursor.getString(cursor.getColumnIndexOrThrow("subtitle")),
            host = cursor.getString(cursor.getColumnIndexOrThrow("host")),
            output = cursor.getString(cursor.getColumnIndexOrThrow("output")),
            deepLinkUrl = cursor.getString(cursor.getColumnIndexOrThrow("deep_link_url")),
            occurredAt = cursor.getLong(cursor.getColumnIndexOrThrow("occurred_at")),
            updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at")),
            snoozedUntil = nullableLong("snoozed_until"),
            resolvedAt = nullableLong("resolved_at"),
            ackedAt = nullableLong("acked_at"),
            plainBody = cursor.getString(cursor.getColumnIndexOrThrow("plain_body")),
            htmlBody = cursor.getString(cursor.getColumnIndexOrThrow("html_body")),
            detailsJson = cursor.getString(cursor.getColumnIndexOrThrow("details_json")),
            timelineJson = cursor.getString(cursor.getColumnIndexOrThrow("timeline_json"))
        )
    }

    companion object {
        const val DB_NAME = "home_alerts.db"
        const val DB_VERSION = 1
        private const val META_NEXT_NOTIF_ID = "next_notif_id"
        private const val FIRST_EVENT_NOTIF_ID = 1000

        internal fun parseFilterTokens(query: String?): List<String> {
            if (query.isNullOrBlank()) return emptyList()
            return query.trim()
                .lowercase()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
        }

        internal fun escapeLike(token: String): String {
            return token
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
        }
    }
}
