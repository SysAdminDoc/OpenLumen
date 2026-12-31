package com.openlumen.service

import android.app.Notification
import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.common.truth.Truth.assertThat
import com.openlumen.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The bar's views go through the inflation SystemUI gives them, which
 * refuses any view class a RemoteViews may not carry (a SeekBar fails here
 * with "Class not allowed to be inflated"). A refused layout is not a blank
 * notification: Android kills the app that posted it, and the filter with it.
 */
@RunWith(RobolectricTestRunner::class)
class IntensityNotificationViewsTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun build(intensity: Float): Notification {
        val builder = NotificationCompat.Builder(context, "test")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("OpenLumen filtering")
            .setContentText("Filtering active")
        return IntensityNotificationViews
            .applyTo(builder, context, "OpenLumen filtering", "Filtering active", intensity)
            .build()
    }

    @Test fun `the bar inflates and shows the intensity`() {
        val n = build(0.7f)
        val parent = FrameLayout(context)
        val big = checkNotNull(n.bigContentView).apply(context, parent)
        val small = checkNotNull(n.contentView).apply(context, parent)

        assertThat(big.findViewById<ProgressBar>(R.id.notif_intensity_bar).progress).isEqualTo(70)
        assertThat(big.findViewById<TextView>(R.id.notif_intensity_value).text.toString()).isEqualTo("70%")
        assertThat(big.findViewById<TextView>(R.id.notif_title).text.toString()).isEqualTo("OpenLumen filtering")
        assertThat(small.findViewById<TextView>(R.id.notif_text).text.toString()).isEqualTo("Filtering active")
        assertThat(big.findViewById<FrameLayout>(R.id.notif_step_10).hasOnClickListeners()).isTrue()
        assertThat(big.findViewById<FrameLayout>(R.id.notif_step_3).contentDescription.toString())
            .isEqualTo("Set intensity to 30%")
    }

    @Test fun `the decorated views SystemUI builds inflate too`() {
        val platform = Notification.Builder.recoverBuilder(context, build(0.4f))
        val parent = FrameLayout(context)
        checkNotNull(platform.createBigContentView()).apply(context, parent)
        checkNotNull(platform.createContentView()).apply(context, parent)
    }

    /**
     * Anything in the notification that is not a cell opens the app, and the
     * buttons sit right under the custom view, so a finger aimed at the bar
     * needs room on every side of it. A phone's density, because the cells
     * round to whole pixels and at 160 dpi that adds up to more than 2dp.
     */
    @Config(qualifiers = "420dpi")
    @Test fun `a tap that lands beside the bar still sets the intensity`() {
        val n = build(0.7f)
        val density = context.resources.displayMetrics.density
        val root = FrameLayout(context)
        root.addView(checkNotNull(n.bigContentView).apply(context, root))
        root.measure(
            View.MeasureSpec.makeMeasureSpec((290 * density).toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)

        val bar = root.boundsOf(R.id.notif_intensity_bar)
        val label = root.boundsOf(R.id.notif_intensity_label)
        val cells = STEP_IDS.map { root.boundsOf(it) }
        for (cell in cells) {
            assertThat(cell.top).isEqualTo(root.boundsOf(R.id.notif_text).bottom)
            assertThat(cell.top).isLessThan(label.top)
            assertThat(cell.bottom).isEqualTo(root.height)
            assertThat(cell.bottom - bar.bottom).isAtLeast((20 * density).toInt())
        }
        assertThat(cells.first().left).isEqualTo(0)
        assertThat(cells.last().right).isEqualTo(root.width)
        assertThat(bar.left).isAtLeast((12 * density).toInt())
        assertThat(root.width - bar.right).isAtLeast((12 * density).toInt())
        // No gap between two cells, and each one ends where its value does.
        cells.zipWithNext { a, b -> assertThat(b.left).isEqualTo(a.right) }
        cells.dropLast(1).forEachIndexed { index, cell ->
            val value = bar.left + bar.width() * (index + 1) / 10f
            assertThat(cell.right.toFloat()).isWithin(2 * density).of(value)
        }
    }

    private fun ViewGroup.boundsOf(id: Int): Rect {
        val view = findViewById<View>(id)
        return Rect(0, 0, view.width, view.height).also { offsetDescendantRectToMyCoords(view, it) }
    }

    private companion object {
        val STEP_IDS = intArrayOf(
            R.id.notif_step_1, R.id.notif_step_2, R.id.notif_step_3, R.id.notif_step_4, R.id.notif_step_5,
            R.id.notif_step_6, R.id.notif_step_7, R.id.notif_step_8, R.id.notif_step_9, R.id.notif_step_10
        )
    }
}
