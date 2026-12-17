package com.openlumen.service

import android.app.Notification
import android.content.Context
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
}
