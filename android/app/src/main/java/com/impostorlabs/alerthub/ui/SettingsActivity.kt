package com.impostorlabs.alerthub.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.impostorlabs.alerthub.BuildConfig
import com.impostorlabs.alerthub.R
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.SwipeAction
import com.impostorlabs.alerthub.databinding.ActivitySettingsBinding
import com.impostorlabs.alerthub.push.NotificationHelper
import com.impostorlabs.alerthub.util.DeviceTelemetry
import com.impostorlabs.alerthub.util.TimeFormat

class SettingsActivity : AppCompatActivity(), PairDialogFragment.Listener {
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: AppPrefs

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        refreshResilienceStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        prefs = AppPrefs(this)

        binding.btnBack.setOnClickListener { finish() }
        setupGestureDropdowns()
        setupResilienceActions()
        binding.tvAppVersion.text = "Alert Hub ${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID})"

        refreshGesturePreview()
        refreshResilienceStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshResilienceStatus()
    }

    private fun applyEdgeToEdgeInsets() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootSettings) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun setupGestureDropdowns() {
        val labels = SwipeAction.entries.map { it.label }
        val rightAdapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, labels)
        val leftAdapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, labels)

        binding.dropdownSwipeRight.setAdapter(rightAdapter)
        binding.dropdownSwipeLeft.setAdapter(leftAdapter)
        binding.dropdownSwipeRight.setText(prefs.swipeRightAction.label, false)
        binding.dropdownSwipeLeft.setText(prefs.swipeLeftAction.label, false)

        binding.dropdownSwipeRight.setOnItemClickListener { _, _, position, _ ->
            val chosen = SwipeAction.entries.getOrNull(position) ?: return@setOnItemClickListener
            prefs.swipeRightAction = chosen
            refreshGesturePreview()
        }
        binding.dropdownSwipeLeft.setOnItemClickListener { _, _, position, _ ->
            val chosen = SwipeAction.entries.getOrNull(position) ?: return@setOnItemClickListener
            prefs.swipeLeftAction = chosen
            refreshGesturePreview()
        }

        binding.switchSilentTicks.isChecked = prefs.postSilentTicksToShade
        binding.switchSilentTicks.setOnCheckedChangeListener { _, checked ->
            prefs.postSilentTicksToShade = checked
        }
    }

    private fun refreshGesturePreview() {
        val rightSpec = SwipeGestureHelper.swipeSpecFor(prefs.swipeRightAction)
        val leftSpec = SwipeGestureHelper.swipeSpecFor(prefs.swipeLeftAction)

        val leftBg = binding.previewLeftTrack.background?.mutate() as? GradientDrawable
        leftBg?.setColor(ContextCompat.getColor(this, rightSpec.colorRes))
        binding.ivPreviewLeftIcon.setImageResource(rightSpec.iconRes)
        binding.tvPreviewLeftLabel.text = prefs.swipeRightAction.shortLabel

        val rightBg = binding.previewRightTrack.background?.mutate() as? GradientDrawable
        rightBg?.setColor(ContextCompat.getColor(this, leftSpec.colorRes))
        binding.ivPreviewRightIcon.setImageResource(leftSpec.iconRes)
        binding.tvPreviewRightLabel.text = prefs.swipeLeftAction.shortLabel
    }

    private fun setupResilienceActions() {
        binding.btnFixBattery.setOnClickListener { requestUnrestrictedBattery() }
        binding.btnRequestNotif.setOnClickListener { requestNotifPermissionOrSettings() }
        binding.btnRepair.setOnClickListener {
            PairDialogFragment().show(supportFragmentManager, PairDialogFragment.TAG)
        }
        binding.btnHubConfig.setOnClickListener { authenticateAndOpenHubConfig() }
        binding.btnOpenWebConfig.setOnClickListener { openWebRoutingConfig() }
    }

    private fun authenticateAndOpenHubConfig() {
        if (!prefs.isPaired()) {
            Toast.makeText(this, "Pair this device first", Toast.LENGTH_SHORT).show()
            return
        }
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val bm = BiometricManager.from(this)
        if (bm.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            startActivity(Intent(this, HubConfigActivity::class.java))
            return
        }
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    startActivity(Intent(this@SettingsActivity, HubConfigActivity::class.java))
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    ) {
                        Toast.makeText(this@SettingsActivity, errString, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.biometric_title))
            .setSubtitle(getString(R.string.biometric_subtitle))
            .setAllowedAuthenticators(authenticators)
            .build()
        prompt.authenticate(info)
    }

    private fun refreshResilienceStatus() {
        val unrestricted = DeviceTelemetry.isIgnoringBatteryOptimizations(this)
        if (unrestricted) {
            binding.tvBatteryStatus.text = getString(R.string.battery_unrestricted)
            binding.tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok_fg))
            binding.btnFixBattery.visibility = View.GONE
        } else {
            binding.tvBatteryStatus.text = getString(R.string.battery_optimized)
            binding.tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn_fg))
            binding.btnFixBattery.visibility = View.VISIBLE
        }

        val notifAllowed = NotificationHelper.hasNotificationPermission(this)
        if (notifAllowed) {
            binding.tvNotifPermStatus.text = getString(R.string.notif_allowed)
            binding.tvNotifPermStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok_fg))
            binding.btnRequestNotif.visibility = View.GONE
        } else {
            binding.tvNotifPermStatus.text = getString(R.string.notif_blocked)
            binding.tvNotifPermStatus.setTextColor(ContextCompat.getColor(this, R.color.status_err_fg))
            binding.btnRequestNotif.visibility = View.VISIBLE
        }

        val fcmText = when {
            !prefs.isPaired() -> "Not paired"
            prefs.fcmRegisteredAt > 0L -> {
                val ts = TimeFormat.formatDateTime12h(prefs.fcmRegisteredAt)
                "Registered ($ts)"
            }
            prefs.fcmError.isNotBlank() -> prefs.fcmError
            !prefs.fcmConfiguredOnServer -> "Gmail fallback active (Hub FCM not configured yet)"
            else -> "Pending registration"
        }
        binding.tvFcmStatus.text = fcmText

        val watchdogText = if (prefs.lastHealthCheckAt > 0L) {
            val state = if (prefs.lastHealthOk) "OK" else "Failed (${prefs.healthConsecutiveFailures})"
            val ts = TimeFormat.formatDateTime12h(prefs.lastHealthCheckAt)
            "${getString(R.string.watchdog_cadence)} · Last check: $ts ($state)"
        } else {
            "${getString(R.string.watchdog_cadence)} · Waiting for first run"
        }
        binding.tvWatchdogStatus.text = watchdogText

        val pairedSummary = if (prefs.isPaired()) {
            "Server: ${prefs.serverUrl} · Device ID: ${prefs.deviceId.ifBlank { "paired" }}"
        } else {
            "Server: ${prefs.serverUrl} · Not paired"
        }
        binding.tvServerUrlSummary.text = pairedSummary
    }

    private fun requestUnrestrictedBattery() {
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        try {
            startActivity(details)
            Toast.makeText(this, "Tap App battery usage -> Unrestricted", Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                Toast.makeText(this, "Tap App battery usage -> Unrestricted", Toast.LENGTH_LONG).show()
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "Open Android Battery settings manually", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun requestNotifPermissionOrSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
            try {
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "Open app notifications manually", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openWebRoutingConfig() {
        val url = "${prefs.serverUrl.trimEnd('/')}/config"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No browser available", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPairingComplete() {
        refreshResilienceStatus()
        Toast.makeText(this, "Device paired", Toast.LENGTH_SHORT).show()
    }
}
