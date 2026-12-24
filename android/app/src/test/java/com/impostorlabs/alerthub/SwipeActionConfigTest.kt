package com.impostorlabs.alerthub

import android.app.Application
import android.content.Context
import androidx.recyclerview.widget.ItemTouchHelper
import com.impostorlabs.alerthub.data.AppPrefs
import com.impostorlabs.alerthub.data.SwipeAction
import com.impostorlabs.alerthub.ui.SwipeGestureHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class SwipeActionConfigTest {
    private lateinit var context: Context
    private lateinit var prefs: AppPrefs

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(AppPrefs.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPrefs(context)
    }

    @Test
    fun defaultsMatchApprovedSpec() {
        assertEquals(SwipeAction.ACKNOWLEDGE, prefs.swipeRightAction)
        assertEquals(SwipeAction.GOOGLE_TASK, prefs.swipeLeftAction)
        assertEquals("Acknowledge", prefs.swipeRightAction.label)
        assertEquals("-> Google Task", prefs.swipeLeftAction.label)
    }

    @Test
    fun persistsAllEnumOptionsForBothDirections() {
        for (action in SwipeAction.entries) {
            prefs.swipeRightAction = action
            prefs.swipeLeftAction = action
            val reloaded = AppPrefs(context)
            assertEquals(action, reloaded.swipeRightAction)
            assertEquals(action, reloaded.swipeLeftAction)
            assertFalse(action.label.contains(0x2014.toChar()))
            assertFalse(action.shortLabel.contains(0x2014.toChar()))
        }
    }

    @Test
    fun movementDirsRespectDisabledOptions() {
        val both = SwipeGestureHelper.movementDirsFor(SwipeAction.ACKNOWLEDGE, SwipeAction.GOOGLE_TASK)
        assertTrue((both and ItemTouchHelper.RIGHT) != 0)
        assertTrue((both and ItemTouchHelper.LEFT) != 0)

        val rightOnly = SwipeGestureHelper.movementDirsFor(SwipeAction.SNOOZE_1H, SwipeAction.DISABLED)
        assertTrue((rightOnly and ItemTouchHelper.RIGHT) != 0)
        assertFalse((rightOnly and ItemTouchHelper.LEFT) != 0)

        val leftOnly = SwipeGestureHelper.movementDirsFor(SwipeAction.DISABLED, SwipeAction.SILENCE_30M)
        assertFalse((leftOnly and ItemTouchHelper.RIGHT) != 0)
        assertTrue((leftOnly and ItemTouchHelper.LEFT) != 0)

        val none = SwipeGestureHelper.movementDirsFor(SwipeAction.DISABLED, SwipeAction.DISABLED)
        assertEquals(0, none)
    }

    @Test
    fun resolvesDirectionAndVisualSpecs() {
        assertEquals(
            SwipeAction.ACKNOWLEDGE,
            SwipeGestureHelper.resolveActionForDirection(
                ItemTouchHelper.RIGHT,
                SwipeAction.ACKNOWLEDGE,
                SwipeAction.GOOGLE_TASK
            )
        )
        assertEquals(
            SwipeAction.GOOGLE_TASK,
            SwipeGestureHelper.resolveActionForDirection(
                ItemTouchHelper.LEFT,
                SwipeAction.ACKNOWLEDGE,
                SwipeAction.GOOGLE_TASK
            )
        )
        val ackSpec = SwipeGestureHelper.swipeSpecFor(SwipeAction.ACKNOWLEDGE)
        assertEquals(R.color.action_ack, ackSpec.colorRes)
        val taskSpec = SwipeGestureHelper.swipeSpecFor(SwipeAction.GOOGLE_TASK)
        assertEquals(R.color.action_google_task, taskSpec.colorRes)
        val snoozeSpec = SwipeGestureHelper.swipeSpecFor(SwipeAction.SNOOZE_1H)
        assertEquals(R.color.action_snooze, snoozeSpec.colorRes)
        val silenceSpec = SwipeGestureHelper.swipeSpecFor(SwipeAction.SILENCE_30M)
        assertEquals(R.color.action_silence, silenceSpec.colorRes)
    }
}
