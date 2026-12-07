package com.openlumen.prefs

import com.openlumen.engine.safeLevels

/**
 * The black and white point writes (#34), shared by the Home sliders and the
 * automation commands so both land on the same safe pair. A value that is not
 * a number leaves the preferences as they were, the way the dim and intensity
 * commands ignore one. Everything else goes through [safeLevels]: the black
 * point stays in 0..0.5, and the white point stays at least 0.01 above it and
 * no higher than 1.
 */
fun Preferences.withBlackPoint(value: Float): Preferences {
    if (!value.isFinite()) return this
    val (black, white) = safeLevels(value, whitePoint)
    return copy(blackPoint = black, whitePoint = white)
}

/** The white point half of [withBlackPoint], with the same rules. */
fun Preferences.withWhitePoint(value: Float): Preferences {
    if (!value.isFinite()) return this
    val (black, white) = safeLevels(blackPoint, value)
    return copy(blackPoint = black, whitePoint = white)
}

/** Both points at once, for a control that sets the pair. */
fun Preferences.withLevels(blackPoint: Float, whitePoint: Float): Preferences {
    if (!blackPoint.isFinite() || !whitePoint.isFinite()) return this
    val (black, white) = safeLevels(blackPoint, whitePoint)
    return copy(blackPoint = black, whitePoint = white)
}
