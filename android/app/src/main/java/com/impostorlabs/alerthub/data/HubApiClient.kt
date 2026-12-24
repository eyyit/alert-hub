package com.impostorlabs.alerthub.data

import com.impostorlabs.alerthub.util.BatteryTelemetry
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant

sealed class ApiResult<out T> {
    data class Success<T>(val data: T) : ApiResult<T>()
    data class Error(
        val code: Int,
        val message: String,
        val isNetworkError: Boolean = false
    ) : ApiResult<Nothing>()
}

class HubApiClient(
    private val baseUrlProvider: () -> String,
    private val tokenProvider: () -> String
) {
    constructor(prefs: AppPrefs) : this(
        baseUrlProvider = { prefs.serverUrl },
        tokenProvider = { prefs.deviceToken }
    )

    fun health(): ApiResult<HealthResponse> {
        return executeGet("/api/v1/health", authenticated = false) { body ->
            parseHealthResponse(body)
        }
    }

    fun pair(
        pairingCode: String,
        deviceName: String,
        appVersion: String
    ): ApiResult<PairResponse> {
        val payload = JSONObject()
            .put("pairing_code", pairingCode.trim())
            .put("device_name", deviceName.trim())
            .put("app_version", appVersion)
        return executePost("/api/v1/pair", payload, authenticated = false) { body ->
            parsePairResponse(body, baseUrlProvider())
        }
    }

    fun registerFcm(fcmToken: String, telemetry: BatteryTelemetry): ApiResult<Boolean> {
        val payload = telemetry.toJson().put("fcm_token", fcmToken)
        return executePost("/api/v1/devices/fcm", payload, authenticated = true) { body ->
            JSONObject(body).optBoolean("ok", true)
        }
    }

    fun sendReceipt(
        eventId: String,
        telemetry: BatteryTelemetry,
        clientAction: String
    ): ApiResult<Boolean> {
        val encoded = encodePathSegment(eventId)
        val payload = telemetry.toJson().put("client_action", clientAction)
        return executePost("/api/v1/receipts/$encoded", payload, authenticated = true) { body ->
            JSONObject(body).optBoolean("ok", true)
        }
    }

    fun sync(since: Long = 0L, limit: Int = 200): ApiResult<SyncResponse> {
        val path = "/api/v1/sync?since=$since&limit=$limit"
        return executeGet(path, authenticated = true) { body ->
            parseSyncResponse(body)
        }
    }

    fun getEvent(eventId: String): ApiResult<AlertEvent> {
        val encoded = encodePathSegment(eventId)
        return executeGet("/api/v1/events/$encoded", authenticated = true) { body ->
            val obj = JSONObject(body)
            val eventObj = obj.optJSONObject("event") ?: obj
            parseEvent(eventObj)
        }
    }

    fun sendEventAction(
        eventId: String,
        action: String,
        snoozeMinutes: Int? = null
    ): ApiResult<ActionResponse> {
        val encoded = encodePathSegment(eventId)
        val payload = JSONObject().put("action", action)
        if (snoozeMinutes != null) {
            payload.put("snooze_minutes", snoozeMinutes)
        }
        return executePost("/api/v1/events/$encoded/action", payload, authenticated = true) { body ->
            parseActionResponse(body, action)
        }
    }

    private fun <T> executeGet(
        path: String,
        authenticated: Boolean,
        parser: (String) -> T
    ): ApiResult<T> {
        return executeRequest("GET", path, null, authenticated, parser)
    }

    private fun <T> executePost(
        path: String,
        payload: JSONObject,
        authenticated: Boolean,
        parser: (String) -> T
    ): ApiResult<T> {
        return executeRequest("POST", path, payload.toString(), authenticated, parser)
    }

    private fun <T> executeRequest(
        method: String,
        path: String,
        jsonBody: String?,
        authenticated: Boolean,
        parser: (String) -> T
    ): ApiResult<T> {
        val base = AppPrefs.normalizeUrl(baseUrlProvider())
        if (!base.startsWith("https://") && !base.startsWith("http://")) {
            return ApiResult.Error(0, "Invalid server URL", isNetworkError = true)
        }
        val token = tokenProvider()
        if (authenticated && token.isBlank()) {
            return ApiResult.Error(401, "Device not paired", isNetworkError = false)
        }
        var connection: HttpURLConnection? = null
        return try {
            val url = URL("$base$path")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                if (authenticated) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (jsonBody != null) {
                OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(jsonBody)
                    writer.flush()
                }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
            }.orEmpty()
            if (code in 200..299) {
                ApiResult.Success(parser(body))
            } else {
                val msg = extractErrorMessage(body, code)
                ApiResult.Error(code, msg, isNetworkError = false)
            }
        } catch (t: Throwable) {
            ApiResult.Error(0, t.message ?: "Network error", isNetworkError = true)
        } finally {
            connection?.disconnect()
        }
    }

    private fun extractErrorMessage(body: String, code: Int): String {
        if (body.isBlank()) return "HTTP $code"
        return try {
            val obj = JSONObject(body)
            obj.optString("error").ifBlank {
                obj.optString("detail").ifBlank {
                    obj.optString("message").ifBlank { "HTTP $code" }
                }
            }
        } catch (_: Throwable) {
            "HTTP $code"
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000

        fun encodePathSegment(segment: String): String {
            return URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

        fun parseFirebaseConfig(obj: JSONObject?): FirebaseConfig? {
            if (obj == null) return null
            val projectId = obj.optString("project_id").trim()
            val appId = obj.optString("app_id").trim()
            val apiKey = obj.optString("api_key").trim()
            val senderId = obj.optString("sender_id").trim()
            val cfg = FirebaseConfig(projectId, appId, apiKey, senderId)
            return if (cfg.isValid()) cfg else null
        }

        fun parseHealthResponse(json: String): HealthResponse {
            val obj = JSONObject(json)
            return HealthResponse(
                ok = obj.optBoolean("ok", false),
                serverTime = parseEpochSeconds(obj, "server_time"),
                mode = obj.optString("mode", "unknown"),
                fcmConfigured = obj.optBoolean("fcm_configured", false),
                tasksApiConfigured = obj.optBoolean("tasks_api_configured", false)
            )
        }

        fun parsePairResponse(json: String, fallbackServerUrl: String): PairResponse {
            val obj = JSONObject(json)
            val fbObj = if (obj.isNull("firebase_config")) null else obj.optJSONObject("firebase_config")
            return PairResponse(
                ok = obj.optBoolean("ok", false),
                deviceId = obj.optString("device_id", ""),
                deviceToken = obj.optString("device_token", ""),
                serverUrl = AppPrefs.normalizeUrl(obj.optString("server_url", fallbackServerUrl)),
                firebaseConfig = parseFirebaseConfig(fbObj)
            )
        }

        fun parseSyncResponse(json: String): SyncResponse {
            val obj = JSONObject(json)
            val fbObj = if (obj.isNull("firebase_config")) null else obj.optJSONObject("firebase_config")
            return SyncResponse(
                ok = obj.optBoolean("ok", true),
                serverTime = parseEpochSeconds(obj, "server_time"),
                firebaseConfig = parseFirebaseConfig(fbObj),
                channels = parseChannels(obj.optJSONArray("channels")),
                active = parseEventList(obj.optJSONArray("active"), defaultState = "active"),
                snoozed = parseEventList(obj.optJSONArray("snoozed"), defaultState = "snoozed"),
                ticks = parseEventList(obj.optJSONArray("ticks"), defaultState = "tick")
            )
        }

        fun parseActionResponse(json: String, fallbackAction: String): ActionResponse {
            val obj = JSONObject(json)
            val eventObj = if (obj.isNull("event")) null else obj.optJSONObject("event")
            return ActionResponse(
                ok = obj.optBoolean("ok", true),
                action = obj.optString("action", fallbackAction),
                createdVia = obj.optNullableString("created_via"),
                taskTitle = obj.optNullableString("task_title"),
                taskNotes = obj.optNullableString("task_notes"),
                taskId = obj.optNullableString("task_id"),
                message = obj.optNullableString("message"),
                event = eventObj?.let { parseEvent(it) }
            )
        }

        fun parseChannels(array: JSONArray?): List<AlertChannel> {
            if (array == null) return emptyList()
            val list = mutableListOf<AlertChannel>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isEmpty()) continue
                val muted = parseNullableEpochSeconds(obj, "muted_until")
                list.add(
                    AlertChannel(
                        id = id,
                        label = obj.optString("label", id).ifBlank { id },
                        tier = obj.optString("tier", "active"),
                        activeCount = obj.optInt("active_count", 0),
                        tickCount7d = obj.optInt("tick_count_7d", 0),
                        mutedUntil = muted
                    )
                )
            }
            return list
        }

        fun parseEventList(array: JSONArray?, defaultState: String): List<AlertEvent> {
            if (array == null) return emptyList()
            val list = mutableListOf<AlertEvent>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                list.add(parseEvent(obj, defaultState))
            }
            return list
        }

        fun parseEvent(obj: JSONObject, defaultState: String = "active"): AlertEvent {
            val eventId = obj.optString("event_id")
                .ifBlank { obj.optString("id") }
                .trim()
            val incidentId = obj.optString("incident_id")
                .ifBlank { eventId }
                .trim()
            val dedupKey = obj.optString("dedup_key")
                .ifBlank { incidentId }
                .ifBlank { eventId }
                .trim()
            val occurredAt = parseEpochSeconds(obj, "occurred_at")
            val updatedAt = parseEpochSeconds(obj, "updated_at").let {
                if (it > 0L) it else occurredAt
            }
            val detailsObj = if (obj.isNull("details")) null else obj.optJSONObject("details")
            val timelineArr = if (obj.isNull("timeline")) null else obj.optJSONArray("timeline")
            return AlertEvent(
                eventId = eventId,
                incidentId = incidentId,
                dedupKey = dedupKey,
                channelId = obj.optString("channel_id", "general").ifBlank { "general" },
                channelLabel = obj.optString("channel_label")
                    .ifBlank { obj.optString("channel_id", "General") }
                    .ifBlank { "General" },
                tier = obj.optString("tier", "active").ifBlank { "active" },
                severity = obj.optString("severity", "info").ifBlank { "info" }.lowercase(),
                state = obj.optString("state", defaultState).ifBlank { defaultState }.lowercase(),
                title = obj.optString("title", "Alert").ifBlank { "Alert" },
                subtitle = obj.optString("subtitle", ""),
                host = obj.optString("host", ""),
                output = obj.optString("output", ""),
                deepLinkUrl = obj.optString("deep_link_url")
                    .ifBlank { obj.optString("url", "") },
                occurredAt = occurredAt,
                updatedAt = updatedAt,
                snoozedUntil = parseNullableEpochSeconds(obj, "snoozed_until"),
                resolvedAt = parseNullableEpochSeconds(obj, "resolved_at"),
                ackedAt = parseNullableEpochSeconds(obj, "acked_at"),
                plainBody = obj.optString("plain_body", ""),
                htmlBody = obj.optString("html_body", ""),
                detailsJson = detailsObj?.toString() ?: "{}",
                timelineJson = timelineArr?.toString() ?: "[]"
            )
        }

        fun parseEpochSeconds(obj: JSONObject, key: String): Long {
            return parseNullableEpochSeconds(obj, key) ?: 0L
        }

        fun parseNullableEpochSeconds(obj: JSONObject, key: String): Long? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val raw = obj.opt(key) ?: return null
            return when (raw) {
                is Number -> normalizeEpoch(raw.toLong())
                is String -> {
                    val trimmed = raw.trim()
                    if (trimmed.isEmpty()) return null
                    trimmed.toLongOrNull()?.let { normalizeEpoch(it) } ?: try {
                        Instant.parse(trimmed).epochSecond
                    } catch (_: Throwable) {
                        null
                    }
                }
                else -> null
            }
        }

        private fun normalizeEpoch(value: Long): Long {
            if (value <= 0L) return 0L
            return if (value > 10_000_000_000L) value / 1000L else value
        }

        private fun JSONObject.optNullableString(key: String): String? {
            if (!has(key) || isNull(key)) return null
            return optString(key).takeIf { it.isNotBlank() }
        }
    }
}
