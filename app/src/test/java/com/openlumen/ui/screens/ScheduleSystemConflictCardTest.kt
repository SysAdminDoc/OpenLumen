package com.openlumen.ui.screens

import android.app.Application
import android.provider.Settings
import androidx.activity.ComponentActivity
import com.google.common.truth.Truth.assertThat
import com.openlumen.MainActivity
import com.openlumen.R
import com.openlumen.prefs.EngineKindDto
import com.openlumen.prefs.PreferencesStore
import com.openlumen.service.LumenService
import com.openlumen.service.SystemColorSettingsWatcher
import com.openlumen.ui.ComposeSemantics
import com.openlumen.widget.widgetPreferencesStore
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Through the real activity: the Schedule tab names a system colour setting
 * that wipes the filter, not only Home. The day filter is switched on there.
 */
@RunWith(RobolectricTestRunner::class)
class ScheduleSystemConflictCardTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs: PreferencesStore get() = widgetPreferencesStore(app)
    private val title get() = app.getString(R.string.system_conflict_title)

    @Before fun setUp() {
        LumenService.resetForegroundStateForTest()
    }

    private fun waitForText(activity: ComponentActivity, text: String, shown: Boolean = true): Boolean {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            ComposeSemantics.settle()
            if ((text in ComposeSemantics.texts(activity)) == shown) return true
            Thread.sleep(20)
        }
        return false
    }

    /** As the system does it: the row changes and its observers hear about it. */
    private fun setNightLight(value: Int) {
        val key = SystemColorSettingsWatcher.KEY_NIGHT_ACTIVATED
        Settings.Secure.putInt(app.contentResolver, key, value)
        app.contentResolver.notifyChange(Settings.Secure.getUriFor(key), null)
    }

    /** The Schedule tab's texts, with the filter [enabled] on the SurfaceFlinger driver. */
    private fun scheduleTexts(enabled: Boolean, nightLight: Int): List<String> =
        ComposeSemantics.texts(scheduleTab(enabled, nightLight))

    private fun scheduleTab(enabled: Boolean, nightLight: Int): ComponentActivity {
        setNightLight(nightLight)
        runBlocking {
            prefs.update {
                it.copy(enabled = enabled, engine = EngineKindDto.SurfaceFlinger, forcePinnedEngine = true)
            }
        }
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val filter = app.getString(if (enabled) R.string.home_filter_on else R.string.home_filter_off)
        assertThat(waitForText(activity, filter)).isTrue()
        ComposeSemantics.click(activity, app.getString(R.string.nav_schedule))
        assertThat(waitForText(activity, app.getString(R.string.schedule_title))).isTrue()
        return activity
    }

    @Test fun `the card follows Night Light switched from the shade`() {
        val activity = scheduleTab(enabled = true, nightLight = 1)
        assertThat(waitForText(activity, title)).isTrue()

        setNightLight(0)
        assertThat(waitForText(activity, title, shown = false)).isTrue()

        setNightLight(1)
        assertThat(waitForText(activity, title)).isTrue()
    }

    @Test fun `schedule names Night Light while it overrides the filter`() {
        val texts = scheduleTexts(enabled = true, nightLight = 1)

        assertThat(texts).contains(title)
        assertThat(texts).contains(app.getString(R.string.system_conflict_night_light_on))
    }

    @Test fun `schedule says nothing with Night Light off`() {
        assertThat(scheduleTexts(enabled = true, nightLight = 0)).doesNotContain(title)
    }

    @Test fun `schedule says nothing while the filter is off`() {
        assertThat(scheduleTexts(enabled = false, nightLight = 1)).doesNotContain(title)
    }
}
