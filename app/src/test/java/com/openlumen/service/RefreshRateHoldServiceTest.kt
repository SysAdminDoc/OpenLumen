package com.openlumen.service

import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import android.view.View
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import com.google.common.truth.Truth.assertThat
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.testing.updateWhileLooping
import com.openlumen.widget.widgetPreferencesStore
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
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * #19, through the real service: the refresh hold follows the filter and the
 * switch, notices a revoked permission when the app asks it to look at the
 * overlay again, and never outlives the service.
 */
@RunWith(RobolectricTestRunner::class)
class RefreshRateHoldServiceTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs: PreferencesStore get() = widgetPreferencesStore(app)
    private val services = mutableListOf<ServiceController<LumenService>>()
    private var fastId = 0

    @Before fun setUp() {
        LumenService.resetForegroundStateForTest()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        ShadowSettings.setCanDrawOverlays(true)
        val base = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).mode
        fastId = base.modeId + 10
        ShadowDisplayManager.setSupportedModes(
            Display.DEFAULT_DISPLAY,
            mode(base.modeId, base.physicalWidth, base.physicalHeight, base.refreshRate),
            mode(fastId, base.physicalWidth, base.physicalHeight, 120f)
        )
        prefs.updateWhileLooping { Preferences(enabled = true, keepTopRefreshRate = true) }
    }

    @After fun tearDown() {
        shadowOf(app.mainLooper).idle()
        services.filter { it.get().lifecycle.currentState != Lifecycle.State.DESTROYED }
            .forEach { it.destroy() }
        // The store outlives this class in the JVM; a switch left on would
        // change what the next class's activity sends the service.
        prefs.updateWhileLooping { it.copy(keepTopRefreshRate = false) }
        LumenService.resetForegroundStateForTest()
        shadowOf(app.getSystemService(ActivityManager::class.java)).setServices(emptyList())
    }

    private fun mode(id: Int, width: Int, height: Int, hz: Float): Display.Mode =
        ReflectionHelpers.callConstructor(
            Display.Mode::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType!!, id),
            ClassParameter.from(Int::class.javaPrimitiveType!!, width),
            ClassParameter.from(Int::class.javaPrimitiveType!!, height),
            ClassParameter.from(Float::class.javaPrimitiveType!!, hz)
        )

    private fun holdWindows(): List<View> =
        (shadowOf(app.getSystemService(WindowManager::class.java)) as ShadowWindowManagerImpl).views
            .filter { (it.layoutParams as? WindowManager.LayoutParams)?.title?.toString() == RefreshRateHold.WINDOW_TITLE }

    /** Turns the main looper until the hold has [count] windows, or the time runs out. */
    private fun awaitHoldWindows(count: Int, timeoutMs: Long = 10_000): List<View> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (holdWindows().size != count && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        return holdWindows()
    }

    private fun runningService(): ServiceController<LumenService> {
        val controller = Robolectric.buildService(LumenService::class.java)
        services += controller
        controller.create().startCommand(0, 1)
        assertThat(awaitHoldWindows(1)).hasSize(1)
        return controller
    }

    @Test fun `the running service holds the fastest mode while the switch is on`() {
        runningService()

        val lp = holdWindows().single().layoutParams as WindowManager.LayoutParams
        assertThat(lp.preferredDisplayModeId).isEqualTo(fastId)
    }

    @Test fun `turning the switch off drops the window and turning it on brings it back`() {
        runningService()

        prefs.updateWhileLooping { it.copy(keepTopRefreshRate = false) }
        assertThat(awaitHoldWindows(0)).isEmpty()

        prefs.updateWhileLooping { it.copy(keepTopRefreshRate = true) }
        assertThat(awaitHoldWindows(1)).hasSize(1)
    }

    @Test fun `turning the filter off drops the window`() {
        runningService()

        prefs.updateWhileLooping { it.copy(enabled = false) }

        assertThat(awaitHoldWindows(0)).isEmpty()
    }

    @Test fun `a permission taken away is noticed on the next overlay check`() {
        val controller = runningService()

        ShadowSettings.setCanDrawOverlays(false)
        controller.withIntent(Intent(app, LumenService::class.java).setAction(LumenService.ACTION_CHECK_OVERLAY))
            .startCommand(0, 2)

        assertThat(awaitHoldWindows(0)).isEmpty()
    }

    @Test fun `stopping the service drops the window`() {
        val controller = runningService()

        controller.destroy()

        assertThat(awaitHoldWindows(0)).isEmpty()
    }
}
