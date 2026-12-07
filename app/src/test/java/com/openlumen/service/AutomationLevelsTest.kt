package com.openlumen.service

import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import androidx.lifecycle.Lifecycle
import com.google.common.truth.Truth.assertThat
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.testing.updateWhileLooping
import com.openlumen.widget.widgetPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowAlarmManager

/**
 * #34. The black and white point commands, as the service receives them from
 * the automation receiver: the value lands on the nearest safe pair, and a
 * value that is not a number changes nothing. The token side is in
 * [AutomationReceiverTest] and [AutomationReceiverDeliveryTest].
 */
@RunWith(RobolectricTestRunner::class)
class AutomationLevelsTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs: PreferencesStore get() = widgetPreferencesStore(app)
    private val services = mutableListOf<ServiceController<LumenService>>()

    @Before fun setUp() {
        LumenService.resetForegroundStateForTest()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        prefs.updateWhileLooping { Preferences(enabled = true) }
    }

    @After fun tearDown() {
        shadowOf(app.mainLooper).idle()
        services.filter { it.get().lifecycle.currentState != Lifecycle.State.DESTROYED }
            .forEach { it.destroy() }
        prefs.updateWhileLooping { it }
        LumenService.resetForegroundStateForTest()
        shadowOf(app.getSystemService(ActivityManager::class.java)).setServices(emptyList())
    }

    private var startId = 0

    /** One running service per test, and each command a start on it, the way the receiver delivers. */
    private fun command(action: String, value: Float?) {
        val intent = Intent(app, LumenService::class.java)
            .setAction(action)
            .apply { value?.let { putExtra(LumenService.EXTRA_VALUE, it) } }
        val controller = services.firstOrNull()
            ?: Robolectric.buildService(LumenService::class.java).also { services += it }.create()
        controller.withIntent(intent).startCommand(0, ++startId)
    }

    /** Reads off Main while the looper turns, so a write the service launched can land. */
    private fun awaitPrefs(timeoutMs: Long = 10_000, done: (Preferences) -> Boolean): Preferences {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val read = CoroutineScope(Dispatchers.Default).async { prefs.flow.first() }
            while (!read.isCompleted) {
                shadowOf(app.mainLooper).idle()
                Thread.sleep(10)
            }
            val current = runBlocking { read.await() }
            if (done(current) || System.currentTimeMillis() > deadline) return current
            shadowOf(app.mainLooper).idle()
            Thread.sleep(20)
        }
    }

    @Test fun `set black point stores the value it was sent`() {
        command(LumenService.ACTION_SET_BLACK_POINT, 0.1f)

        val stored = awaitPrefs { it.blackPoint != 0f }
        assertThat(stored.blackPoint).isEqualTo(0.1f)
        assertThat(stored.whitePoint).isEqualTo(1f)
    }

    @Test fun `set black point past half stops at half`() {
        command(LumenService.ACTION_SET_BLACK_POINT, 0.9f)

        val stored = awaitPrefs { it.blackPoint != 0f }
        assertThat(stored.blackPoint).isEqualTo(0.5f)
    }

    @Test fun `set white point stores 2 percent and keeps a gap above black`() {
        command(LumenService.ACTION_SET_WHITE_POINT, 0.02f)
        assertThat(awaitPrefs { it.whitePoint != 1f }.whitePoint).isEqualTo(0.02f)

        command(LumenService.ACTION_SET_WHITE_POINT, -3f)
        assertThat(awaitPrefs { it.whitePoint != 0.02f }.whitePoint).isWithin(1e-4f).of(0.01f)
    }

    @Test fun `set white point under the black point lifts it just clear`() {
        prefs.updateWhileLooping { it.copy(blackPoint = 0.3f) }

        command(LumenService.ACTION_SET_WHITE_POINT, 0.1f)

        val stored = awaitPrefs { it.whitePoint != 1f }
        assertThat(stored.blackPoint).isEqualTo(0.3f)
        assertThat(stored.whitePoint).isWithin(1e-4f).of(0.31f)
    }

    @Test fun `a command with no number changes nothing`() {
        prefs.updateWhileLooping { it.copy(blackPoint = 0.2f, whitePoint = 0.8f) }

        command(LumenService.ACTION_SET_BLACK_POINT, Float.NaN)
        command(LumenService.ACTION_SET_BLACK_POINT, null)
        command(LumenService.ACTION_SET_WHITE_POINT, Float.POSITIVE_INFINITY)
        // Positive control: this one lands, and the three above were handled
        // before it, so the black point it leaves alone is a real negative.
        command(LumenService.ACTION_SET_WHITE_POINT, 0.6f)

        val stored = awaitPrefs { it.whitePoint != 0.8f }
        assertThat(stored.whitePoint).isEqualTo(0.6f)
        assertThat(stored.blackPoint).isEqualTo(0.2f)
    }
}
