package com.openlumen.service

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.openlumen.diagnostics.DiagnosticsLog
import kotlin.math.roundToInt

/** One display mode, reduced to what the refresh hold compares (#19). */
internal data class RefreshMode(val id: Int, val width: Int, val height: Int, val hz: Float)

/** The display's active mode and every mode it offers apps. */
internal data class DisplayModes(val current: RefreshMode, val supported: List<RefreshMode>)

/**
 * Keeps the screen at its fastest refresh rate while the filter is on (#19).
 *
 * Android has no switch an app can flip for this. What it has is a per-window
 * request: `WindowManager.LayoutParams.preferredDisplayModeId`. The window
 * manager walks visible windows from the top and passes the first request it
 * finds to the display, so a window drawn over other apps outranks whatever
 * app is open. This holds one such window: a single transparent pixel in the
 * top corner that takes no touches, no focus and no accessibility focus, and
 * asks for the fastest mode at the screen's current resolution.
 *
 * The request is a vote, not an order. Battery saver, the phone's own peak
 * rate setting and thermal limits all rank above it.
 *
 * The window is up only while the user wants it, the user is unlocked,
 * "display over other apps" is granted, and the screen has more than one
 * rate at its current resolution. [setWanted] and [recheck] re-read all of
 * that; a display change re-reads it too, so a resolution switch moves the
 * request to the new size's fastest mode.
 *
 * Main thread only. Nothing here throws: a window the system refuses is
 * logged and left off.
 */
internal class RefreshRateHold(
    private val context: Context,
    private val isUserUnlocked: () -> Boolean,
    private val logTag: String = "OpenLumen/RefreshHold"
) {
    private val windowManager: WindowManager? = context.getSystemService(WindowManager::class.java)
    private val displayManager: DisplayManager? = context.getSystemService(DisplayManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var wanted = false
    private var listening = false
    private var window: View? = null
    private var heldModeId = 0
    private var lastOffReason: String? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) evaluate()
        }
    }

    /** True while the hold window is attached. */
    val holding: Boolean get() = window != null

    /**
     * Whether the user wants the hold: the filter is on and the switch is on.
     * Re-reads the other conditions every time, since a settings emission is
     * also how the service learns the user just unlocked.
     */
    fun setWanted(want: Boolean) {
        wanted = want
        listenForDisplayChanges(want)
        evaluate()
    }

    /** Read the permission, the lock state and the display modes again. */
    fun recheck() = evaluate()

    /** Drop the window and stop listening, for a service that is going away. */
    fun release() {
        wanted = false
        listenForDisplayChanges(false)
        evaluate()
    }

    private fun listenForDisplayChanges(on: Boolean) {
        if (on == listening) return
        val manager = displayManager ?: return
        try {
            if (on) manager.registerDisplayListener(displayListener, mainHandler)
            else manager.unregisterDisplayListener(displayListener)
            listening = on
        } catch (e: IllegalArgumentException) {
            Log.w(logTag, "display listener ${if (on) "register" else "unregister"} failed: ${e.message}")
        }
    }

    private fun evaluate() {
        val (target, offReason) = target()
        val held = window
        when {
            target == null && held != null -> removeWindow(held, offReason)
            target == null -> lastOffReason = offReason
            held == null -> addWindow(target)
            target.id != heldModeId -> moveWindow(held, target)
        }
    }

    private fun target(): Pair<RefreshMode?, String> {
        if (!wanted) return null to "switched off"
        if (!isUserUnlocked()) return null to "user locked"
        if (!Settings.canDrawOverlays(context)) return null to "display over other apps not granted"
        val modes = readModes(context) ?: return null to "no display"
        val top = pickTopMode(modes.current, modes.supported)
            ?: return null to "one refresh rate at ${modes.current.width}x${modes.current.height}"
        return top to ""
    }

    private fun addWindow(mode: RefreshMode) {
        val manager = windowManager ?: return
        val view = View(context).apply {
            isFocusable = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val failure = attempt("add") { manager.addView(view, layoutParams(mode.id)) }
        if (failure != null) {
            log(DiagnosticsLog.Level.WARN, "refresh hold refused: $failure")
            return
        }
        window = view
        heldModeId = mode.id
        lastOffReason = null
        log(DiagnosticsLog.Level.INFO, "refresh hold on: ${mode.hz.roundToInt()} Hz (mode ${mode.id})")
    }

    private fun moveWindow(view: View, mode: RefreshMode) {
        val manager = windowManager ?: return
        val failure = attempt("update") { manager.updateViewLayout(view, layoutParams(mode.id)) }
        if (failure != null) {
            // The window went away underneath us; start over with a fresh one.
            window = null
            heldModeId = 0
            addWindow(mode)
            return
        }
        heldModeId = mode.id
        log(DiagnosticsLog.Level.INFO, "refresh hold moved: ${mode.hz.roundToInt()} Hz (mode ${mode.id})")
    }

    private fun removeWindow(view: View, reason: String) {
        window = null
        heldModeId = 0
        windowManager?.let { manager -> attempt("remove") { manager.removeView(view) } }
        if (reason != lastOffReason) log(DiagnosticsLog.Level.INFO, "refresh hold off: $reason")
        lastOffReason = reason
    }

    /**
     * Runs one window manager call and returns what went wrong, or null.
     * These are the ways WindowManager reports a refused or vanished window;
     * anything else is a bug and should surface.
     */
    private inline fun attempt(action: String, call: () -> Unit): String? {
        val error: RuntimeException = try {
            call()
            return null
        } catch (e: WindowManager.BadTokenException) {
            e
        } catch (e: WindowManager.InvalidDisplayException) {
            e
        } catch (e: IllegalStateException) {
            e
        } catch (e: IllegalArgumentException) {
            e
        } catch (e: SecurityException) {
            e
        }
        Log.w(logTag, "refresh hold $action failed: ${error.message}", error)
        return "${error.javaClass.simpleName} on $action"
    }

    private fun log(level: DiagnosticsLog.Level, message: String) {
        Log.i(logTag, message)
        DiagnosticsLog.log(context, level, DiagnosticsLog.Category.ENGINE, message)
    }

    companion object {
        /** Window title, which is what `dumpsys window` prints for it. */
        const val WINDOW_TITLE = "OpenLumenRefreshRate"

        /**
         * Fully transparent. Android 12+ caps the opacity of untouchable
         * windows from apps that draw over others, and adds up every such
         * window from one app, so the overlay driver's tint window plus this
         * one could cross the cap and start eating touches. A window at zero
         * always lets touches through.
         */
        const val WINDOW_ALPHA = 0f

        /** Rates this close are one rate reported twice (59.94 and 60). */
        private const val SAME_RATE_HZ = 0.5f

        /**
         * The fastest mode at [current]'s physical resolution, or null when
         * that resolution has only one rate. A faster mode at another
         * resolution never counts: asking for it would change the resolution.
         * Ties keep the current mode, then the lowest id, so the answer stays
         * put across calls.
         */
        fun pickTopMode(current: RefreshMode, supported: List<RefreshMode>): RefreshMode? {
            val sameSize = supported.filter { it.width == current.width && it.height == current.height }
            if (sameSize.isEmpty()) return null
            val slowest = minOf(sameSize.minOf { it.hz }, current.hz)
            val fastest = sameSize.maxOf { it.hz }
            if (fastest - slowest < SAME_RATE_HZ) return null
            val top = sameSize.filter { fastest - it.hz < SAME_RATE_HZ }
            return top.firstOrNull { it.id == current.id } ?: top.minBy { it.id }
        }

        /** The default display's modes, or null when there is no display to read. */
        fun readModes(context: Context): DisplayModes? {
            val display = context.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY)
                ?: return null
            return DisplayModes(
                current = display.mode.toRefreshMode(),
                supported = display.supportedModes.map { it.toRefreshMode() }
            )
        }

        private fun Display.Mode.toRefreshMode() =
            RefreshMode(id = modeId, width = physicalWidth, height = physicalHeight, hz = refreshRate)

        fun layoutParams(modeId: Int): WindowManager.LayoutParams =
            WindowManager.LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.START or Gravity.TOP
                x = 0
                y = 0
                alpha = WINDOW_ALPHA
                preferredDisplayModeId = modeId
                title = WINDOW_TITLE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = 0
                }
            }
    }
}
