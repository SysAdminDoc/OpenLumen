package com.openlumen.ui.screens

import android.app.Application
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.openlumen.MainActivity
import com.openlumen.R
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.service.LumenService
import com.openlumen.testing.updateWhileLooping
import com.openlumen.ui.ComposeSemantics
import com.openlumen.widget.widgetPreferencesStore
import kotlin.math.roundToInt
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * #19 on the Driver tab: the switch saves the choice, a screen with one rate
 * gets a switch that cannot move and says why, and a missing "display over
 * other apps" gets the way to grant it instead of a switch that would do
 * nothing.
 */
@RunWith(RobolectricTestRunner::class)
class TopRefreshRateDriverTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs: PreferencesStore get() = widgetPreferencesStore(app)
    private var controller: ActivityController<MainActivity>? = null
    private val title get() = app.getString(R.string.driver_top_refresh_title)

    @Before fun setUp() {
        LumenService.resetForegroundStateForTest()
        // Off, so opening the app does not try to restart a filter.
        prefs.updateWhileLooping { it.copy(enabled = false, keepTopRefreshRate = false) }
    }

    @After fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        ComposeSemantics.settle()
        prefs.updateWhileLooping { it.copy(keepTopRefreshRate = false) }
        LumenService.resetForegroundStateForTest()
    }

    private val baseMode: Display.Mode
        get() = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).mode

    private fun offerFastMode() {
        val base = baseMode
        ShadowDisplayManager.setSupportedModes(
            Display.DEFAULT_DISPLAY,
            mode(base.modeId, base.physicalWidth, base.physicalHeight, base.refreshRate),
            mode(base.modeId + 10, base.physicalWidth, base.physicalHeight, 120f)
        )
    }

    private fun mode(id: Int, width: Int, height: Int, hz: Float): Display.Mode =
        ReflectionHelpers.callConstructor(
            Display.Mode::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType!!, id),
            ClassParameter.from(Int::class.javaPrimitiveType!!, width),
            ClassParameter.from(Int::class.javaPrimitiveType!!, height),
            ClassParameter.from(Float::class.javaPrimitiveType!!, hz)
        )

    /** Opens the Driver tab and waits for the refresh rate card. */
    private fun driverTab(): MainActivity {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = c
        val activity = c.get()
        val tab = app.getString(R.string.nav_driver)
        awaitText(activity, tab)
        ComposeSemantics.click(activity, tab)
        awaitText(activity, title)
        return activity
    }

    private fun awaitText(activity: MainActivity, text: String, timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ComposeSemantics.settle()
            if (text in ComposeSemantics.texts(activity)) return
            Thread.sleep(20)
        }
        error("\"$text\" never showed: ${ComposeSemantics.texts(activity)}")
    }

    private fun titleNode(activity: MainActivity): SemanticsNode =
        ComposeSemantics.nodes(activity).single {
            title in it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text }
        }

    /** Reads the store off the main thread while Main keeps turning. */
    private fun saved(): Preferences {
        val read = CoroutineScope(Dispatchers.IO).async { prefs.flow.first() }
        val deadline = System.currentTimeMillis() + 10_000
        while (!read.isCompleted) {
            check(System.currentTimeMillis() < deadline) { "preferences read did not finish" }
            shadowOf(app.mainLooper).idle()
            Thread.sleep(10)
        }
        return runBlocking { read.await() }
    }

    @Test fun `the switch saves the choice and names the rate it holds`() {
        offerFastMode()
        ShadowSettings.setCanDrawOverlays(true)
        val activity = driverTab()
        assertThat(titleNode(activity).config.getOrNull(SemanticsProperties.ToggleableState))
            .isEqualTo(ToggleableState.Off)
        assertThat(ComposeSemantics.texts(activity))
            .contains(app.getString(R.string.driver_top_refresh_body, 120))

        ComposeSemantics.click(activity, title)

        val deadline = System.currentTimeMillis() + 10_000
        while (!saved().keepTopRefreshRate && System.currentTimeMillis() < deadline) {
            ComposeSemantics.settle()
        }
        assertThat(saved().keepTopRefreshRate).isTrue()
        ComposeSemantics.settle()
        assertThat(titleNode(activity).config.getOrNull(SemanticsProperties.ToggleableState))
            .isEqualTo(ToggleableState.On)
    }

    @Test fun `a screen with one rate shows a switch that cannot move and says why`() {
        ShadowSettings.setCanDrawOverlays(true)
        val onlyRate = baseMode.refreshRate.roundToInt()
        val activity = driverTab()

        val node = titleNode(activity)
        assertWithMessage("semantics of the switch row").that(SemanticsProperties.Disabled in node.config).isTrue()
        assertThat(node.config.getOrNull(SemanticsProperties.ToggleableState)).isEqualTo(ToggleableState.Off)
        assertThat(ComposeSemantics.texts(activity))
            .contains(app.getString(R.string.driver_top_refresh_single, onlyRate))
    }

    @Test fun `without display over other apps the card offers the way to grant it`() {
        offerFastMode()
        ShadowSettings.setCanDrawOverlays(false)
        val activity = driverTab()

        val texts = ComposeSemantics.texts(activity)
        assertThat(texts).contains(app.getString(R.string.driver_top_refresh_needs_overlay))
        assertThat(texts).contains(app.getString(R.string.perm_overlay_grant))
        // No switch at all, since one would do nothing.
        assertThat(titleNode(activity).config.getOrNull(SemanticsProperties.ToggleableState)).isNull()
    }
}
