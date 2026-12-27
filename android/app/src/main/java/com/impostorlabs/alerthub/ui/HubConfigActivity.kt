package com.impostorlabs.alerthub.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.impostorlabs.alerthub.R
import com.impostorlabs.alerthub.data.AlertChannel
import com.impostorlabs.alerthub.data.ApiResult
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.ChannelConfig
import com.impostorlabs.alerthub.data.HubApiClient
import com.impostorlabs.alerthub.data.RoutingConfig
import com.impostorlabs.alerthub.data.RoutingRule
import com.impostorlabs.alerthub.databinding.ActivityHubConfigBinding
import com.impostorlabs.alerthub.databinding.ItemChannelConfigBinding
import com.impostorlabs.alerthub.databinding.ItemRuleConfigBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HubConfigActivity : AppCompatActivity(), EditRuleBottomSheet.Listener {
    private lateinit var binding: ActivityHubConfigBinding
    private lateinit var prefs: AppPrefs
    private lateinit var apiClient: HubApiClient

    private var draft: RoutingConfig? = null
    private var liveChannels: Map<String, AlertChannel> = emptyMap()
    private var activeTab: Int = TAB_GLOBAL
    private var isSaving: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHubConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        prefs = AppPrefs(this)
        apiClient = HubApiClient(prefs)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSave.setOnClickListener { saveConfigToServer() }
        binding.btnTabGlobal.setOnClickListener { selectTab(TAB_GLOBAL) }
        binding.btnTabRules.setOnClickListener { selectTab(TAB_RULES) }
        binding.btnRetryLoad.setOnClickListener { loadConfigFromServer() }
        binding.btnErrorOpenWeb.setOnClickListener { openWebConfig() }
        binding.btnAddRule.setOnClickListener {
            EditRuleBottomSheet.newInstance(-1, null).show(supportFragmentManager, EditRuleBottomSheet.TAG)
        }
        binding.btnTestRules.setOnClickListener { runRuleTest() }
        binding.btnSendTestPush.setOnClickListener { showTestPushPicker() }

        val modeLabels = listOf(MODE_SHADOW_LABEL, MODE_LIVE_LABEL)
        binding.dropdownMode.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, modeLabels)
        )
        binding.dropdownMode.setOnItemClickListener { _, _, position, _ ->
            val cfg = draft ?: return@setOnItemClickListener
            val newMode = if (position == 1) "cutover_live" else "parallel_shadow"
            draft = cfg.copy(mode = newMode)
            updateModePill(newMode)
        }
        binding.switchFallbackEmail.setOnCheckedChangeListener { _, checked ->
            val cfg = draft ?: return@setOnCheckedChangeListener
            draft = cfg.copy(fallbackEmailEnabled = checked)
        }

        loadConfigFromServer()
    }

    private fun applyEdgeToEdgeInsets() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootHubConfig) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun loadConfigFromServer() {
        binding.loadingContainer.visibility = View.VISIBLE
        binding.errorContainer.visibility = View.GONE
        binding.tabBar.visibility = View.GONE
        binding.scrollGlobal.visibility = View.GONE
        binding.scrollRules.visibility = View.GONE
        binding.btnSave.isEnabled = false

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { apiClient.getConfig() }
            when (result) {
                is ApiResult.Success -> {
                    val data = result.data
                    draft = data.routing
                    liveChannels = data.channels.associateBy { it.id }
                    binding.loadingContainer.visibility = View.GONE
                    binding.errorContainer.visibility = View.GONE
                    binding.tabBar.visibility = View.VISIBLE
                    binding.btnSave.isEnabled = true
                    renderAll()
                    selectTab(activeTab)
                }
                is ApiResult.Error -> {
                    binding.loadingContainer.visibility = View.GONE
                    binding.errorContainer.visibility = View.VISIBLE
                    binding.tvErrorMessage.text = result.message
                }
            }
        }
    }

    private fun selectTab(tab: Int) {
        activeTab = tab
        val isGlobal = tab == TAB_GLOBAL
        binding.scrollGlobal.visibility = if (isGlobal) View.VISIBLE else View.GONE
        binding.scrollRules.visibility = if (isGlobal) View.GONE else View.VISIBLE

        val accent = ContextCompat.getColor(this, R.color.status_info_fg)
        val surface = ContextCompat.getColor(this, R.color.bg_surface)
        val muted = ContextCompat.getColor(this, R.color.text_muted)
        val border = ContextCompat.getColor(this, R.color.border_slate)

        styleTabButton(binding.btnTabGlobal, isGlobal, accent, surface, muted, border)
        styleTabButton(binding.btnTabRules, !isGlobal, accent, surface, muted, border)
    }

    private fun styleTabButton(
        btn: com.google.android.material.button.MaterialButton,
        selected: Boolean,
        accent: Int,
        surface: Int,
        muted: Int,
        border: Int
    ) {
        if (selected) {
            btn.backgroundTintList = ColorStateList.valueOf(surface)
            btn.strokeColor = ColorStateList.valueOf(accent)
            btn.setTextColor(accent)
        } else {
            btn.backgroundTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            btn.strokeColor = ColorStateList.valueOf(border)
            btn.setTextColor(muted)
        }
    }

    private fun renderAll() {
        val cfg = draft ?: return
        binding.btnTabRules.text = getString(R.string.tab_rules, cfg.rules.size)
        updateModePill(cfg.mode)
        binding.dropdownMode.setText(
            if (cfg.mode == "cutover_live") MODE_LIVE_LABEL else MODE_SHADOW_LABEL,
            false
        )
        binding.etAckTimeout.setText(cfg.receiptAckTimeoutSec.toString())
        binding.switchFallbackEmail.isChecked = cfg.fallbackEmailEnabled

        renderChannels(cfg)
        renderRules(cfg)
    }

    private fun updateModePill(mode: String) {
        binding.tvModePill.visibility = View.VISIBLE
        if (mode == "cutover_live") {
            binding.tvModePill.text = "LIVE"
            binding.tvModePill.setTextColor(ContextCompat.getColor(this, R.color.status_ok_fg))
        } else {
            binding.tvModePill.text = "SHADOW"
            binding.tvModePill.setTextColor(ContextCompat.getColor(this, R.color.status_warn_fg))
        }
    }

    private fun renderChannels(cfg: RoutingConfig) {
        binding.channelsContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val nowSec = System.currentTimeMillis() / 1000L

        val keys = cfg.channels.keys.sorted()
        for (chId in keys) {
            val chCfg = cfg.channels[chId] ?: continue
            val live = liveChannels[chId]
            val mutedUntil = live?.mutedUntil ?: 0L
            val isMuted = mutedUntil > nowSec

            val item = ItemChannelConfigBinding.inflate(inflater, binding.channelsContainer, false)
            item.tvChannelLabel.text = chCfg.label
            item.tvChannelId.text = chId
            bindTierBadge(item.tvChannelTier, chCfg.tier)

            val isChat = chCfg.groupMode == "chat"
            item.btnGroupMode.text = if (isChat) "Chat (1 swipe)" else "Individual"
            item.btnGroupMode.setTextColor(
                ContextCompat.getColor(this, if (isChat) R.color.status_ok_fg else R.color.text_secondary)
            )
            item.btnGroupMode.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (isChat) R.color.status_ok_border else R.color.border_slate)
            )
            item.btnGroupMode.setOnClickListener {
                val nextMode = if (chCfg.groupMode == "chat") "individual" else "chat"
                cfg.channels[chId] = chCfg.copy(groupMode = nextMode)
                renderChannels(cfg)
            }

            val fbLabel = when (chCfg.fallbackMode) {
                "app_only" -> "App Only"
                "hub_fallback" -> "Hub Fallback"
                "legacy" -> "Legacy"
                else -> "Inherit"
            }
            val isNonDefaultFb = chCfg.fallbackMode != "inherit"
            item.btnEmailToggle.text = fbLabel
            item.btnEmailToggle.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (chCfg.fallbackMode == "app_only") R.color.status_warn_fg
                    else if (isNonDefaultFb) R.color.status_info_fg
                    else R.color.text_secondary
                )
            )
            item.btnEmailToggle.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this,
                    if (chCfg.fallbackMode == "app_only") R.color.status_warn_border
                    else if (isNonDefaultFb) R.color.status_info_fg
                    else R.color.border_slate
                )
            )
            item.btnEmailToggle.setOnClickListener {
                val modes = listOf("inherit", "app_only", "hub_fallback", "legacy")
                val nextIdx = (modes.indexOf(chCfg.fallbackMode) + 1) % modes.size
                cfg.channels[chId] = chCfg.copy(fallbackMode = modes[nextIdx])
                renderChannels(cfg)
            }

            item.btnMuteToggle.text = if (isMuted) "Unmute" else "Mute 1h"
            item.btnMuteToggle.setTextColor(
                ContextCompat.getColor(this, if (isMuted) R.color.status_warn_fg else R.color.text_secondary)
            )
            item.btnMuteToggle.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (isMuted) R.color.status_warn_border else R.color.border_slate)
            )
            item.btnMuteToggle.setOnClickListener {
                toggleMuteChannel(chId, if (isMuted) 0 else 60)
            }

            binding.channelsContainer.addView(item.root)
        }
    }

    private fun renderRules(cfg: RoutingConfig) {
        binding.rulesContainer.removeAllViews()
        binding.btnTabRules.text = getString(R.string.tab_rules, cfg.rules.size)
        val inflater = LayoutInflater.from(this)

        cfg.rules.forEachIndexed { idx, rule ->
            val item = ItemRuleConfigBinding.inflate(inflater, binding.rulesContainer, false)
            item.tvRuleOrder.text = "#${idx + 1}"
            item.tvRuleId.text = rule.id
            item.tvRuleDesc.text = rule.description.ifBlank { rule.sources.joinToString(", ") }
            bindTierBadge(item.tvRuleTier, rule.tier)

            val metaParts = mutableListOf<String>()
            metaParts.add(rule.channel)
            if (rule.flapHoldSec > 0) metaParts.add("hold ${rule.flapHoldSec}s")
            if (rule.pattern.isNotBlank()) metaParts.add("/${rule.pattern}/")
            item.tvRuleMeta.text = metaParts.joinToString(" · ")

            item.btnMoveUp.isEnabled = idx > 0
            item.btnMoveUp.alpha = if (idx > 0) 1f else 0.3f
            item.btnMoveDown.isEnabled = idx < cfg.rules.lastIndex
            item.btnMoveDown.alpha = if (idx < cfg.rules.lastIndex) 1f else 0.3f

            item.btnMoveUp.setOnClickListener { moveRule(idx, -1) }
            item.btnMoveDown.setOnClickListener { moveRule(idx, 1) }

            item.switchRuleEnabled.isChecked = rule.enabled
            item.switchRuleEnabled.setOnCheckedChangeListener { _, checked ->
                cfg.rules[idx] = rule.copy(enabled = checked)
            }

            item.cardRule.setOnClickListener {
                EditRuleBottomSheet.newInstance(idx, rule)
                    .show(supportFragmentManager, EditRuleBottomSheet.TAG)
            }

            binding.rulesContainer.addView(item.root)
        }
    }

    private fun moveRule(idx: Int, delta: Int) {
        val cfg = draft ?: return
        val target = idx + delta
        if (target !in cfg.rules.indices) return
        val moved = cfg.rules.removeAt(idx)
        cfg.rules.add(target, moved)
        renderRules(cfg)
    }

    override fun onRuleSaved(index: Int, rule: RoutingRule) {
        val cfg = draft ?: return
        if (index in cfg.rules.indices) {
            cfg.rules[index] = rule
        } else {
            val insertAt = (cfg.rules.size - 1).coerceAtLeast(0)
            cfg.rules.add(insertAt, rule)
        }
        renderRules(cfg)
        Toast.makeText(this, "Rule updated in draft — tap Save to apply", Toast.LENGTH_SHORT).show()
    }

    override fun onRuleDeleted(index: Int) {
        val cfg = draft ?: return
        if (index in cfg.rules.indices) {
            cfg.rules.removeAt(index)
            renderRules(cfg)
            Toast.makeText(this, "Rule removed from draft — tap Save to apply", Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncMetaFields(): RoutingConfig? {
        val cfg = draft ?: return null
        val timeout = binding.etAckTimeout.text?.toString()?.trim()?.toIntOrNull()
        if (timeout == null || timeout !in 5..3600) {
            Toast.makeText(this, "ACK timeout must be between 5 and 3600 seconds", Toast.LENGTH_SHORT).show()
            return null
        }
        val updated = cfg.copy(
            receiptAckTimeoutSec = timeout,
            fallbackEmailEnabled = binding.switchFallbackEmail.isChecked
        )
        draft = updated
        return updated
    }

    private fun saveConfigToServer() {
        if (isSaving) return
        val cfg = syncMetaFields() ?: return
        isSaving = true
        binding.btnSave.isEnabled = false
        binding.btnSave.text = "..."

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { apiClient.saveConfig(cfg) }
            isSaving = false
            binding.btnSave.isEnabled = true
            binding.btnSave.text = getString(R.string.btn_save)
            when (result) {
                is ApiResult.Success -> {
                    draft = result.data.routing
                    renderAll()
                    Toast.makeText(
                        this@HubConfigActivity,
                        "Saved routing.yaml and hot-reloaded",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                is ApiResult.Error -> {
                    AlertDialog.Builder(this@HubConfigActivity)
                        .setTitle("Save Failed")
                        .setMessage(result.message)
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun toggleMuteChannel(channelId: String, minutes: Int) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { apiClient.muteChannel(channelId, minutes) }
            when (result) {
                is ApiResult.Success -> {
                    val existing = liveChannels[channelId]
                    val updated = existing?.copy(mutedUntil = result.data.mutedUntil)
                        ?: AlertChannel(channelId, channelId, "silent_tick", 0, 0, result.data.mutedUntil)
                    liveChannels = liveChannels + (channelId to updated)
                    draft?.let { renderChannels(it) }
                    val msg = if (minutes > 0) "Muted $channelId for ${minutes}m" else "Unmuted $channelId"
                    Toast.makeText(this@HubConfigActivity, msg, Toast.LENGTH_SHORT).show()
                }
                is ApiResult.Error -> {
                    Toast.makeText(this@HubConfigActivity, "Mute failed: ${result.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun runRuleTest() {
        val cfg = syncMetaFields() ?: return
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { apiClient.testRules(cfg) }
            when (result) {
                is ApiResult.Success -> {
                    val matches = result.data
                    val summary = if (matches.isEmpty()) {
                        "No recent events available to test."
                    } else {
                        matches.joinToString("\n\n") { m ->
                            "${m.title}\n  [${m.source}] -> ${m.ruleId} (${m.tier} / ${m.channelId})"
                        }
                    }
                    AlertDialog.Builder(this@HubConfigActivity)
                        .setTitle("Test Match (${matches.size} recent events)")
                        .setMessage(summary)
                        .setPositiveButton("Close", null)
                        .show()
                }
                is ApiResult.Error -> {
                    Toast.makeText(this@HubConfigActivity, "Test failed: ${result.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showTestPushPicker() {
        val labels = arrayOf(
            "Urgent (HIGH)",
            "Auto-Clear Warning",
            "Cancel / Resolve Test",
            "Silent Tick (NORMAL)"
        )
        val kinds = arrayOf("urgent", "active_autoclear", "cancel", "silent_tick")
        AlertDialog.Builder(this)
            .setTitle("Send Test Push")
            .setItems(labels) { _, which ->
                val kind = kinds[which]
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) { apiClient.sendTestPush(kind) }
                    when (res) {
                        is ApiResult.Success -> {
                            Toast.makeText(
                                this@HubConfigActivity,
                                "Test '$kind' sent (${res.data.disposition})",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        is ApiResult.Error -> {
                            Toast.makeText(
                                this@HubConfigActivity,
                                "Test push failed: ${res.message}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun bindTierBadge(tv: android.widget.TextView, tier: String) {
        tv.text = tier.uppercase()
        val fgRes = when (tier) {
            "urgent" -> R.color.status_err_fg
            "active_warning" -> R.color.status_warn_fg
            "active_autoclear" -> R.color.status_unknown_fg
            "email_todo_ping" -> R.color.status_ok_fg
            else -> R.color.text_secondary
        }
        tv.setTextColor(ContextCompat.getColor(this, fgRes))
    }

    private fun openWebConfig() {
        val url = "${prefs.serverUrl.trimEnd('/')}/config"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No browser available", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val TAB_GLOBAL = 0
        private const val TAB_RULES = 1
        private const val MODE_SHADOW_LABEL = "parallel_shadow (suppress Hub emails/SMS)"
        private const val MODE_LIVE_LABEL = "cutover_live (active Hub emails/SMS)"
    }
}
