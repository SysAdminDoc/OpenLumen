package com.openlumen.diagnostics

import com.openlumen.engine.LumenMatrix
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.effectiveMatrix
import com.openlumen.service.mapScheduleMode
import com.openlumen.service.progressiveIntensityAt
import java.time.ZonedDateTime

/**
 * Convert a [Preferences] snapshot to the [LumenMatrix] the engine would
 * receive next, so the UI can render previews (colour swatches, the
 * blue-channel indicator) without kicking off an engine apply.
 *
 * The service calls this too. It is the one answer, rather than a mirror of
 * one kept in step by a comment.
 *
 * Both the service and the UI call this; they must stay in sync. If you
 * change the math here, change it in the service too — and ideally factor
 * the service path to call back into this object instead of duplicating.
 *
 * Tied to roadmap candidate **C61** (Melanopic / blue-suppression
 * indicator) — the UI uses `[2]` of the returned `scaledRgb()` to derive
 * the indicator value.
 */
object MatrixPreview {

    /**
     * Compute the effective [LumenMatrix] for the given preferences.
     * Mirrors LumenService.matrixFor() — preset OR custom matrix, intensity
     * lerp, gamma, the preset-owned dim combined with the user's additional
     * dim control, contrast scaling + center bias, AMOLED clamp pass-through.
     */
    /**
     * The effective matrix for these preferences.
     *
     * The computation itself is [effectiveMatrix] in core-prefs. It used to
     * live here, in a class named for previews, with a comment asking whoever
     * changed it to remember to change the service too. The service called
     * this anyway, so there was one implementation with two names and a note
     * where the shared ownership should have been.
     */
    fun matrixFor(p: Preferences, now: ZonedDateTime = ZonedDateTime.now()): LumenMatrix {
        // The progressive ramp is part of what is on screen, so it is part of
        // what this returns. Applying it only in the service would put the
        // Home tab's readouts, which describe the output, an evening's worth
        // of intensity behind what the display is actually doing.
        val ramped = progressiveIntensityAt(
            prefs = p,
            mode = mapScheduleMode(p.schedule, nextAlarmAt = null),
            now = now
        )?.let { p.copy(presetIntensity = it) } ?: p

        return ramped.effectiveMatrix()
    }

    /**
     * Blue-channel suppression as a 0..1 fraction. 0.0 means full blue
     * (identity); 1.0 means blue is fully removed. Computed from the
     * effective scaled-RGB triplet so it honors intensity, dim, contrast,
     * gamma, and AMOLED clamp.
     *
     * This is a physical measurement of the output, not a health metric —
     * see `docs/health-evidence.md` for what the app does and does not
     * claim. Surfaced as a numeric indicator in the Home tab for users
     * who want to know how much they've turned blue down.
     */
    fun blueSuppression(p: Preferences): Float {
        val rgb = transformedWhiteRgb(matrixFor(p))
        val blue = rgb.getOrNull(2)?.coerceIn(0f, 1f) ?: 1f
        return (1f - blue).coerceIn(0f, 1f)
    }

    /**
     * Relative luminance reduction for transformed white, using Rec. 709 /
     * sRGB luminance weights. This is a display-output metric, not a sleep
     * or medical efficacy claim.
     */
    fun perceivedLuminanceReduction(p: Preferences): Float {
        val matrix = matrixFor(p)
        val rgb = transformedWhiteRgb(matrix)
        val r = rgb.getOrNull(0) ?: 1f
        val g = rgb.getOrNull(1) ?: 1f
        val b = rgb.getOrNull(2) ?: 1f
        val luminance =
            (0.2126f * r.coerceIn(0f, 1f)) +
                (0.7152f * g.coerceIn(0f, 1f)) +
                (0.0722f * b.coerceIn(0f, 1f))
        return (1f - luminance).coerceIn(0f, 1f)
    }

    /**
     * Whether the blue and brightness readouts describe this output. Both
     * measure what white turns into, which is how much a tint takes away. A
     * matrix with an offset of its own (Smart Dark, #34) flips light and dark
     * instead: white turns black while blue stays blue, so the two would read
     * "100% less blue" for a preset that keeps every color. Home leaves the
     * lines out then. The black and white points add an offset too, but white
     * still reads as white through them, so they don't count here.
     */
    fun readoutsApply(p: Preferences): Boolean = !matrixFor(p).hasMatrixOffset

    /**
     * A swatch for a preset or profile: what white shows as. For a tint the
     * scalar r/g/b are that answer, and they stay the swatch. A matrix with an
     * offset of its own sends white somewhere the scalars can't say (Smart
     * Dark keeps them at 1 for the drivers that can't multiply, and sends
     * white to black), so it goes through the whole transform.
     */
    fun swatchRgb(matrix: LumenMatrix): FloatArray =
        if (matrix.hasMatrixOffset) transformedWhiteRgb(matrix) else floatArrayOf(matrix.r, matrix.g, matrix.b)

    private fun transformedWhiteRgb(matrix: LumenMatrix): FloatArray {
        // The black and white points come last on screen (#34), so they come
        // last here too. At their defaults this hands the array back as is.
        if (!matrix.hasColorMatrix) return matrix.applyLevels(matrix.scalarRgb())
        val m = matrix.surfaceRgbMatrix()
        // The same offset column the compositor gets, so Smart Dark's +1
        // counts here as it does on screen.
        val offset = matrix.surfaceOffset()
        return matrix.applyLevels(
            floatArrayOf(
                (m[0] + m[1] + m[2] + offset[0]).coerceIn(0f, 1f),
                (m[3] + m[4] + m[5] + offset[1]).coerceIn(0f, 1f),
                (m[6] + m[7] + m[8] + offset[2]).coerceIn(0f, 1f)
            )
        )
    }

    private const val MATRIX_COEFF_MIN = -4f
    private const val MATRIX_COEFF_MAX = 4f
    private const val MAX_DIM = 0.95f
}
