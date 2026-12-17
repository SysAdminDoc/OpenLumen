package com.openlumen.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.openlumen.R
import kotlin.math.roundToInt

/**
 * The intensity bar in the expanded notification, for changing how strong
 * the preset is without opening the app.
 *
 * A notification cannot hold a slider: RemoteViews has no SeekBar, and
 * SystemUI refuses to inflate any view class it does not allow, which takes
 * the app down with it. The bar is a progress bar under ten equal cells, and
 * a tap on a cell sets 10% to 100% through [LumenService.ACTION_SET_INTENSITY].
 * The collapsed view keeps the title and status the standard template shows.
 */
internal object IntensityNotificationViews {

    private const val STEPS = 10
    private const val REQUEST_CODE_BASE = 100

    private val stepIds = intArrayOf(
        R.id.notif_step_1, R.id.notif_step_2, R.id.notif_step_3, R.id.notif_step_4, R.id.notif_step_5,
        R.id.notif_step_6, R.id.notif_step_7, R.id.notif_step_8, R.id.notif_step_9, R.id.notif_step_10
    )

    fun applyTo(
        builder: NotificationCompat.Builder,
        context: Context,
        title: String,
        text: String,
        intensity: Float
    ): NotificationCompat.Builder = builder
        .setStyle(NotificationCompat.DecoratedCustomViewStyle())
        .setCustomContentView(textViews(context, R.layout.notification_filter_collapsed, title, text))
        .setCustomBigContentView(barViews(context, title, text, intensity))

    private fun textViews(context: Context, layout: Int, title: String, text: String): RemoteViews =
        RemoteViews(context.packageName, layout).apply {
            setTextViewText(R.id.notif_title, title)
            setTextViewText(R.id.notif_text, text)
        }

    private fun barViews(context: Context, title: String, text: String, intensity: Float): RemoteViews {
        val percent = (intensity.coerceIn(0f, 1f) * 100f).roundToInt()
        return textViews(context, R.layout.notification_filter_expanded, title, text).apply {
            setTextViewText(R.id.notif_intensity_label, context.getString(R.string.notif_intensity_label))
            setTextViewText(R.id.notif_intensity_value, context.getString(R.string.home_percent_value, percent))
            setProgressBar(R.id.notif_intensity_bar, 100, percent, false)
            stepIds.forEachIndexed { index, id ->
                val stepPercent = (index + 1) * 100 / STEPS
                setContentDescription(id, context.getString(R.string.notif_intensity_step, stepPercent))
                setOnClickPendingIntent(
                    id,
                    PendingIntent.getService(
                        context,
                        REQUEST_CODE_BASE + index,
                        Intent(context, LumenService::class.java)
                            .setAction(LumenService.ACTION_SET_INTENSITY)
                            .putExtra(LumenService.EXTRA_VALUE, stepPercent / 100f),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
        }
    }
}
