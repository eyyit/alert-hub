package com.impostorlabs.alerthub.push

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.impostorlabs.alerthub.data.AlertDatabaseHelper
import com.impostorlabs.alerthub.data.ApiResult
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.HubApiClient
import java.util.concurrent.TimeUnit

class ServerWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = AppPrefs(applicationContext)
        val apiClient = HubApiClient(prefs)
        val now = System.currentTimeMillis() / 1000L
        prefs.lastHealthCheckAt = now

        when (val health = apiClient.health()) {
            is ApiResult.Success -> {
                val resp = health.data
                if (resp.ok) {
                    prefs.healthConsecutiveFailures = 0
                    prefs.hubUnreachable = false
                    prefs.lastHealthOk = true
                    prefs.lastHealthMode = resp.mode
                    prefs.fcmConfiguredOnServer = resp.fcmConfigured
                    prefs.tasksApiConfiguredOnServer = resp.tasksApiConfigured
                    NotificationHelper.cancelWatchdogUnreachableNotification(applicationContext)
                    cancelRecoveryCheck(applicationContext)
                    if (prefs.isPaired()) {
                        performBackgroundSync(applicationContext, prefs, apiClient, now)
                    }
                } else {
                    recordFailure(applicationContext, prefs)
                }
            }
            is ApiResult.Error -> {
                recordFailure(applicationContext, prefs)
            }
        }
        return Result.success()
    }

    private fun recordFailure(context: Context, prefs: AppPrefs) {
        val failures = prefs.healthConsecutiveFailures + 1
        prefs.healthConsecutiveFailures = failures
        prefs.lastHealthOk = false
        if (failures >= FAILURE_THRESHOLD) {
            prefs.hubUnreachable = true
            NotificationHelper.showWatchdogUnreachableNotification(context, prefs.serverUrl)
            val delayMin = recoveryDelayMinutes(failures)
            if (delayMin != null) {
                scheduleRecoveryCheck(context, delayMin)
            }
        }
    }

    private fun performBackgroundSync(
        context: Context,
        prefs: AppPrefs,
        apiClient: HubApiClient,
        now: Long
    ) {
        when (val sync = apiClient.sync(since = 0L, limit = 200)) {
            is ApiResult.Success -> {
                val data = sync.data
                val db = AlertDatabaseHelper(context)
                val autoCleared = db.replaceSyncedState(
                    channels = data.channels,
                    active = data.active,
                    snoozed = data.snoozed,
                    ticks = data.ticks,
                    fullSnapshot = true,
                    nowSeconds = now
                )
                for (dedupKey in autoCleared) {
                    NotificationHelper.cancelEventNotification(context, db, dedupKey)
                }
                prefs.lastSyncAt = now
                if (data.firebaseConfig != null && data.firebaseConfig.isValid()) {
                    val prev = prefs.getFirebaseConfig()
                    if (prev != data.firebaseConfig || prefs.fcmToken.isBlank()) {
                        prefs.saveFirebaseConfig(data.firebaseConfig)
                        FirebaseInitializer.fetchAndRegisterToken(context, prefs, apiClient)
                    }
                }
            }
            is ApiResult.Error -> Unit
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "home_alerts_watchdog"
        const val UNIQUE_RECOVERY_WORK_NAME = "home_alerts_watchdog_recovery"
        const val FAILURE_THRESHOLD = 2

        internal fun recoveryDelayMinutes(consecutiveFailures: Int): Long? {
            return when (consecutiveFailures) {
                FAILURE_THRESHOLD -> 2L
                FAILURE_THRESHOLD + 1 -> 5L
                FAILURE_THRESHOLD + 2 -> 10L
                else -> null
            }
        }

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<ServerWatchdogWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun scheduleRecoveryCheck(context: Context, delayMinutes: Long) {
            runCatching {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = OneTimeWorkRequestBuilder<ServerWatchdogWorker>()
                    .setConstraints(constraints)
                    .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_RECOVERY_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request
                )
            }
        }

        fun cancelRecoveryCheck(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .cancelUniqueWork(UNIQUE_RECOVERY_WORK_NAME)
            }
        }
    }
}
