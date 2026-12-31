package com.impostorlabs.alerthub.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.impostorlabs.alerthub.R
import com.impostorlabs.alerthub.data.AlertEvent
import com.impostorlabs.alerthub.data.FeedItem
import com.impostorlabs.alerthub.databinding.ItemAlertCardBinding
import com.impostorlabs.alerthub.databinding.ItemEmptyStateBinding
import com.impostorlabs.alerthub.databinding.ItemSectionHeaderBinding
import com.impostorlabs.alerthub.util.TimeFormat

class FeedAdapter(
    private val onEventClick: (AlertEvent) -> Unit,
    private val onSnoozeClick: (AlertEvent, View) -> Unit,
    private val onTaskClick: (AlertEvent) -> Unit,
    private val onAckClick: (AlertEvent) -> Unit,
    private val onSectionToggle: (sectionId: String) -> Unit,
    private val onSectionActionClick: (sectionId: String) -> Unit = {}
) : ListAdapter<FeedItem, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is FeedItem.SectionHeader -> VIEW_TYPE_HEADER
            is FeedItem.EventRow -> VIEW_TYPE_EVENT
            is FeedItem.EmptyRow -> VIEW_TYPE_EMPTY
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_HEADER -> HeaderViewHolder(
                ItemSectionHeaderBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_EVENT -> EventViewHolder(
                ItemAlertCardBinding.inflate(inflater, parent, false)
            )
            else -> EmptyViewHolder(
                ItemEmptyStateBinding.inflate(inflater, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is FeedItem.SectionHeader -> (holder as HeaderViewHolder).bind(item)
            is FeedItem.EventRow -> (holder as EventViewHolder).bind(item)
            is FeedItem.EmptyRow -> (holder as EmptyViewHolder).bind(item)
        }
    }

    fun getEventAt(position: Int): AlertEvent? {
        if (position !in 0 until itemCount) return null
        return (getItem(position) as? FeedItem.EventRow)?.event
    }

    fun isSwipeablePosition(position: Int): Boolean {
        if (position !in 0 until itemCount) return false
        val row = getItem(position) as? FeedItem.EventRow ?: return false
        return row.section == "active"
    }

    private inner class HeaderViewHolder(
        private val binding: ItemSectionHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: FeedItem.SectionHeader) {
            binding.tvSectionTitle.text = item.title
            val density = binding.root.resources.displayMetrics.density
            if (item.collapsible) {
                binding.sectionPillContainer.setBackgroundResource(R.drawable.bg_section_pill)
                binding.sectionPillContainer.setPadding(
                    (12 * density).toInt(),
                    (5 * density).toInt(),
                    (9 * density).toInt(),
                    (5 * density).toInt()
                )
                binding.ivSectionChevron.visibility = View.VISIBLE
                binding.ivSectionChevron.setImageResource(
                    if (item.expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down
                )
                binding.sectionPillContainer.isClickable = true
                binding.sectionPillContainer.isFocusable = true
                binding.sectionPillContainer.setOnClickListener { onSectionToggle(item.id) }
            } else {
                binding.sectionPillContainer.background = null
                binding.sectionPillContainer.setPadding(
                    (2 * density).toInt(),
                    (1 * density).toInt(),
                    (3 * density).toInt(),
                    (1 * density).toInt()
                )
                binding.ivSectionChevron.visibility = View.GONE
                binding.sectionPillContainer.isClickable = false
                binding.sectionPillContainer.setOnClickListener(null)
            }
            if (!item.actionLabel.isNullOrBlank()) {
                binding.tvSectionAction.text = item.actionLabel
                binding.tvSectionAction.visibility = View.VISIBLE
                binding.tvSectionAction.setOnClickListener { onSectionActionClick(item.id) }
            } else {
                binding.tvSectionAction.visibility = View.GONE
                binding.tvSectionAction.setOnClickListener(null)
            }
        }
    }

    private inner class EventViewHolder(
        private val binding: ItemAlertCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: FeedItem.EventRow) {
            val event = item.event
            val ctx = binding.root.context
            val style = SeverityStyles.forEvent(event.severity, event.state)
            binding.viewSeverityRail.setBackgroundColor(
                ContextCompat.getColor(ctx, style.railColorRes)
            )
            binding.tvAlertTitle.text = TimeFormat.stripEmDashes(event.title)
            binding.tvAlertTime.text = TimeFormat.formatTime12h(event.occurredAt)

            val metaParts = mutableListOf<String>()
            if (event.channelLabel.isNotBlank()) metaParts.add(event.channelLabel)
            if (event.host.isNotBlank()) metaParts.add(event.host)
            if (item.section == "snoozed" && event.snoozedUntil != null && event.snoozedUntil > 0L) {
                metaParts.add("Until ${TimeFormat.formatTime12h(event.snoozedUntil)}")
            } else if (event.subtitle.isNotBlank()) {
                metaParts.add(TimeFormat.stripEmDashes(event.subtitle))
            } else if (event.state == "resolved") {
                metaParts.add("Auto-resolved")
            } else if (event.state == "acked") {
                metaParts.add("Acknowledged")
            }
            binding.tvAlertMeta.text = metaParts.joinToString(" · ")

            val showInlineActions = item.section == "active"
            binding.rowInlineActions.visibility = if (showInlineActions) View.VISIBLE else View.GONE
            binding.cardAlert.alpha = if (item.section == "tick") 0.86f else 1.0f

            binding.cardAlert.setOnClickListener { onEventClick(event) }
            binding.btnInlineSnooze.setOnClickListener { onSnoozeClick(event, it) }
            binding.btnInlineTask.setOnClickListener { onTaskClick(event) }
            binding.btnInlineAck.setOnClickListener { onAckClick(event) }
        }
    }

    private class EmptyViewHolder(
        private val binding: ItemEmptyStateBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: FeedItem.EmptyRow) {
            binding.tvEmptyMessage.text = item.message
        }
    }

    companion object {
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_EVENT = 1
        private const val VIEW_TYPE_EMPTY = 2

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<FeedItem>() {
            override fun areItemsTheSame(oldItem: FeedItem, newItem: FeedItem): Boolean {
                return when {
                    oldItem is FeedItem.SectionHeader && newItem is FeedItem.SectionHeader ->
                        oldItem.id == newItem.id
                    oldItem is FeedItem.EventRow && newItem is FeedItem.EventRow ->
                        oldItem.event.dedupKey == newItem.event.dedupKey &&
                            oldItem.section == newItem.section
                    oldItem is FeedItem.EmptyRow && newItem is FeedItem.EmptyRow ->
                        oldItem.id == newItem.id
                    else -> false
                }
            }

            override fun areContentsTheSame(oldItem: FeedItem, newItem: FeedItem): Boolean {
                return oldItem == newItem
            }
        }
    }
}
