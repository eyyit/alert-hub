package com.impostorlabs.alerthub.ui

import android.app.Dialog
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.impostorlabs.alerthub.BuildConfig
import com.impostorlabs.alerthub.R
import com.impostorlabs.alerthub.data.ApiResult
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.HubApiClient
import com.impostorlabs.alerthub.databinding.DialogPairBinding
import com.impostorlabs.alerthub.push.FirebaseInitializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PairDialogFragment : DialogFragment() {
    interface Listener {
        fun onPairingComplete()
    }

    private var _binding: DialogPairBinding? = null
    private val binding get() = _binding!!

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        _binding = DialogPairBinding.inflate(LayoutInflater.from(requireContext()))
        val prefs = AppPrefs(requireContext())
        binding.etServerUrl.setText(prefs.serverUrl)
        val defaultDevice = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { !it.isNullOrBlank() }
            .joinToString(" ")
            .ifBlank { "Android Device" }
        binding.etDeviceName.setText(defaultDevice)

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.pair_dialog_title)
            .setView(binding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_pair, null)
            .create()

        dialog.setOnShowListener {
            val btn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            btn.setOnClickListener { submitPairing(dialog, prefs) }
        }
        return dialog
    }

    private fun submitPairing(dialog: AlertDialog, prefs: AppPrefs) {
        val serverUrl = AppPrefs.normalizeUrl(binding.etServerUrl.text?.toString().orEmpty())
        val code = binding.etPairingCode.text?.toString().orEmpty().trim()
        val deviceName = binding.etDeviceName.text?.toString().orEmpty().trim().ifBlank { "Android" }

        if (!serverUrl.startsWith("https://") && !serverUrl.startsWith("http://")) {
            showError("Server URL must start with https:// or http://")
            return
        }
        if (code.isBlank()) {
            showError("Enter the pairing code shown on the Hub web config.")
            return
        }

        val btn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        btn.isEnabled = false
        btn.text = getString(R.string.pair_in_progress)
        binding.tvPairError.visibility = View.GONE

        lifecycleScope.launch {
            val client = HubApiClient(
                baseUrlProvider = { serverUrl },
                tokenProvider = { "" }
            )
            val result = withContext(Dispatchers.IO) {
                client.pair(
                    pairingCode = code,
                    deviceName = deviceName,
                    appVersion = BuildConfig.VERSION_NAME
                )
            }
            if (!isAdded || _binding == null) return@launch
            when (result) {
                is ApiResult.Success -> {
                    val resp = result.data
                    if (!resp.ok || resp.deviceToken.isBlank()) {
                        btn.isEnabled = true
                        btn.text = getString(R.string.action_pair)
                        showError("Hub rejected pairing request.")
                        return@launch
                    }
                    prefs.savePairing(resp.copy(serverUrl = resp.serverUrl.ifBlank { serverUrl }))
                    val authedClient = HubApiClient(prefs)
                    FirebaseInitializer.fetchAndRegisterToken(requireContext(), prefs, authedClient)
                    (activity as? Listener)?.onPairingComplete()
                    (parentFragment as? Listener)?.onPairingComplete()
                    dismissAllowingStateLoss()
                }
                is ApiResult.Error -> {
                    btn.isEnabled = true
                    btn.text = getString(R.string.action_pair)
                    showError(result.message)
                }
            }
        }
    }

    private fun showError(msg: String) {
        binding.tvPairError.text = msg
        binding.tvPairError.visibility = View.VISIBLE
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "PairDialogFragment"
    }
}
