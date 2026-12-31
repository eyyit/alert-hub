package com.impostorlabs.alerthub.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.BaseTransientBottomBar
import com.google.android.material.snackbar.Snackbar
import com.impostorlabs.alerthub.R
import com.impostorlabs.alerthub.data.AlertChannel
import com.impostorlabs.alerthub.data.AlertDatabaseHelper
import com.impostorlabs.alerthub.data.AlertEvent
import com.impostorlabs.alerthub.data.ApiResult
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.FeedItem
import com.impostorlabs.alerthub.data.HubApiClient
import com.impostorlabs.alerthub.data.SwipeAction
import com.impostorlabs.alerthub.databinding.ActivityMainBinding
import com.impostorlabs.alerthub.push.FirebaseInitializer
import com.impostorlabs.alerthub.push.NotificationHelper
import com.impostorlabs.alerthub.push.ServerWatchdogWorker
import com.impostorlabs.alerthub.util.GoogleTaskHelper
import com.impostorlabs.alerthub.util.SnoozePreset
import com.impostorlabs.alerthub.util.TimeFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(),
    PairDialogFragment.Listener,
    EventDetailBottomSheet.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var db: AlertDatabaseHelper
    private lateinit var apiClient: HubApiClient
    private lateinit var adapter: FeedAdapter

    private var selectedChannelId: String? = null
    private var filterQuery: String = ""
    private var isRebuildingChips = false
    private val hiddenForPendingTask = mutableSetOf<String>()

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        renderStatusPill()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        prefs = AppPrefs(this)
        db = AlertDatabaseHelper(this)
        apiClient = HubApiClient(prefs)

        setupRecycler()
        setupListeners()
        if (savedInstanceState != null) {
            selectedChannelId = savedInstanceState.getString(STATE_SELECTED_CHANNEL)
            filterQuery = savedInstanceState.getString(STATE_FILTER_QUERY).orEmpty()
            if (filterQuery.isNotEmpty()) {
                binding.etFilterQuery.setText(filterQuery)
                binding.etFilterQuery.setSelection(filterQuery.length)
            }
        }
        updateFilterBarVisualState()
        renderAll()
        handleIncomingIntent(intent)

        if (prefs.isPaired()) {
            maybeRequestNotifPermission()
            refreshFromHub(showSpinner = false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_CHANNEL, selectedChannelId)
        outState.putString(STATE_FILTER_QUERY, filterQuery)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        renderAll()
        val now = System.currentTimeMillis() / 1000L
        if (prefs.isPaired() && (now - prefs.lastSyncAt) > 15L) {
            refreshFromHub(showSpinner = false)
        }
    }

    private fun applyEdgeToEdgeInsets() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootMain) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun setupRecycler() {
        adapter = FeedAdapter(
            onEventClick = { event -> openDetailSheet(event) },
            onSnoozeClick = { event, anchor -> showSnoozeMenu(event, anchor) },
            onTaskClick = { event -> executeTaskAction(event) },
            onAckClick = { event -> performAck(event, showUndo = true) },
            onSectionToggle = { sectionId ->
                if (sectionId == SECTION_SNOOZED) {
                    prefs.snoozedSectionExpanded = !prefs.snoozedSectionExpanded
                    renderFeed()
                }
            },
            onSectionActionClick = { clearFilter() }
        )
        binding.recyclerFeed.layoutManager = LinearLayoutManager(this)
        binding.recyclerFeed.adapter = adapter
        binding.recyclerFeed.itemAnimator = null

        val swipeHelper = SwipeGestureHelper(
            adapter = adapter,
            rightActionProvider = { prefs.swipeRightAction },
            leftActionProvider = { prefs.swipeLeftAction },
            onSwipedAction = { event, action, _ -> handleSwipeAction(event, action) }
        )
        ItemTouchHelper(swipeHelper).attachToRecyclerView(binding.recyclerFeed)
    }

    private fun setupListeners() {
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.statusPill.setOnClickListener {
            if (!prefs.isPaired()) {
                PairDialogFragment().show(supportFragmentManager, PairDialogFragment.TAG)
            } else {
                refreshFromHub(showSpinner = true)
            }
        }
        binding.swipeRefresh.setColorSchemeColors(
            ContextCompat.getColor(this, R.color.action_google_task),
            ContextCompat.getColor(this, R.color.action_ack)
        )
        binding.swipeRefresh.setProgressBackgroundColorSchemeColor(
            ContextCompat.getColor(this, R.color.bg_surface)
        )
        binding.swipeRefresh.setOnRefreshListener {
            if (!prefs.isPaired()) {
                binding.swipeRefresh.isRefreshing = false
                PairDialogFragment().show(supportFragmentManager, PairDialogFragment.TAG)
            } else {
                refreshFromHub(showSpinner = true)
            }
        }
        binding.chipGroupChannels.setOnCheckedStateChangeListener { group, checkedIds ->
            if (isRebuildingChips) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.firstOrNull()
            val chip = checkedId?.let { group.findViewById<Chip>(it) }
            val tagValue = chip?.tag as? String
            selectedChannelId = if (tagValue.isNullOrBlank() || tagValue == CHIP_ALL_TAG) {
                null
            } else {
                tagValue
            }
            renderFeed()
        }
        binding.etFilterQuery.doAfterTextChanged { editable ->
            val next = editable?.toString().orEmpty()
            if (next != filterQuery) {
                filterQuery = next
                updateFilterBarVisualState()
                renderFeed()
            }
        }
        binding.etFilterQuery.setOnFocusChangeListener { _, _ ->
            updateFilterBarVisualState()
        }
        binding.etFilterQuery.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                v.clearFocus()
                hideKeyboard(v)
                true
            } else {
                false
            }
        }
        binding.btnClearFilter.setOnClickListener {
            clearFilter()
        }
    }

    private fun clearFilter() {
        filterQuery = ""
        if (binding.etFilterQuery.text?.isNotEmpty() == true) {
            binding.etFilterQuery.setText("")
        }
        binding.etFilterQuery.clearFocus()
        hideKeyboard(binding.etFilterQuery)
        updateFilterBarVisualState()
        renderFeed()
    }

    private fun updateFilterBarVisualState() {
        val hasQuery = filterQuery.isNotBlank()
        val isActive = hasQuery || binding.etFilterQuery.hasFocus()
        binding.btnClearFilter.visibility = if (filterQuery.isNotEmpty()) View.VISIBLE else View.GONE
        binding.filterBarContainer.setBackgroundResource(
            if (isActive) R.drawable.bg_filter_bar_active else R.drawable.bg_filter_bar
        )
        binding.ivFilterIcon.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                if (isActive) R.color.chip_stroke_selected else R.color.text_muted
            )
        )
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val openTask = intent.getBooleanExtra(NotificationHelper.EXTRA_OPEN_TASK_INTENT, false)
        val eventId = intent.getStringExtra(NotificationHelper.EXTRA_EVENT_ID)
            ?: intent.getStringExtra(NotificationHelper.EXTRA_OPEN_EVENT_ID)
            ?: ""
        val dedupKey = intent.getStringExtra(NotificationHelper.EXTRA_DEDUP_KEY).orEmpty()

        if (openTask && (eventId.isNotBlank() || dedupKey.isNotBlank())) {
            intent.removeExtra(NotificationHelper.EXTRA_OPEN_TASK_INTENT)
            if (dedupKey.isNotBlank()) {
                NotificationHelper.cancelEventNotification(this, db, dedupKey)
            }
            lifecycleScope.launch {
                val event = withContext(Dispatchers.IO) {
                    (if (dedupKey.isNotBlank()) db.getEventByDedupKey(dedupKey) else null)
                        ?: (if (eventId.isNotBlank()) db.getEventById(eventId) else null)
                        ?: if (eventId.isNotBlank() && prefs.isPaired()) {
                            (apiClient.getEvent(eventId) as? ApiResult.Success)?.data
                        } else {
                            null
                        }
                }
                if (event != null) {
                    executeTaskAction(event)
                } else {
                    Toast.makeText(this@MainActivity, "Alert not found", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }

        if (eventId.isNotBlank() || dedupKey.isNotBlank()) {
            intent.removeExtra(NotificationHelper.EXTRA_OPEN_EVENT_ID)
            val sheet = EventDetailBottomSheet.newInstance(eventId, dedupKey)
            sheet.show(supportFragmentManager, EventDetailBottomSheet.TAG)
        }
    }

    private fun maybeRequestNotifPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !NotificationHelper.hasNotificationPermission(this)
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun refreshFromHub(showSpinner: Boolean) {
        if (showSpinner) binding.swipeRefresh.isRefreshing = true
        lifecycleScope.launch {
            val now = System.currentTimeMillis() / 1000L
            val healthResult = withContext(Dispatchers.IO) { apiClient.health() }
            if (healthResult is ApiResult.Success && healthResult.data.ok) {
                prefs.healthConsecutiveFailures = 0
                prefs.hubUnreachable = false
                prefs.lastHealthOk = true
                prefs.lastHealthCheckAt = now
                prefs.lastHealthMode = healthResult.data.mode
                prefs.fcmConfiguredOnServer = healthResult.data.fcmConfigured
                prefs.tasksApiConfiguredOnServer = healthResult.data.tasksApiConfigured
                NotificationHelper.cancelWatchdogUnreachableNotification(this@MainActivity)
                ServerWatchdogWorker.cancelRecoveryCheck(this@MainActivity)
            } else {
                prefs.lastHealthOk = false
                prefs.lastHealthCheckAt = now
            }

            if (prefs.isPaired()) {
                val syncResult = withContext(Dispatchers.IO) { apiClient.sync(since = 0L, limit = 200) }
                when (syncResult) {
                    is ApiResult.Success -> {
                        val data = syncResult.data
                        val autoCleared = withContext(Dispatchers.IO) {
                            db.replaceSyncedState(
                                channels = data.channels,
                                active = data.active,
                                snoozed = data.snoozed,
                                ticks = data.ticks,
                                fullSnapshot = true,
                                nowSeconds = now
                            )
                        }
                        for (key in autoCleared) {
                            NotificationHelper.cancelEventNotification(this@MainActivity, db, key)
                        }
                        prefs.lastSyncAt = now
                        prefs.hubUnreachable = false
                        prefs.mobileConfigAllowed = data.mobileConfigAllowed
                        if (data.firebaseConfig != null && data.firebaseConfig.isValid()) {
                            val prev = prefs.getFirebaseConfig()
                            if (prev != data.firebaseConfig || prefs.fcmToken.isBlank()) {
                                prefs.saveFirebaseConfig(data.firebaseConfig)
                                FirebaseInitializer.fetchAndRegisterToken(this@MainActivity, prefs, apiClient)
                            }
                        }
                    }
                    is ApiResult.Error -> {
                        if (syncResult.isNetworkError) {
                            prefs.hubUnreachable = true
                        }
                        Snackbar.make(binding.rootMain, syncResult.message, Snackbar.LENGTH_SHORT).show()
                    }
                }
            }
            binding.swipeRefresh.isRefreshing = false
            renderAll()
        }
    }

    private fun renderAll() {
        renderStatusPill()
        renderChannelChips()
        renderFeed()
    }

    private fun renderStatusPill() {
        val (bgRes, borderRes, fgRes, text) = when {
            !prefs.isPaired() -> Quad(
                R.color.status_warn_bg,
                R.color.status_warn_border,
                R.color.status_warn_fg,
                getString(R.string.status_not_paired)
            )
            prefs.hubUnreachable -> Quad(
                R.color.status_err_bg,
                R.color.status_err_border,
                R.color.status_err_fg,
                getString(R.string.status_hub_unreachable)
            )
            prefs.fcmRegisteredAt > 0L -> Quad(
                R.color.status_ok_bg,
                R.color.status_ok_border,
                R.color.status_ok_fg,
                getString(R.string.status_connected_push)
            )
            else -> Quad(
                R.color.status_ok_bg,
                R.color.status_ok_border,
                R.color.status_ok_fg,
                getString(R.string.status_connected_fallback)
            )
        }
        val bg = (binding.statusPill.background?.mutate() as? GradientDrawable)
            ?: GradientDrawable().apply { cornerRadius = 999f }
        bg.setColor(ContextCompat.getColor(this, bgRes))
        bg.setStroke(dp(1), ContextCompat.getColor(this, borderRes))
        binding.statusPill.background = bg

        val dot = (binding.statusDot.background?.mutate() as? GradientDrawable)
            ?: GradientDrawable().apply { shape = GradientDrawable.OVAL }
        dot.setColor(ContextCompat.getColor(this, fgRes))
        binding.statusDot.background = dot

        binding.tvStatusText.setTextColor(ContextCompat.getColor(this, fgRes))
        binding.tvStatusText.text = text
    }

    private fun renderChannelChips() {
        val channels = buildDynamicChannelList()
        val totalActive = db.getTotalActiveCount()
        val activeByChannel = db.getActiveCountByChannel()

        isRebuildingChips = true
        binding.chipGroupChannels.removeAllViews()

        val allChip = createFilterChip(
            tag = CHIP_ALL_TAG,
            label = getString(R.string.chip_all, totalActive),
            selected = selectedChannelId == null
        )
        binding.chipGroupChannels.addView(allChip)

        var selectionStillValid = selectedChannelId == null
        for (ch in channels) {
            val count = activeByChannel[ch.id] ?: ch.activeCount
            val label = if (count > 0) "${ch.label} ($count)" else ch.label
            val isSelected = selectedChannelId == ch.id
            if (isSelected) selectionStillValid = true
            binding.chipGroupChannels.addView(createFilterChip(ch.id, label, isSelected))
        }

        if (!selectionStillValid) {
            selectedChannelId = null
            allChip.isChecked = true
        }
        isRebuildingChips = false
    }

    private fun buildDynamicChannelList(): List<AlertChannel> {
        val byId = linkedMapOf<String, AlertChannel>()
        for (ch in db.getChannels()) {
            byId[ch.id] = ch
        }
        val allLocal = db.getActiveEvents() + db.getSnoozedEvents() + db.getTickAndResolvedEvents(limit = 50)
        for (ev in allLocal) {
            if (!byId.containsKey(ev.channelId)) {
                byId[ev.channelId] = AlertChannel(
                    id = ev.channelId,
                    label = ev.channelLabel,
                    tier = ev.tier,
                    activeCount = 0,
                    tickCount7d = 0
                )
            }
        }
        return byId.values.toList()
    }

    private fun createFilterChip(tag: String, label: String, selected: Boolean): Chip {
        return Chip(this).apply {
            val chipView = this
            id = View.generateViewId()
            this.tag = tag
            text = label
            isCheckable = true
            isChecked = selected
            isCheckedIconVisible = false
            chipMinHeight = dp(32).toFloat()
            textSize = 12f
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (selected) R.color.white else R.color.text_secondary
                )
            )
            chipBackgroundColor = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (selected) R.color.chip_bg_selected else R.color.chip_bg_unselected
                )
            )
            chipStrokeWidth = dp(1).toFloat()
            chipStrokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (selected) R.color.chip_stroke_selected else R.color.chip_stroke_unselected
                )
            )
            setOnCheckedChangeListener { _, checked ->
                chipView.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (checked) R.color.white else R.color.text_secondary
                    )
                )
                chipView.chipBackgroundColor = ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (checked) R.color.chip_bg_selected else R.color.chip_bg_unselected
                    )
                )
                chipView.chipStrokeColor = ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (checked) R.color.chip_stroke_selected else R.color.chip_stroke_unselected
                    )
                )
            }
        }
    }

    private fun renderFeed() {
        val activeQuery = filterQuery.trim()
        val isFiltering = activeQuery.isNotEmpty()
        val queryParam = activeQuery.ifEmpty { null }
        val active = db.getActiveEvents(selectedChannelId, textQuery = queryParam)
            .filter { it.dedupKey !in hiddenForPendingTask }
        val snoozed = db.getSnoozedEvents(selectedChannelId, textQuery = queryParam)
        val ticks = db.getTickAndResolvedEvents(
            channelFilter = selectedChannelId,
            limit = if (isFiltering) 200 else 100,
            textQuery = queryParam
        )

        val items = mutableListOf<FeedItem>()
        if (isFiltering) {
            if (active.isEmpty() && snoozed.isEmpty() && ticks.isEmpty()) {
                items.add(
                    FeedItem.SectionHeader(
                        id = SECTION_FILTERED,
                        title = getString(R.string.section_filtered_empty),
                        count = 0,
                        actionLabel = getString(R.string.action_clear)
                    )
                )
                items.add(
                    FeedItem.EmptyRow(
                        id = "empty_filtered",
                        message = getString(R.string.empty_filtered, activeQuery)
                    )
                )
            } else {
                var clearShown = false
                fun nextClearLabel(): String? {
                    return if (!clearShown) {
                        clearShown = true
                        getString(R.string.action_clear)
                    } else {
                        null
                    }
                }
                if (active.isNotEmpty()) {
                    items.add(
                        FeedItem.SectionHeader(
                            id = SECTION_ACTIVE,
                            title = getString(R.string.section_active, active.size),
                            count = active.size,
                            actionLabel = nextClearLabel()
                        )
                    )
                    for (ev in active) {
                        items.add(FeedItem.EventRow(ev, section = "active"))
                    }
                }
                if (snoozed.isNotEmpty()) {
                    items.add(
                        FeedItem.SectionHeader(
                            id = SECTION_SNOOZED,
                            title = getString(R.string.section_snoozed, snoozed.size),
                            count = snoozed.size,
                            collapsible = false,
                            expanded = true,
                            actionLabel = nextClearLabel()
                        )
                    )
                    for (ev in snoozed) {
                        items.add(FeedItem.EventRow(ev, section = "snoozed"))
                    }
                }
                if (ticks.isNotEmpty()) {
                    items.add(
                        FeedItem.SectionHeader(
                            id = SECTION_TICKS,
                            title = getString(R.string.section_ticks_filtered, ticks.size),
                            count = ticks.size,
                            actionLabel = nextClearLabel()
                        )
                    )
                    for (ev in ticks) {
                        items.add(FeedItem.EventRow(ev, section = "tick"))
                    }
                }
            }
            adapter.submitList(items)
            return
        }

        items.add(
            FeedItem.SectionHeader(
                id = SECTION_ACTIVE,
                title = getString(R.string.section_active, active.size),
                count = active.size
            )
        )
        if (active.isEmpty()) {
            val emptyMsg = if (!prefs.isPaired() && snoozed.isEmpty() && ticks.isEmpty()) {
                getString(R.string.empty_unpaired)
            } else {
                getString(R.string.empty_active)
            }
            items.add(FeedItem.EmptyRow("empty_active", emptyMsg))
        } else {
            for (ev in active) {
                items.add(FeedItem.EventRow(ev, section = "active"))
            }
        }

        if (snoozed.isNotEmpty()) {
            val expanded = prefs.snoozedSectionExpanded
            items.add(
                FeedItem.SectionHeader(
                    id = SECTION_SNOOZED,
                    title = getString(R.string.section_snoozed, snoozed.size),
                    count = snoozed.size,
                    collapsible = true,
                    expanded = expanded
                )
            )
            if (expanded) {
                for (ev in snoozed) {
                    items.add(FeedItem.EventRow(ev, section = "snoozed"))
                }
            }
        }

        if (ticks.isNotEmpty()) {
            items.add(
                FeedItem.SectionHeader(
                    id = SECTION_TICKS,
                    title = getString(R.string.section_ticks),
                    count = ticks.size
                )
            )
            for (ev in ticks) {
                items.add(FeedItem.EventRow(ev, section = "tick"))
            }
        }

        adapter.submitList(items)
    }

    private fun handleSwipeAction(event: AlertEvent, action: SwipeAction) {
        when (action) {
            SwipeAction.ACKNOWLEDGE -> performAck(event, showUndo = true)
            SwipeAction.GOOGLE_TASK -> performSwipeGoogleTaskWithUndo(event)
            SwipeAction.SNOOZE_1H -> performSnooze(event, 60, "1h", showUndo = true)
            SwipeAction.SILENCE_30M -> performSilence30m(event, showUndo = true)
            SwipeAction.DISABLED -> renderFeed()
        }
    }

    private fun performAck(event: AlertEvent, showUndo: Boolean) {
        val now = System.currentTimeMillis() / 1000L
        db.updateEventState(event.dedupKey, state = "acked", ackedAt = now, updatedAt = now)
        NotificationHelper.cancelEventNotification(this, db, event.dedupKey)
        renderChannelChips()
        renderFeed()
        sendHubActionAsync(event.eventId, "ack")

        if (showUndo) {
            Snackbar.make(binding.rootMain, "Acknowledged: ${event.title}", Snackbar.LENGTH_LONG)
                .setDuration(UNDO_DURATION_MS)
                .setAction(R.string.action_undo) {
                    db.upsertEvent(event)
                    renderChannelChips()
                    renderFeed()
                    sendHubActionAsync(event.eventId, "unack")
                }
                .show()
        }
    }

    private fun performSnooze(
        event: AlertEvent,
        minutes: Int,
        label: String,
        showUndo: Boolean
    ) {
        val now = System.currentTimeMillis() / 1000L
        val until = now + (minutes * 60L)
        db.updateEventState(
            event.dedupKey,
            state = "snoozed",
            snoozedUntil = until,
            updatedAt = now
        )
        NotificationHelper.cancelEventNotification(this, db, event.dedupKey)
        renderChannelChips()
        renderFeed()
        sendHubActionAsync(event.eventId, "snooze", snoozeMinutes = minutes)

        if (showUndo) {
            Snackbar.make(binding.rootMain, "Snoozed $label", Snackbar.LENGTH_LONG)
                .setDuration(UNDO_DURATION_MS)
                .setAction(R.string.action_undo) {
                    db.upsertEvent(event)
                    renderChannelChips()
                    renderFeed()
                    sendHubActionAsync(event.eventId, "unsnooze")
                }
                .show()
        }
    }

    private fun performUnsnooze(event: AlertEvent) {
        val now = System.currentTimeMillis() / 1000L
        db.updateEventState(
            event.dedupKey,
            state = "active",
            snoozedUntil = null,
            updatedAt = now
        )
        renderChannelChips()
        renderFeed()
        sendHubActionAsync(event.eventId, "unsnooze")
    }

    private fun performSilence30m(event: AlertEvent, showUndo: Boolean) {
        val now = System.currentTimeMillis() / 1000L
        db.updateEventState(
            event.dedupKey,
            state = "snoozed",
            snoozedUntil = now + 1800L,
            updatedAt = now
        )
        NotificationHelper.cancelEventNotification(this, db, event.dedupKey)
        renderChannelChips()
        renderFeed()
        sendHubActionAsync(event.eventId, "silence_30m")

        if (showUndo) {
            Snackbar.make(binding.rootMain, "Silenced 30m", Snackbar.LENGTH_LONG)
                .setDuration(UNDO_DURATION_MS)
                .setAction(R.string.action_undo) {
                    db.upsertEvent(event)
                    renderChannelChips()
                    renderFeed()
                    sendHubActionAsync(event.eventId, "unsnooze")
                }
                .show()
        }
    }

    private fun performSwipeGoogleTaskWithUndo(event: AlertEvent) {
        hiddenForPendingTask.add(event.dedupKey)
        renderFeed()
        val handled = AtomicBoolean(false)
        Snackbar.make(binding.rootMain, "Sending -> Google Task", Snackbar.LENGTH_LONG)
            .setDuration(UNDO_DURATION_MS)
            .setAction(R.string.action_undo) {
                if (handled.compareAndSet(false, true)) {
                    hiddenForPendingTask.remove(event.dedupKey)
                    renderFeed()
                }
            }
            .addCallback(object : Snackbar.Callback() {
                override fun onDismissed(transientBottomBar: Snackbar?, dismissEvent: Int) {
                    if (dismissEvent != BaseTransientBottomBar.BaseCallback.DISMISS_EVENT_ACTION &&
                        handled.compareAndSet(false, true)
                    ) {
                        hiddenForPendingTask.remove(event.dedupKey)
                        renderFeed()
                        executeTaskAction(event)
                    }
                }
            })
            .show()
    }

    private fun executeTaskAction(event: AlertEvent) {
        val fallbackTitle = GoogleTaskHelper.formatTaskTitle(event.title, event.host)
        val fallbackNotes = GoogleTaskHelper.formatTaskNotes(event, prefs.serverUrl)
        if (!prefs.isPaired()) {
            val launched = GoogleTaskHelper.launchTaskIntent(this, fallbackTitle, fallbackNotes)
            if (!launched) {
                Toast.makeText(this, "No Tasks or share app found", Toast.LENGTH_SHORT).show()
            }
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                apiClient.sendEventAction(event.eventId, "task")
            }
            when (result) {
                is ApiResult.Success -> {
                    val resp = result.data
                    if (resp.createdVia == "client_intent") {
                        val title = resp.taskTitle ?: fallbackTitle
                        val notes = resp.taskNotes ?: fallbackNotes
                        val launched = GoogleTaskHelper.launchTaskIntent(this@MainActivity, title, notes)
                        if (!launched) {
                            Toast.makeText(
                                this@MainActivity,
                                "No Tasks or share app found",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else {
                        Snackbar.make(
                            binding.rootMain,
                            resp.message ?: "Added to Google Tasks",
                            Snackbar.LENGTH_SHORT
                        ).show()
                    }
                }
                is ApiResult.Error -> {
                    // Graceful fallback to local Google Tasks share sheet on API error.
                    val launched = GoogleTaskHelper.launchTaskIntent(
                        this@MainActivity,
                        fallbackTitle,
                        fallbackNotes
                    )
                    if (!launched) {
                        Snackbar.make(binding.rootMain, result.message, Snackbar.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun sendHubActionAsync(
        eventId: String,
        action: String,
        snoozeMinutes: Int? = null
    ) {
        if (!prefs.isPaired() || eventId.isBlank()) return
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                apiClient.sendEventAction(eventId, action, snoozeMinutes)
            }
            if (result is ApiResult.Error) {
                Snackbar.make(binding.rootMain, result.message, Snackbar.LENGTH_SHORT).show()
            }
        }
    }

    private fun showSnoozeMenu(event: AlertEvent, anchor: View) {
        val popup = PopupMenu(this, anchor)
        SnoozePreset.entries.forEachIndexed { idx, preset ->
            popup.menu.add(0, idx, idx, preset.label)
        }
        popup.setOnMenuItemClickListener { item ->
            val preset = SnoozePreset.entries.getOrNull(item.itemId) ?: return@setOnMenuItemClickListener false
            val minutes = TimeFormat.computeSnoozePresetMinutes(preset)
            performSnooze(event, minutes, preset.label, showUndo = true)
            true
        }
        popup.show()
    }

    private fun openDetailSheet(event: AlertEvent) {
        EventDetailBottomSheet.newInstance(event.eventId, event.dedupKey)
            .show(supportFragmentManager, EventDetailBottomSheet.TAG)
    }

    override fun onPairingComplete() {
        maybeRequestNotifPermission()
        renderAll()
        refreshFromHub(showSpinner = true)
    }

    override fun onSheetSnooze(event: AlertEvent, minutes: Int, label: String) {
        performSnooze(event, minutes, label, showUndo = true)
    }

    override fun onSheetUnsnooze(event: AlertEvent) {
        performUnsnooze(event)
    }

    override fun onSheetTask(event: AlertEvent) {
        executeTaskAction(event)
    }

    override fun onSheetSilence30m(event: AlertEvent) {
        performSilence30m(event, showUndo = true)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    companion object {
        private const val SECTION_ACTIVE = "active"
        private const val SECTION_SNOOZED = "snoozed"
        private const val SECTION_TICKS = "ticks"
        private const val SECTION_FILTERED = "filtered"
        private const val CHIP_ALL_TAG = "__all__"
        private const val STATE_SELECTED_CHANNEL = "state_selected_channel"
        private const val STATE_FILTER_QUERY = "state_filter_query"
        private const val UNDO_DURATION_MS = 4000
    }
}
