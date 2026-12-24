package com.impostorlabs.alerthub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlayPolicyManifestTest {
    private fun loadManifest(): String {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate AndroidManifest.xml from ${File(".").absolutePath}")
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun manifestCompliesWithPlayStorePermissionPolicies() {
        val xml = loadManifest()
        assertFalse(
            "Must not declare Play-restricted REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            xml.contains("REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")
        )
        assertTrue(
            "Must explicitly remove transitive FOREGROUND_SERVICE permission",
            xml.contains("""android:name="android.permission.FOREGROUND_SERVICE" tools:node="remove"""")
        )
        assertTrue(
            "Must explicitly remove AD_ID permission",
            xml.contains("""android:name="com.google.android.gms.permission.AD_ID" tools:node="remove"""")
        )
        assertTrue(
            "Must remove WorkManager SystemForegroundService",
            xml.contains("androidx.work.impl.foreground.SystemForegroundService") &&
                xml.contains("""tools:node="remove"""")
        )
    }
}
