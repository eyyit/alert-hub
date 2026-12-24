package com.impostorlabs.alerthub.util

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import org.json.JSONObject

data class BatteryTelemetry(
    val batteryPct: Int,
    val powerSaveMode: Boolean,
    val unrestrictedBattery: Boolean
) {
    fun toJson(): JSONObject {
        return JSONObject()
            .put("battery_pct", batteryPct)
            .put("power_save_mode", powerSaveMode)
            .put("unrestricted_battery", unrestrictedBattery)
    }
}

object DeviceTelemetry {
    fun collect(context: Context): BatteryTelemetry {
        val batteryPct = readBatteryPct(context)
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val powerSaveMode = try {
            powerManager?.isPowerSaveMode ?: false
        } catch (_: Throwable) {
            false
        }
        val unrestricted = try {
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        } catch (_: Throwable) {
            false
        }
        return BatteryTelemetry(
            batteryPct = batteryPct,
            powerSaveMode = powerSaveMode,
            unrestrictedBattery = unrestricted
        )
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return try {
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun readBatteryPct(context: Context): Int {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val capacity = try {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: Int.MIN_VALUE
        } catch (_: Throwable) {
            Int.MIN_VALUE
        }
        if (capacity in 0..100) {
            return capacity
        }
        val sticky = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Throwable) {
            null
        }
        if (sticky != null) {
            val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                return ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
            }
        }
        return 0
    }
}
