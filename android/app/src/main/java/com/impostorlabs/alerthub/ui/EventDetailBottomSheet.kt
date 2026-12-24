package com.impostorlabs.alerthub.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.impostorlabs.alerthub.R
import com.impostorlabs.alerthub.data.AlertDatabaseHelper
import com.impostorlabs.alerthub.data.AlertEvent
import com.impostorlabs.alerthub.data.ApiResult
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.HubApiClient
import com.impostorlabs.alerthub.data.TimelineEntry
import com.impostorlabs.alerthub.databinding.BottomSheetEventDetailBinding
import com.impostorlabs.alerthub.util.SnoozePreset
import com.impostorlabs.alerthub.util.TimeFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class EventDetailBottomSheet : BottomSheetDialogFragment() {
    interface Listener {
        fun onSheetSnooze(event: AlertEvent, minutes: Int, label: String)
        fun onSheetUnsnooze(event: AlertEvent)
        fun onSheetTask(event: AlertEvent)
        fun onSheetSilence30m(event: AlertEvent)
    }

    private var _binding: BottomSheetEventDetailBinding? = null
    private val binding get() = _binding!!
    private var currentEvent: AlertEvent? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetEventDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val dedupKey = arguments?.getString(ARG_DEDUP_KEY).orEmpty()
        val eventId = arguments?.getString(ARG_EVENT_ID).orEmpty()
        val db = AlertDatabaseHelper(requireContext())
        val initial = if (dedupKey.isNotBlank()) {
            db.getEventByDedupKey(dedupKey)
        } else {
            null
        } ?: if (eventId.isNotBlank()) {
            db.getEventById(eventId)
        } else {
            null
        }

        if (initial != null) {
            currentEvent = initial
            bindEvent(initial)
            wireButtons(initial)
        }

        val prefs = AppPrefs(requireContext())
        val fetchId = initial?.eventId?.ifBlank { eventId } ?: eventId
        if (prefs.isPaired() && fetchId.isNotBlank()) {
            lifecycleScope.launch {
                val client = HubApiClient(prefs)
                val result = withContext(Dispatchers.IO) { client.getEvent(fetchId) }
                if (!isAdded || _binding == null) return@launch
                if (result is ApiResult.Success) {
                    val fresh = result.data
                    withContext(Dispatchers.IO) { db.upsertEvent(fresh) }
                    currentEvent = fresh
                    bindEvent(fresh)
                    wireButtons(fresh)
                }
            }
        }
    }

    private fun bindEvent(event: AlertEvent) {
        val ctx = requireContext()
        val style = SeverityStyles.forEvent(event.severity, event.state)
        binding.tvSheetSeverity.text = style.label
        binding.tvSheetSeverity.setTextColor(ContextCompat.getColor(ctx, style.badgeTextColorRes))
        val badgeBg = (binding.tvSheetSeverity.background?.mutate() as? GradientDrawable)
            ?: GradientDrawable().apply { cornerRadius = 6f * resources.displayMetrics.density }
        badgeBg.setColor(ContextCompat.getColor(ctx, style.badgeBgColorRes))
        binding.tvSheetSeverity.background = badgeBg

        val headerParts = listOf(event.channelLabel, event.host).filter { it.isNotBlank() }
        binding.tvSheetChannelHost.text = headerParts.joinToString(" · ")
        binding.tvSheetTitle.text = TimeFormat.stripEmDashes(event.title)

        if (event.subtitle.isNotBlank()) {
            binding.tvSheetSubtitle.text = TimeFormat.stripEmDashes(event.subtitle)
            binding.tvSheetSubtitle.visibility = View.VISIBLE
        } else {
            binding.tvSheetSubtitle.visibility = View.GONE
        }

        val now = System.currentTimeMillis() / 1000L
        binding.tvKpiState.text = event.state.uppercase()
        binding.tvKpiHost.text = event.host.ifBlank { "Local" }
        val durationEnd = event.resolvedAt ?: now
        val durationSec = if (event.occurredAt > 0L) (durationEnd - event.occurredAt).coerceAtLeast(0L) else 0L
        binding.tvKpiDuration.text = TimeFormat.formatDuration(durationSec)

        val outputText = event.output.ifBlank { event.plainBody }.trim()
        binding.tvSheetOutput.text = if (outputText.isNotEmpty()) {
            TimeFormat.stripEmDashes(outputText)
        } else {
            getString(R.string.no_output)
        }

        populateDetails(event)
        populateTimeline(event, now)
    }

    private fun populateDetails(event: AlertEvent) {
        val container = binding.containerDetails
        container.removeAllViews()
        val rows = mutableListOf<Pair<String, String>>()
        if (event.channelLabel.isNotBlank()) rows.add("Channel" to event.channelLabel)
        if (event.tier.isNotBlank()) rows.add("Tier" to event.tier)
        if (event.occurredAt > 0L) {
            rows.add("Occurred" to TimeFormat.formatDateTime12h(event.occurredAt))
        }
        if (event.snoozedUntil != null && event.snoozedUntil > 0L) {
            rows.add("Snoozed Until" to TimeFormat.formatDateTime12h(event.snoozedUntil))
        }
        if (event.incidentId.isNotBlank()) rows.add("Incident" to event.incidentId)
        if (event.dedupKey.isNotBlank()) rows.add("Dedup Key" to event.dedupKey)

        try {
            val detailsObj = JSONObject(event.detailsJson)
            val keys = detailsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = detailsObj.opt(key)?.toString().orEmpty()
                if (value.isNotBlank() && value != "null") {
                    rows.add(key to TimeFormat.stripEmDashes(value))
                }
            }
        } catch (_: Throwable) {
            // Keep baseline metadata rows.
        }

        val ctx = requireContext()
        rows.forEachIndexed { idx, (key, value) ->
            val rowLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                if (idx > 0) setPadding(0, dp(6), 0, 0)
            }
            val tvKey = TextView(ctx).apply {
                text = key
                setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.38f)
            }
            val tvVal = TextView(ctx).apply {
                text = value
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                textSize = 12f
                setTextIsSelectable(true)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.62f)
            }
            rowLayout.addView(tvKey)
            rowLayout.addView(tvVal)
            container.addView(rowLayout)
        }
    }

    private fun populateTimeline(event: AlertEvent, now: Long) {
        val container = binding.containerTimeline
        container.removeAllViews()
        val entries = mutableListOf<TimelineEntry>()
        try {
            val arr = JSONArray(event.timelineJson)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val ts = HubApiClient.parseEpochSeconds(obj, "time").let {
                    if (it > 0L) it else HubApiClient.parseEpochSeconds(obj, "at")
                }
                val label = obj.optString("label").ifBlank { obj.optString("event", "Update") }
                val detail = obj.optString("detail", "")
                entries.add(TimelineEntry(ts, TimeFormat.stripEmDashes(label), TimeFormat.stripEmDashes(detail)))
            }
        } catch (_: Throwable) {
            // Fall through to synthesized lifecycle milestones.
        }

        if (entries.isEmpty()) {
            if (event.occurredAt > 0L) {
                entries.add(TimelineEntry(event.occurredAt, "Triggered", event.severity.uppercase()))
            }
            if (event.ackedAt != null && event.ackedAt > 0L) {
                entries.add(TimelineEntry(event.ackedAt, "Acknowledged", ""))
            }
            if (event.snoozedUntil != null && event.snoozedUntil > 0L) {
                entries.add(TimelineEntry(event.snoozedUntil, "Snoozed until", ""))
            }
            if (event.resolvedAt != null && event.resolvedAt > 0L) {
                entries.add(TimelineEntry(event.resolvedAt, "Resolved", "Auto-cleared"))
            } else if (event.updatedAt > event.occurredAt) {
                entries.add(TimelineEntry(event.updatedAt, "Last updated", event.state.uppercase()))
            }
        }

        val ctx = requireContext()
        entries.forEachIndexed { idx, entry ->
            val rowLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                if (idx > 0) setPadding(0, dp(6), 0, 0)
            }
            val tvTime = TextView(ctx).apply {
                text = if (entry.epochSeconds > 0L) {
                    TimeFormat.formatDateTime12h(entry.epochSeconds, now)
                } else {
                    ""
                }
                setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.44f)
            }
            val labelText = if (entry.detail.isNotBlank()) {
                "${entry.label}: ${entry.detail}"
            } else {
                entry.label
            }
            val tvLabel = TextView(ctx).apply {
                text = labelText
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.56f)
            }
            rowLayout.addView(tvTime)
            rowLayout.addView(tvLabel)
            container.addView(rowLayout)
        }
    }

    private fun wireButtons(event: AlertEvent) {
        if (event.state == "snoozed") {
            binding.btnSheetSnooze.setText(R.string.action_unsnooze)
            binding.btnSheetSnooze.setOnClickListener {
                (activity as? Listener)?.onSheetUnsnooze(currentEvent ?: event)
                dismissAllowingStateLoss()
            }
        } else {
            binding.btnSheetSnooze.setText(R.string.action_snooze)
            binding.btnSheetSnooze.setOnClickListener { anchor ->
                showSnoozeMenu(anchor, currentEvent ?: event)
            }
        }

        binding.btnSheetTask.setOnClickListener {
            (activity as? Listener)?.onSheetTask(currentEvent ?: event)
            dismissAllowingStateLoss()
        }

        binding.btnSheetSilence.setOnClickListener {
            (activity as? Listener)?.onSheetSilence30m(currentEvent ?: event)
            dismissAllowingStateLoss()
        }

        val deepLink = event.deepLinkUrl.trim()
        val hasLink = deepLink.startsWith("https://") || deepLink.startsWith("http://")
        binding.btnSheetOpen.isEnabled = hasLink
        binding.btnSheetOpen.alpha = if (hasLink) 1.0f else 0.45f
        binding.btnSheetOpen.setOnClickListener {
            if (!hasLink) {
                Toast.makeText(requireContext(), R.string.no_deep_link, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(deepLink)))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(requireContext(), R.string.no_deep_link, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showSnoozeMenu(anchor: View, event: AlertEvent) {
        val popup = PopupMenu(requireContext(), anchor)
        SnoozePreset.entries.forEachIndexed { idx, preset ->
            popup.menu.add(0, idx, idx, preset.label)
        }
        popup.setOnMenuItemClickListener { item ->
            val preset = SnoozePreset.entries.getOrNull(item.itemId) ?: return@setOnMenuItemClickListener false
            val minutes = TimeFormat.computeSnoozePresetMinutes(preset)
            (activity as? Listener)?.onSheetSnooze(event, minutes, preset.label)
            dismissAllowingStateLoss()
            true
        }
        popup.show()
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "EventDetailBottomSheet"
        private const val ARG_EVENT_ID = "arg_event_id"
        private const val ARG_DEDUP_KEY = "arg_dedup_key"

        fun newInstance(eventId: String, dedupKey: String): EventDetailBottomSheet {
            return EventDetailBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_EVENT_ID, eventId)
                    putString(ARG_DEDUP_KEY, dedupKey)
                }
            }
        }
    }
}
