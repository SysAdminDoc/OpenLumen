package com.openlumen.service

import android.app.Application
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * #19. The refresh hold is one transparent pixel drawn over other apps that
 * asks for the screen's fastest mode. It has to be there exactly when the
 * user wants it and Android allows it, and gone the moment either stops
 * being true, since a window left behind keeps costing battery.
 */
@RunWith(RobolectricTestRunner::class)
class RefreshRateHoldTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private var unlocked = true
    private val holds = mutableListOf<RefreshRateHold>()

    /** The mode the display is in. Robolectric keeps it while the offered list changes. */
    private lateinit var base: Display.Mode

    @Before fun setUp() {
        ShadowSettings.setCanDrawOverlays(true)
        base = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).mode
    }

    @After fun tearDown() {
        holds.forEach { it.release() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun hold() = RefreshRateHold(app, { unlocked }).also { holds += it }

    private fun mode(id: Int, width: Int, height: Int, hz: Float): Display.Mode =
        ReflectionHelpers.callConstructor(
            Display.Mode::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType!!, id),
            ClassParameter.from(Int::class.javaPrimitiveType!!, width),
            ClassParameter.from(Int::class.javaPrimitiveType!!, height),
            ClassParameter.from(Float::class.javaPrimitiveType!!, hz)
        )

    private fun sameSize(id: Int, hz: Float) = mode(id, base.physicalWidth, base.physicalHeight, hz)

    /** The display offers its current mode plus [others]. */
    private fun offer(vararg others: Display.Mode) {
        ShadowDisplayManager.setSupportedModes(
            Display.DEFAULT_DISPLAY,
            sameSize(base.modeId, base.refreshRate),
            *others
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    private val fastId get() = base.modeId + 10

    /** Two rates at the current size, and a faster one at a larger size that must be ignored. */
    private fun offerFastScreen() = offer(
        sameSize(fastId, 120f),
        mode(base.modeId + 11, base.physicalWidth * 2, base.physicalHeight * 2, 144f)
    )

    private fun holdWindows(): List<View> =
        (shadowOf(app.getSystemService(WindowManager::class.java)) as ShadowWindowManagerImpl).views
            .filter { (it.layoutParams as? WindowManager.LayoutParams)?.title?.toString() == RefreshRateHold.WINDOW_TITLE }

    private fun heldParams(): WindowManager.LayoutParams =
        holdWindows().single().layoutParams as WindowManager.LayoutParams

    @Test fun `one transparent untouchable pixel asks for the fastest mode at this resolution`() {
        offerFastScreen()
        val hold = hold()

        hold.setWanted(true)
        hold.setWanted(true)
        hold.recheck()

        assertThat(holdWindows()).hasSize(1)
        val lp = heldParams()
        assertThat(lp.type).isEqualTo(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        assertThat(lp.width).isEqualTo(1)
        assertThat(lp.height).isEqualTo(1)
        assertThat(lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE).isNotEqualTo(0)
        assertThat(lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE).isNotEqualTo(0)
        assertThat(lp.format).isEqualTo(PixelFormat.TRANSLUCENT)
        assertThat(lp.gravity).isEqualTo(Gravity.START or Gravity.TOP)
        // Android 12+ lets touches through an untouchable overlay only up to
        // 0.8 opacity, counted across all of this app's overlays together.
        assertThat(lp.alpha).isEqualTo(0f)
        assertThat(lp.preferredDisplayModeId).isEqualTo(fastId)
        assertThat(holdWindows().single().importantForAccessibility)
            .isEqualTo(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
        assertThat(hold.holding).isTrue()
    }

    @Test fun `nothing is added while the switch is off`() {
        offerFastScreen()

        hold().setWanted(false)

        assertThat(holdWindows()).isEmpty()
    }

    @Test fun `nothing is added without display over other apps`() {
        offerFastScreen()
        ShadowSettings.setCanDrawOverlays(false)

        hold().setWanted(true)

        assertThat(holdWindows()).isEmpty()
    }

    @Test fun `nothing is added on a screen with one rate`() {
        offer(mode(base.modeId + 11, base.physicalWidth * 2, base.physicalHeight * 2, 144f))

        hold().setWanted(true)

        assertThat(holdWindows()).isEmpty()
    }

    @Test fun `nothing is added before the user unlocks, and the hold starts once they do`() {
        offerFastScreen()
        unlocked = false
        val hold = hold()

        hold.setWanted(true)
        assertThat(holdWindows()).isEmpty()

        unlocked = true
        hold.setWanted(true)
        assertThat(holdWindows()).hasSize(1)
    }

    @Test fun `turning the switch off removes the window`() {
        offerFastScreen()
        val hold = hold()
        hold.setWanted(true)
        assertThat(holdWindows()).hasSize(1)

        hold.setWanted(false)
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(holdWindows()).isEmpty()
        assertThat(hold.holding).isFalse()
    }

    @Test fun `a permission taken away removes the window on the next check`() {
        offerFastScreen()
        val hold = hold()
        hold.setWanted(true)
        assertThat(holdWindows()).hasSize(1)

        ShadowSettings.setCanDrawOverlays(false)
        hold.recheck()
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(holdWindows()).isEmpty()
    }

    @Test fun `a display that drops to one rate removes the window by itself`() {
        offerFastScreen()
        val hold = hold()
        hold.setWanted(true)
        assertThat(holdWindows()).hasSize(1)

        // No recheck: the display listener has to notice.
        offer()

        assertThat(holdWindows()).isEmpty()
    }

    @Test fun `a display change moves the request to the new fastest mode`() {
        offer(sameSize(base.modeId + 12, 90f))
        val hold = hold()
        hold.setWanted(true)
        assertThat(heldParams().preferredDisplayModeId).isEqualTo(base.modeId + 12)

        offer(sameSize(base.modeId + 12, 90f), sameSize(fastId, 120f))

        assertThat(holdWindows()).hasSize(1)
        assertThat(heldParams().preferredDisplayModeId).isEqualTo(fastId)
    }

    @Test fun `release removes the window and a later display change does not bring it back`() {
        offerFastScreen()
        val hold = hold()
        hold.setWanted(true)
        assertThat(holdWindows()).hasSize(1)

        hold.release()
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(holdWindows()).isEmpty()

        offer(sameSize(fastId, 120f))
        assertThat(holdWindows()).isEmpty()
    }
}
