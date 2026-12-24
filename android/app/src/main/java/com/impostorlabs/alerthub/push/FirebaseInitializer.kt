package com.impostorlabs.alerthub.push

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.impostorlabs.alerthub.data.ApiResult
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.HubApiClient
import com.impostorlabs.alerthub.util.DeviceTelemetry
import java.util.concurrent.Executors

object FirebaseInitializer {
    private const val TAG = "FirebaseInitializer"
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @Synchronized
    fun ensureInitialized(context: Context, prefs: AppPrefs): Boolean {
        val cfg = prefs.getFirebaseConfig()
        if (cfg == null || !cfg.isValid()) {
            return false
        }
        val appContext = context.applicationContext
        val existing = FirebaseApp.getApps(appContext).firstOrNull {
            it.name == FirebaseApp.DEFAULT_APP_NAME
        }
        if (existing != null) {
            val matches = existing.options.projectId == cfg.projectId &&
                existing.options.applicationId == cfg.appId
            if (matches) {
                return true
            }
            return try {
                existing.delete()
                initDefaultApp(appContext, cfg.projectId, cfg.appId, cfg.apiKey, cfg.senderId)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to reinitialize FirebaseApp: ${t.message}")
                prefs.fcmError = t.message ?: "Firebase reinit failed"
                false
            }
        }
        return try {
            initDefaultApp(appContext, cfg.projectId, cfg.appId, cfg.apiKey, cfg.senderId)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to initialize FirebaseApp: ${t.message}")
            prefs.fcmError = t.message ?: "Firebase init failed"
            false
        }
    }

    private fun initDefaultApp(
        context: Context,
        projectId: String,
        appId: String,
        apiKey: String,
        senderId: String
    ) {
        val options = FirebaseOptions.Builder()
            .setProjectId(projectId)
            .setApplicationId(appId)
            .setApiKey(apiKey)
            .setGcmSenderId(senderId)
            .build()
        FirebaseApp.initializeApp(context, options)
    }

    fun fetchAndRegisterToken(
        context: Context,
        prefs: AppPrefs,
        apiClient: HubApiClient,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        if (!prefs.isPaired()) {
            onComplete?.invoke(false)
            return
        }
        if (!ensureInitialized(context, prefs)) {
            prefs.fcmError = "Awaiting Firebase config from Hub"
            onComplete?.invoke(false)
            return
        }
        val appContext = context.applicationContext
        try {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    prefs.fcmError = task.exception?.message ?: "FCM token request failed"
                    onComplete?.invoke(false)
                    return@addOnCompleteListener
                }
                val token = task.result?.trim().orEmpty()
                if (token.isEmpty()) {
                    prefs.fcmError = "Empty FCM token received"
                    onComplete?.invoke(false)
                    return@addOnCompleteListener
                }
                prefs.fcmToken = token
                prefs.fcmError = ""
                ioExecutor.execute {
                    val telemetry = DeviceTelemetry.collect(appContext)
                    when (val result = apiClient.registerFcm(token, telemetry)) {
                        is ApiResult.Success -> {
                            prefs.fcmRegisteredAt = System.currentTimeMillis() / 1000L
                            prefs.fcmError = ""
                            onComplete?.invoke(true)
                        }
                        is ApiResult.Error -> {
                            prefs.fcmError = result.message
                            onComplete?.invoke(false)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            prefs.fcmError = t.message ?: "FirebaseMessaging unavailable"
            onComplete?.invoke(false)
        }
    }
}
