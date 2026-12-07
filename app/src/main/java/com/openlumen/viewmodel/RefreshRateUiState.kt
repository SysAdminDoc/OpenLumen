package com.openlumen.viewmodel

import android.content.Context
import android.provider.Settings
import com.openlumen.service.RefreshRateHold
import kotlin.math.roundToInt

/**
 * What the Driver tab needs for "Keep the fastest refresh rate" (#19).
 *
 * [known] is false until the display has been read, and the card stays
 * hidden until then. [topHz] is the rate the hold would ask for, or the one
 * rate the screen has when [canHold] is false. [overlayGranted] is "display
 * over other apps", which the hold's window needs.
 */
data class RefreshRateUiState(
    val known: Boolean = false,
    val topHz: Int = 0,
    val canHold: Boolean = false,
    val overlayGranted: Boolean = false
) {
    companion object {
        fun read(context: Context): RefreshRateUiState {
            val modes = RefreshRateHold.readModes(context) ?: return RefreshRateUiState()
            val top = RefreshRateHold.pickTopMode(modes.current, modes.supported)
            return RefreshRateUiState(
                known = true,
                topHz = (top ?: modes.current).hz.roundToInt(),
                canHold = top != null,
                overlayGranted = Settings.canDrawOverlays(context)
            )
        }
    }
}
