package com.impostorlabs.alerthub.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.impostorlabs.alerthub.R
import com.impostorlabs.alerthub.data.AlertEvent
import com.impostorlabs.alerthub.data.SwipeAction
import kotlin.math.abs

data class SwipeVisualSpec(
    val colorRes: Int,
    val iconRes: Int,
    val label: String
)

class SwipeGestureHelper(
    private val adapter: FeedAdapter,
    private val rightActionProvider: () -> SwipeAction,
    private val leftActionProvider: () -> SwipeAction,
    private val onSwipedAction: (event: AlertEvent, action: SwipeAction, direction: Int) -> Unit
) : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    override fun getMovementFlags(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder
    ): Int {
        val pos = viewHolder.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION || !adapter.isSwipeablePosition(pos)) {
            return makeMovementFlags(0, 0)
        }
        val swipeDirs = movementDirsFor(rightActionProvider(), leftActionProvider())
        return makeMovementFlags(0, swipeDirs)
    }

    override fun onMove(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
        target: RecyclerView.ViewHolder
    ): Boolean = false

    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
        val pos = viewHolder.bindingAdapterPosition
        val event = adapter.getEventAt(pos) ?: return
        val action = resolveActionForDirection(direction, rightActionProvider(), leftActionProvider())
        if (action == SwipeAction.DISABLED) {
            adapter.notifyItemChanged(pos)
            return
        }
        onSwipedAction(event, action, direction)
    }

    override fun onChildDraw(
        c: Canvas,
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
        dX: Float,
        dY: Float,
        actionState: Int,
        isCurrentlyActive: Boolean
    ) {
        if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE && abs(dX) > 2f) {
            val itemView = viewHolder.itemView
            val ctx = recyclerView.context
            val density = ctx.resources.displayMetrics.density
            val radius = 12f * density
            val verticalInset = 4f * density
            val iconSize = (20f * density).toInt()
            val sideMargin = (18f * density).toInt()
            textPaint.textSize = 13f * density

            val action = if (dX > 0) rightActionProvider() else leftActionProvider()
            if (action != SwipeAction.DISABLED) {
                val spec = swipeSpecFor(action)
                trackPaint.color = ContextCompat.getColor(ctx, spec.colorRes)
                val top = itemView.top + verticalInset
                val bottom = itemView.bottom - verticalInset
                val rect = if (dX > 0) {
                    RectF(itemView.left.toFloat(), top, itemView.left + dX + radius, bottom)
                } else {
                    RectF(itemView.right + dX - radius, top, itemView.right.toFloat(), bottom)
                }
                c.drawRoundRect(rect, radius, radius, trackPaint)

                val iconTop = itemView.top + (itemView.height - iconSize) / 2
                val icon = ContextCompat.getDrawable(ctx, spec.iconRes)?.mutate()
                val textY = itemView.top + itemView.height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f

                if (dX > 0) {
                    val iconLeft = itemView.left + sideMargin
                    icon?.let {
                        DrawableCompat.setTint(it, Color.WHITE)
                        it.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
                        it.draw(c)
                    }
                    textPaint.textAlign = Paint.Align.LEFT
                    c.drawText(
                        spec.label,
                        (iconLeft + iconSize + (10f * density)),
                        textY,
                        textPaint
                    )
                } else {
                    val iconRight = itemView.right - sideMargin
                    val iconLeft = iconRight - iconSize
                    icon?.let {
                        DrawableCompat.setTint(it, Color.WHITE)
                        it.setBounds(iconLeft, iconTop, iconRight, iconTop + iconSize)
                        it.draw(c)
                    }
                    textPaint.textAlign = Paint.Align.RIGHT
                    c.drawText(
                        spec.label,
                        iconLeft - (10f * density),
                        textY,
                        textPaint
                    )
                }
            }
        }
        super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
    }

    companion object {
        fun movementDirsFor(rightAction: SwipeAction, leftAction: SwipeAction): Int {
            var dirs = 0
            if (rightAction != SwipeAction.DISABLED) dirs = dirs or ItemTouchHelper.RIGHT
            if (leftAction != SwipeAction.DISABLED) dirs = dirs or ItemTouchHelper.LEFT
            return dirs
        }

        fun resolveActionForDirection(
            direction: Int,
            rightAction: SwipeAction,
            leftAction: SwipeAction
        ): SwipeAction {
            return when (direction) {
                ItemTouchHelper.RIGHT -> rightAction
                ItemTouchHelper.LEFT -> leftAction
                else -> SwipeAction.DISABLED
            }
        }

        fun swipeSpecFor(action: SwipeAction): SwipeVisualSpec {
            return when (action) {
                SwipeAction.ACKNOWLEDGE -> SwipeVisualSpec(
                    colorRes = R.color.action_ack,
                    iconRes = R.drawable.ic_check,
                    label = action.label
                )
                SwipeAction.GOOGLE_TASK -> SwipeVisualSpec(
                    colorRes = R.color.action_google_task,
                    iconRes = R.drawable.ic_task,
                    label = action.label
                )
                SwipeAction.SNOOZE_1H -> SwipeVisualSpec(
                    colorRes = R.color.action_snooze,
                    iconRes = R.drawable.ic_snooze,
                    label = action.label
                )
                SwipeAction.SILENCE_30M -> SwipeVisualSpec(
                    colorRes = R.color.action_silence,
                    iconRes = R.drawable.ic_volume_off,
                    label = action.label
                )
                SwipeAction.DISABLED -> SwipeVisualSpec(
                    colorRes = R.color.action_disabled,
                    iconRes = R.drawable.ic_block,
                    label = action.label
                )
            }
        }
    }
}
