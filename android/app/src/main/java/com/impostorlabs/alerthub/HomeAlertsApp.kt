package com.impostorlabs.alerthub

import android.app.Application
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.push.FirebaseInitializer
import com.impostorlabs.alerthub.push.NotificationHelper
import com.impostorlabs.alerthub.push.ServerWatchdogWorker

class HomeAlertsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = AppPrefs(this)
        NotificationHelper.ensureChannel(
            this,
            NotificationHelper.WATCHDOG_CHANNEL_ID,
            getString(R.string.watchdog_channel_name),
            "urgent"
        )
        if (prefs.isPaired() && prefs.getFirebaseConfig() != null) {
            FirebaseInitializer.ensureInitialized(this, prefs)
        }
        ServerWatchdogWorker.schedulePeriodic(this)
    }
}
