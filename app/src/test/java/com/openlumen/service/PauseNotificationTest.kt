package com.openlumen.service

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat
import com.google.common.truth.Truth.assertThat
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.ScheduleDto
import com.openlumen.prefs.ScheduleModeDto
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The notification offers a pause while the filter is on, a countdown and
 * Resume while paused, and the schedule alarm wakes when the pause ends.
 */
@RunWith(RobolectricTestRunner::class)
class PauseNotificationTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun build(pausedUntilMs: Long? = null, canPause: Boolean = false): Notification =
        NotificationCompat.Builder(context, "test").addPauseControls(context, pausedUntilMs, canPause).build()

    private fun titles(n: Notification) = n.actions.orEmpty().map { it.title.toString() }

    @Test fun `pause buttons while the filter is on`() {
        assertThat(titles(build(canPause = true))).containsExactly("Pause 15 min", "Pause 30 min").inOrder()
    }

    @Test fun `no pause in standby`() {
        assertThat(titles(build())).isEmpty()
    }

    @Test fun `a countdown and resume while paused`() {
        val until = System.currentTimeMillis() + 60_000L
        val n = build(pausedUntilMs = until, canPause = true)
        assertThat(titles(n)).containsExactly("Resume")
        assertThat(n.`when`).isEqualTo(until)
        assertThat(n.extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)).isTrue()
    }

    @Test fun `the schedule alarm wakes at the end of a pause`() {
        val zone = ZoneId.of("Europe/Warsaw")
        val noon = ZonedDateTime.of(2026, 11, 14, 12, 0, 0, 0, zone)
        val evening = ZonedDateTime.of(2026, 11, 14, 20, 0, 0, 0, zone)
        val prefs = Preferences(
            enabled = true,
            schedule = ScheduleDto(mode = ScheduleModeDto.FixedTime, startHour = 20, endHour = 7)
        )
        val mode = mapScheduleMode(prefs.schedule, nextAlarmAt = null)
        val until = noon.plusMinutes(15)
        val paused = prefs.copy(pausedUntilMs = until.toInstant().toEpochMilli())

        assertThat(nextScheduleWake(paused, mode, noon)?.toInstant()).isEqualTo(until.toInstant())
        assertThat(nextScheduleWake(paused, mode, until.plusMinutes(1))?.toInstant()).isEqualTo(evening.toInstant())
        assertThat(nextScheduleWake(prefs, mode, noon)?.toInstant()).isEqualTo(evening.toInstant())
    }
}
