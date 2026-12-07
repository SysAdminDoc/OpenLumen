package com.openlumen.prefs

import com.openlumen.engine.Kelvin
import com.openlumen.engine.LumenMatrix
import com.openlumen.engine.Presets
import com.openlumen.engine.composeDim
import com.openlumen.engine.safeLevels
import com.openlumen.engine.withContrast
import com.openlumen.engine.withGrayscale
import com.openlumen.engine.withLevels

/**
 * The [LumenMatrix] a [Preferences] snapshot resolves to.
 *
 * This is the authoritative answer to "what should the screen look like right
 * now", and it used to live in the app module, in a class named for previews,
 * with a comment asking whoever changed it to remember to change the service
 * too. The service called it anyway. It belongs next to the preferences it
 * reads, with the matrix arithmetic itself down in core-engine where the
 * matrix is defined.
 */
fun Preferences.effectiveMatrix(): LumenMatrix {
    if (activePresetKey == Preferences.OFF_PRESET_KEY) return LumenMatrix.IDENTITY

    val raw = Presets.byKey(activePresetKey)?.matrix ?: customMatrix.asCustomBase()
    val scaled = raw.withIntensity(presetIntensity.coerceIn(0f, 1f))

    return scaled
        .copy(
            gammaR = customMatrix.gammaR,
            gammaG = customMatrix.gammaG,
            gammaB = customMatrix.gammaB,
            // A preset such as Deep Sleep or PWM Comfort owns a baseline dim,
            // and the preference is an additional control rather than a
            // replacement, so the two compose.
            dim = composeDim(scaled.dim, dim),
            amoledClamp = amoledBlackClamp
        )
        .withContrast(contrast.coerceIn(Preferences.CONTRAST_MIN, Preferences.CONTRAST_MAX))
        // Last, so the gray is taken from the source pixel and everything
        // above, tint, dim and contrast included, is applied to it.
        .let { if (grayscale) it.withGrayscale(1f) else it }
        // The black and white points act on the finished picture (#34), so
        // they come after contrast. The matrix applies them last wherever
        // they are set; setting them here keeps the order easy to read.
        .withLevels(blackPoint, whitePoint)
}

/**
 * The matrix for the hours outside the schedule window when
 * [ScheduleDto.dayFilter] is on: a plain colour temperature with its own dim.
 *
 * Deliberately not the preset path above. The day filter is a second, simpler
 * setting, so the evening preset's intensity, gamma and contrast do not leak
 * into it; the AMOLED clamp is a property of the panel, not the preset, and
 * carries over. So does grayscale: it answers the reader's colour sensitivity
 * rather than the preset, and the Grayscale tile stays lit through the day, so
 * a day filter in full colour under a lit tile told the user something false.
 *
 * With [ScheduleDto.dayPresetKey] set (#32) the day shows that preset instead,
 * through the same path as the evening preset, so intensity, gamma, contrast
 * and grayscale apply to it as they do at night. The day dim takes the place
 * of the Home tab's dim, because the day card has its own. The progressive
 * ramp never runs outside the window, so the preset path here needs no clock.
 */
fun Preferences.dayMatrix(): LumenMatrix {
    val dayDim = schedule.dayDim.takeIf { it.isFinite() }?.coerceIn(0f, ScheduleDto.DAY_DIM_MAX) ?: 0f
    schedulePresetKeyOrNull(schedule.dayPresetKey)?.let { key ->
        return copy(activePresetKey = key, dim = dayDim).effectiveMatrix()
    }
    val rgb = Kelvin.toRgb(
        schedule.dayKelvin.coerceIn(ScheduleDto.DAY_KELVIN_MIN, ScheduleDto.DAY_KELVIN_MAX)
    )
    return LumenMatrix(
        r = rgb.r,
        g = rgb.g,
        b = rgb.b,
        dim = dayDim,
        amoledClamp = amoledBlackClamp
    ).let { if (grayscale) it.withGrayscale(1f) else it }
}

/**
 * These preferences with the bedtime preset as the active one, or null when
 * no usable bedtime preset is chosen (#32). Everything else, the progressive
 * ramp included, carries over: bedtime is the same evening, later.
 */
fun Preferences.bedtimePreferences(): Preferences? =
    schedulePresetKeyOrNull(schedule.bedtimePresetKey)?.let { copy(activePresetKey = it) }

/**
 * [key] when a schedule phase can show it, otherwise null: a catalogue preset
 * or the custom RGB state. Off is left out, because a day or bedtime "preset"
 * of Off is the filter switching off, which the schedule already says.
 */
fun schedulePresetKeyOrNull(key: String?): String? = key?.takeIf {
    it != Preferences.OFF_PRESET_KEY &&
        (it == Preferences.CUSTOM_PRESET_KEY || Presets.byKey(it) != null)
}

/**
 * The custom RGB state as a matrix, carrying only what the custom controls set.
 *
 * Deliberately not [toMatrix]. The persisted DTO can hold a dim, a bias and a
 * correction mode, because a saved profile or an imported backup round-trips
 * whatever was in it, but the custom RGB screen sets none of those: dim comes
 * from its own control and composes with the preset's, gamma is applied
 * separately below, and a correction mode belongs to a named preset. Mapping
 * every field here would change what the screen renders for any profile whose
 * snapshot happens to carry one, which is a silent behaviour change rather
 * than a fix.
 */
private fun MatrixDto.asCustomBase(): LumenMatrix = LumenMatrix(
    r = r,
    g = g,
    b = b,
    hasColorMatrix = hasColorMatrix,
    matrixRr = matrixRr,
    matrixRg = matrixRg,
    matrixRb = matrixRb,
    matrixGr = matrixGr,
    matrixGg = matrixGg,
    matrixGb = matrixGb,
    matrixBr = matrixBr,
    matrixBg = matrixBg,
    matrixBb = matrixBb
)

/**
 * The persisted form of a matrix, as a matrix.
 *
 * This mapping existed twice: once in the app's direct-boot mirror and once
 * inline in the preview code, because neither core module could see the other.
 * core-prefs depends on core-engine now, so it lives here and both callers use
 * it.
 */
fun MatrixDto.toMatrix(amoledClamp: Boolean = false): LumenMatrix = LumenMatrix(
    r = r,
    g = g,
    b = b,
    biasR = biasR,
    biasG = biasG,
    biasB = biasB,
    dim = dim,
    gammaR = gammaR,
    gammaG = gammaG,
    gammaB = gammaB,
    amoledClamp = amoledClamp,
    hasColorMatrix = hasColorMatrix,
    matrixRr = matrixRr,
    matrixRg = matrixRg,
    matrixRb = matrixRb,
    matrixGr = matrixGr,
    matrixGg = matrixGg,
    matrixGb = matrixGb,
    matrixBr = matrixBr,
    matrixBg = matrixBg,
    matrixBb = matrixBb,
    matrixOffsetR = matrixOffsetR,
    matrixOffsetG = matrixOffsetG,
    matrixOffsetB = matrixOffsetB,
    daltonizer = com.openlumen.engine.Daltonizer.entries
        .firstOrNull { it.name == daltonizer }
        ?: com.openlumen.engine.Daltonizer.NONE,
    desaturation = if (desaturation.isFinite()) desaturation.coerceIn(0f, 1f) else 0f,
    blackPoint = safeLevels(blackPoint, whitePoint).first,
    whitePoint = safeLevels(blackPoint, whitePoint).second
)

/** The inverse of [toMatrix]. */
fun LumenMatrix.toDto(): MatrixDto = MatrixDto(
    r = r,
    g = g,
    b = b,
    biasR = biasR,
    biasG = biasG,
    biasB = biasB,
    dim = dim,
    gammaR = gammaR,
    gammaG = gammaG,
    gammaB = gammaB,
    hasColorMatrix = hasColorMatrix,
    matrixRr = matrixRr,
    matrixRg = matrixRg,
    matrixRb = matrixRb,
    matrixGr = matrixGr,
    matrixGg = matrixGg,
    matrixGb = matrixGb,
    matrixBr = matrixBr,
    matrixBg = matrixBg,
    matrixBb = matrixBb,
    matrixOffsetR = matrixOffsetR,
    matrixOffsetG = matrixOffsetG,
    matrixOffsetB = matrixOffsetB,
    daltonizer = daltonizer.takeIf { it != com.openlumen.engine.Daltonizer.NONE }?.name,
    desaturation = desaturation,
    blackPoint = blackPoint,
    whitePoint = whitePoint
)
