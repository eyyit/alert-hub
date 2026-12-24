package com.impostorlabs.alerthub.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.impostorlabs.alerthub.data.AlertDatabaseHelper
import com.impostorlabs.alerthub.data.ApiResult
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.HubApiClient
import com.impostorlabs.alerthub.util.DeviceTelemetry
import java.util.concurrent.Executors

class HomeAlertsMessagingService : FirebaseMessagingService() {
    private val ioExecutor = Executors.newSingleThreadExecutor()

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val prefs = AppPrefs(applicationContext)
        prefs.fcmToken = token
        if (!prefs.isPaired()) return
        val apiClient = HubApiClient(prefs)
        ioExecutor.execute {
            val telemetry = DeviceTelemetry.collect(applicationContext)
            when (val result = apiClient.registerFcm(token, telemetry)) {
                is ApiResult.Success -> {
                    prefs.fcmRegisteredAt = System.currentTimeMillis() / 1000L
                    prefs.fcmError = ""
                }
                is ApiResult.Error -> {
                    prefs.fcmError = result.message
                }
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        if (message.data.isEmpty()) return
        val appContext = applicationContext
        val prefs = AppPrefs(appContext)
        val db = AlertDatabaseHelper(appContext)
        val apiClient = HubApiClient(prefs)
        NotificationHelper.handleFcmDataPayload(appContext, message.data, db, prefs, apiClient)
    }
}
