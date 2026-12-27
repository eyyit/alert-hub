package com.impostorlabs.alerthub.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

class AppPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var serverUrl: String
        get() = normalizeUrl(prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL).orEmpty())
        set(value) = prefs.edit().putString(KEY_SERVER_URL, normalizeUrl(value)).apply()

    var deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_ID, value).apply()

    var deviceToken: String
        get() = prefs.getString(KEY_DEVICE_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_TOKEN, value).apply()

    var fcmToken: String
        get() = prefs.getString(KEY_FCM_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_FCM_TOKEN, value).apply()

    var fcmRegisteredAt: Long
        get() = prefs.getLong(KEY_FCM_REGISTERED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_FCM_REGISTERED_AT, value).apply()

    var fcmError: String
        get() = prefs.getString(KEY_FCM_ERROR, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_FCM_ERROR, value).apply()

    var lastSyncAt: Long
        get() = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_SYNC_AT, value).apply()

    var healthConsecutiveFailures: Int
        get() = prefs.getInt(KEY_HEALTH_FAILURES, 0)
        set(value) = prefs.edit().putInt(KEY_HEALTH_FAILURES, value).apply()

    var hubUnreachable: Boolean
        get() = prefs.getBoolean(KEY_HUB_UNREACHABLE, false)
        set(value) = prefs.edit().putBoolean(KEY_HUB_UNREACHABLE, value).apply()

    var lastHealthCheckAt: Long
        get() = prefs.getLong(KEY_LAST_HEALTH_CHECK_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_HEALTH_CHECK_AT, value).apply()

    var lastHealthOk: Boolean
        get() = prefs.getBoolean(KEY_LAST_HEALTH_OK, false)
        set(value) = prefs.edit().putBoolean(KEY_LAST_HEALTH_OK, value).apply()

    var lastHealthMode: String
        get() = prefs.getString(KEY_LAST_HEALTH_MODE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_HEALTH_MODE, value).apply()

    var fcmConfiguredOnServer: Boolean
        get() = prefs.getBoolean(KEY_FCM_CONFIGURED_SERVER, false)
        set(value) = prefs.edit().putBoolean(KEY_FCM_CONFIGURED_SERVER, value).apply()

    var tasksApiConfiguredOnServer: Boolean
        get() = prefs.getBoolean(KEY_TASKS_API_SERVER, false)
        set(value) = prefs.edit().putBoolean(KEY_TASKS_API_SERVER, value).apply()

    var swipeRightAction: SwipeAction
        get() = SwipeAction.fromPref(
            prefs.getString(KEY_SWIPE_RIGHT_ACTION, SwipeAction.ACKNOWLEDGE.prefValue),
            default = SwipeAction.ACKNOWLEDGE
        )
        set(value) = prefs.edit().putString(KEY_SWIPE_RIGHT_ACTION, value.prefValue).apply()

    var swipeLeftAction: SwipeAction
        get() = SwipeAction.fromPref(
            prefs.getString(KEY_SWIPE_LEFT_ACTION, SwipeAction.GOOGLE_TASK.prefValue),
            default = SwipeAction.GOOGLE_TASK
        )
        set(value) = prefs.edit().putString(KEY_SWIPE_LEFT_ACTION, value.prefValue).apply()

    var snoozedSectionExpanded: Boolean
        get() = prefs.getBoolean(KEY_SNOOZED_EXPANDED, false)
        set(value) = prefs.edit().putBoolean(KEY_SNOOZED_EXPANDED, value).apply()

    var postSilentTicksToShade: Boolean
        get() = prefs.getBoolean(KEY_POST_SILENT_TICKS, false)
        set(value) = prefs.edit().putBoolean(KEY_POST_SILENT_TICKS, value).apply()

    var mobileConfigAllowed: Boolean
        get() = prefs.getBoolean(KEY_MOBILE_CONFIG_ALLOWED, false)
        set(value) = prefs.edit().putBoolean(KEY_MOBILE_CONFIG_ALLOWED, value).apply()

    fun isPaired(): Boolean {
        return deviceToken.isNotBlank() && serverUrl.isNotBlank()
    }

    fun getFirebaseConfig(): FirebaseConfig? {
        val projectId = prefs.getString(KEY_FB_PROJECT_ID, "").orEmpty()
        val appId = prefs.getString(KEY_FB_APP_ID, "").orEmpty()
        val apiKey = prefs.getString(KEY_FB_API_KEY, "").orEmpty()
        val senderId = prefs.getString(KEY_FB_SENDER_ID, "").orEmpty()
        val cfg = FirebaseConfig(projectId, appId, apiKey, senderId)
        return if (cfg.isValid()) cfg else null
    }

    fun saveFirebaseConfig(config: FirebaseConfig?) {
        val editor = prefs.edit()
        if (config != null && config.isValid()) {
            editor
                .putString(KEY_FB_PROJECT_ID, config.projectId)
                .putString(KEY_FB_APP_ID, config.appId)
                .putString(KEY_FB_API_KEY, config.apiKey)
                .putString(KEY_FB_SENDER_ID, config.senderId)
        } else {
            editor
                .remove(KEY_FB_PROJECT_ID)
                .remove(KEY_FB_APP_ID)
                .remove(KEY_FB_API_KEY)
                .remove(KEY_FB_SENDER_ID)
        }
        editor.apply()
    }

    fun savePairing(response: PairResponse) {
        val editor = prefs.edit()
            .putString(KEY_DEVICE_ID, response.deviceId)
            .putString(KEY_DEVICE_TOKEN, response.deviceToken)
            .putString(KEY_SERVER_URL, normalizeUrl(response.serverUrl))
            .putInt(KEY_HEALTH_FAILURES, 0)
            .putBoolean(KEY_HUB_UNREACHABLE, false)
        if (response.firebaseConfig != null && response.firebaseConfig.isValid()) {
            editor
                .putString(KEY_FB_PROJECT_ID, response.firebaseConfig.projectId)
                .putString(KEY_FB_APP_ID, response.firebaseConfig.appId)
                .putString(KEY_FB_API_KEY, response.firebaseConfig.apiKey)
                .putString(KEY_FB_SENDER_ID, response.firebaseConfig.senderId)
        }
        editor.apply()
    }

    fun clearPairing() {
        prefs.edit()
            .remove(KEY_DEVICE_ID)
            .remove(KEY_DEVICE_TOKEN)
            .remove(KEY_FCM_TOKEN)
            .remove(KEY_FCM_REGISTERED_AT)
            .remove(KEY_FCM_ERROR)
            .remove(KEY_LAST_SYNC_AT)
            .remove(KEY_FB_PROJECT_ID)
            .remove(KEY_FB_APP_ID)
            .remove(KEY_FB_API_KEY)
            .remove(KEY_FB_SENDER_ID)
            .remove(KEY_MOBILE_CONFIG_ALLOWED)
            .apply()
    }

    fun appendChatNotificationLine(channelId: String, line: String, maxLines: Int = 25): List<String> {
        val key = KEY_CHAT_LINES_PREFIX + channelId.trim().lowercase()
        val existing = getChatNotificationLines(channelId).toMutableList()
        val clean = line.trim()
        if (clean.isNotEmpty()) {
            existing.add(clean)
        }
        val trimmed = if (existing.size > maxLines) {
            existing.subList(existing.size - maxLines, existing.size).toList()
        } else {
            existing.toList()
        }
        val arr = JSONArray()
        for (item in trimmed) arr.put(item)
        prefs.edit().putString(key, arr.toString()).apply()
        return trimmed
    }

    fun getChatNotificationLines(channelId: String): List<String> {
        val key = KEY_CHAT_LINES_PREFIX + channelId.trim().lowercase()
        val raw = prefs.getString(key, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clearChatNotificationLines(channelId: String) {
        val key = KEY_CHAT_LINES_PREFIX + channelId.trim().lowercase()
        prefs.edit().remove(key).apply()
    }

    companion object {
        const val PREFS_NAME = "home_alerts_prefs"
        const val DEFAULT_SERVER_URL = ""

        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_TOKEN = "device_token"
        private const val KEY_FCM_TOKEN = "fcm_token"
        private const val KEY_FCM_REGISTERED_AT = "fcm_registered_at"
        private const val KEY_FCM_ERROR = "fcm_error"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_HEALTH_FAILURES = "health_consecutive_failures"
        private const val KEY_HUB_UNREACHABLE = "hub_unreachable"
        private const val KEY_LAST_HEALTH_CHECK_AT = "last_health_check_at"
        private const val KEY_LAST_HEALTH_OK = "last_health_ok"
        private const val KEY_LAST_HEALTH_MODE = "last_health_mode"
        private const val KEY_FCM_CONFIGURED_SERVER = "fcm_configured_server"
        private const val KEY_TASKS_API_SERVER = "tasks_api_server"
        private const val KEY_SWIPE_RIGHT_ACTION = "swipe_right_action"
        private const val KEY_SWIPE_LEFT_ACTION = "swipe_left_action"
        private const val KEY_SNOOZED_EXPANDED = "snoozed_section_expanded"
        private const val KEY_POST_SILENT_TICKS = "post_silent_ticks"
        private const val KEY_MOBILE_CONFIG_ALLOWED = "mobile_config_allowed"
        private const val KEY_FB_PROJECT_ID = "fb_project_id"
        private const val KEY_FB_APP_ID = "fb_app_id"
        private const val KEY_FB_API_KEY = "fb_api_key"
        private const val KEY_FB_SENDER_ID = "fb_sender_id"
        private const val KEY_CHAT_LINES_PREFIX = "chat_notif_lines_"

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            return if (trimmed.isBlank()) DEFAULT_SERVER_URL else trimmed
        }
    }
}
