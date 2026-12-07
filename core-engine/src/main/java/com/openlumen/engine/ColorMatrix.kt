package com.openlumen.engine

/**
 * AOSP's own display colour-correction modes, as written to
 * `Settings.Secure.accessibility_display_daltonizer`. `ColorDisplayService`
 * observes that row and installs the matching matrix at the same place in the
 * pipeline it installs Night Light, so a driver that cannot accept an arbitrary
 * matrix can still reach real grayscale and colour-vision correction.
 *
 * Values are `AccessibilityManager.DALTONIZER_*`: monochromacy is 0 and the
 * correction modes are 11, 12 and 13. They are not public SDK constants, which
 * is why they are restated here rather than referenced.
 *
 * The matrices AOSP applies for these are Machado 2009; OpenLumen's own
 * matrix-capable path uses Viénot 1999, so the two paths do not render
 * identically. That is disclosed rather than hidden: see [EngineCapability].
 */
enum class Daltonizer(val secureValue: Int) {
    NONE(-1),
    MONOCHROMACY(0),
    PROTANOMALY(11),
    DEUTERANOMALY(12),
    TRITANOMALY(13)
}

/**
 * 4x5 color matrix in RGBA-out, RGBA-in transform form.
 *
 * SurfaceFlinger's 1015 transaction code accepts a 16-element float[] representing
 * a 4x4 matrix (no translation column; that is what the per-channel `bias` provides).
 * We carry bias separately because SurfaceFlinger can consume the full affine
 * transform, while scalar consumer engines need the documented [scalarRgb]
 * projection below.
 */
data class LumenMatrix(
    val r: Float = 1f,
    val g: Float = 1f,
    val b: Float = 1f,
    val biasR: Float = 0f,
    val biasG: Float = 0f,
    val biasB: Float = 0f,
    val dim: Float = 0f,
    val gammaR: Float = 1f,
    val gammaG: Float = 1f,
    val gammaB: Float = 1f,
    /**
     * AMOLED black clamp (roadmap **C66**). When set, any channel scalar
     * computed by [scaledRgb] below [AMOLED_CLAMP_THRESHOLD] snaps to 0.
     * On OLED panels this turns the relevant subpixels fully off, which
     * is a measurable power saving in the warm/dim end of the tinting
     * range. On LCD panels this is a no-op (the backlight stays lit
     * regardless of pixel value).
     */
    val amoledClamp: Boolean = false,
    /**
     * The system colour-correction mode that most closely matches this
     * transform, for drivers that can only select one of AOSP's own modes
     * rather than accept an arbitrary matrix. [Daltonizer.NONE] on everything
     * except the grayscale and colour-vision presets.
     */
    val daltonizer: Daltonizer = Daltonizer.NONE,
    /**
     * Optional full RGB transform for matrix-capable engines. The scalar
     * [r], [g], and [b] fields remain the fallback for CDM, KCAL, and the
     * rootless overlay path, which cannot consume cross-channel terms.
     */
    val hasColorMatrix: Boolean = false,
    val matrixRr: Float = 1f,
    val matrixRg: Float = 0f,
    val matrixRb: Float = 0f,
    val matrixGr: Float = 0f,
    val matrixGg: Float = 1f,
    val matrixGb: Float = 0f,
    val matrixBr: Float = 0f,
    val matrixBg: Float = 0f,
    val matrixBb: Float = 1f,
    /**
     * The colour matrix's own offset, added to each output channel along
     * with the cross-channel terms (#34). Smart Dark needs it to send white to
     * black. It belongs to the matrix stage, so dim and gamma scale it with
     * its row and contrast scales it with the coefficients, which keeps it
     * apart from [biasR], the offset contrast adds around mid gray. The
     * scalar projections leave it out with the rest of the matrix, and it is
     * only read when [hasColorMatrix] is set.
     */
    val matrixOffsetR: Float = 0f,
    val matrixOffsetG: Float = 0f,
    val matrixOffsetB: Float = 0f,
    /**
     * How far the picture goes to gray underneath a tint, 0 to 1 (#32).
     *
     * The full-matrix path already carries the gray stage in the matrix
     * fields, so this is for the drivers that cannot multiply. The
     * secure-settings driver reads it as "select the system's monochromacy
     * mode and keep Night Light on at the tint's temperature", which the
     * system composes into a tinted gray. It is only set when [r], [g] and
     * [b] are a tint the user chose. A grayscale or colour-vision preset's
     * scalars are a fallback for its correction mode, not a tint, so
     * [withGrayscale] leaves this at zero for those and the mode alone
     * renders them.
     */
    val desaturation: Float = 0f,
    /**
     * Black and white points (#34), the last stage of the transform. Each
     * output channel `v` becomes `(v - blackPoint) / (whitePoint - blackPoint)`,
     * so anything at or under the black point shows as black, anything at or
     * over the white point shows as white, and the range between is
     * stretched across the screen. Read through [safeLevels], so a pair out
     * of range renders as the nearest safe one. It is an offset plus a gain
     * past one, which only the compositor can take, so it reports
     * [EngineCapability.OFFSET] and the scalar projections leave it out.
     */
    val blackPoint: Float = 0f,
    val whitePoint: Float = 1f
) {
    /** Scale factor [0,1] for a final brightness reduction beyond panel minimum. */
    val effectiveDim: Float get() = dim.finiteIn(0f, 0.95f, default = 0f)

    /** True when the black or white point moves anything (#34). */
    val hasLevels: Boolean get() = levelsOrNull() != null

    /** True when the colour matrix adds an offset of its own, as Smart Dark does. */
    val hasMatrixOffset: Boolean
        get() = hasColorMatrix && (
            matrixOffsetR.matrixCoeff(default = 0f) != 0f ||
                matrixOffsetG.matrixCoeff(default = 0f) != 0f ||
                matrixOffsetB.matrixCoeff(default = 0f) != 0f
            )

    /**
     * True when the colour matrix carries no cross-channel terms, so a scalar
     * driver loses nothing by ignoring it. `withIntensity(0f)` produces exactly
     * this, which is why the check is on the values rather than on
     * [hasColorMatrix].
     */
    fun isDiagonalMatrix(): Boolean =
        matrixRg == 0f && matrixRb == 0f &&
            matrixGr == 0f && matrixGb == 0f &&
            matrixBr == 0f && matrixBg == 0f

    /**
     * Per-channel scalar after dim and per-channel gamma have been folded in.
     *
     * Gamma math: effective = pow(scale * (1 - dim), 1 / gamma).
     * At gamma=1.0 (default) this collapses to the simple `scale * (1 - dim)` form.
     * Gamma > 1.0 lifts mid-tones (less aggressive); gamma < 1.0 deepens them.
     *
     * For overlay/scalar engines this is a "feel" knob, not a per-pixel gamma —
     * a true gamma LUT would require touching the GPU shader, which root engines
     * effectively do via SurfaceFlinger's color matrix but is out of reach for
     * the overlay path.
     */
    fun scaledRgb(): FloatArray {
        val dimFactor = (1f - effectiveDim).toDouble()
        val rd = (r.finiteIn(0f, 1f, default = 1f).toDouble() * dimFactor).coerceAtLeast(0.0)
        val gd = (g.finiteIn(0f, 1f, default = 1f).toDouble() * dimFactor).coerceAtLeast(0.0)
        val bd = (b.finiteIn(0f, 1f, default = 1f).toDouble() * dimFactor).coerceAtLeast(0.0)
        val scaled = floatArrayOf(
            Math.pow(rd, 1.0 / gammaR.finiteIn(0.05f, 5f, default = 1f)).toFloat(),
            Math.pow(gd, 1.0 / gammaG.finiteIn(0.05f, 5f, default = 1f)).toFloat(),
            Math.pow(bd, 1.0 / gammaB.finiteIn(0.05f, 5f, default = 1f)).toFloat()
        )
        if (amoledClamp) {
            for (i in scaled.indices) {
                if (scaled[i] < AMOLED_CLAMP_THRESHOLD) scaled[i] = 0f
            }
        }
        return scaled
    }

    /**
     * Best-effort per-channel projection for engines that cannot consume an
     * additive bias or cross-channel matrix. The projection evaluates the
     * affine transform at white (`scaled channel + bias`) and clamps it to the
     * scalar engine's 0..1 range. This preserves the white endpoint of the
     * centered contrast transform; black and midtones cannot be represented by
     * a scalar multiplier and are intentionally an approximation.
     *
     * Matrix-capable engines must continue to use [toSurfaceFlinger16] so they
     * retain the full cross-channel terms and bias.
     */
    fun scalarRgb(): FloatArray {
        val scaled = scaledRgb()
        return floatArrayOf(
            (scaled[0] + biasR.finiteIn(-1f, 1f, default = 0f)).coerceIn(0f, 1f),
            (scaled[1] + biasG.finiteIn(-1f, 1f, default = 0f)).coerceIn(0f, 1f),
            (scaled[2] + biasB.finiteIn(-1f, 1f, default = 0f)).coerceIn(0f, 1f)
        )
    }

    /**
     * Row-major 3x3 RGB transform for matrix-capable engines. Normal scalar
     * matrices are represented as a diagonal transform; CVD presets can supply
     * off-diagonal terms while still retaining scalar fallbacks.
     */
    fun surfaceRgbMatrix(): FloatArray {
        if (!hasColorMatrix) {
            val s = scaledRgb()
            return floatArrayOf(
                s[0], 0f, 0f,
                0f, s[1], 0f,
                0f, 0f, s[2]
            )
        }
        val dimFactor = 1f - effectiveDim
        val rowR = rowScale(dimFactor, gammaR)
        val rowG = rowScale(dimFactor, gammaG)
        val rowB = rowScale(dimFactor, gammaB)
        return floatArrayOf(
            matrixRr.matrixCoeff(default = 1f) * rowR,
            matrixRg.matrixCoeff(default = 0f) * rowR,
            matrixRb.matrixCoeff(default = 0f) * rowR,
            matrixGr.matrixCoeff(default = 0f) * rowG,
            matrixGg.matrixCoeff(default = 1f) * rowG,
            matrixGb.matrixCoeff(default = 0f) * rowG,
            matrixBr.matrixCoeff(default = 0f) * rowB,
            matrixBg.matrixCoeff(default = 0f) * rowB,
            matrixBb.matrixCoeff(default = 1f) * rowB
        )
    }

    /**
     * 4x4 column-major matrix for SurfaceFlinger. Column `j` holds what input
     * channel `j` contributes to each output, and the fourth column is the
     * per-channel offset, which is why the bias sits in slots 12 to 14.
     *
     * The black and white points are applied last (#34): every output is
     * `(v - black) * gain` with `gain = 1 / (white - black)`, so all nine
     * coefficients are scaled by the gain and the offset becomes
     * `(bias - black) * gain`. At the defaults the stage is skipped rather than
     * multiplied by one, so the floats sent are the ones sent before it existed.
     */
    fun toSurfaceFlinger16(): FloatArray {
        val m = surfaceRgbMatrix()
        val offset = surfaceOffset()
        levelsOrNull()?.let { (black, gain) ->
            for (i in m.indices) m[i] *= gain
            for (i in offset.indices) offset[i] = (offset[i] - black) * gain
        }
        return floatArrayOf(
            m[0], m[3], m[6], 0f,
            m[1], m[4], m[7], 0f,
            m[2], m[5], m[8], 0f,
            offset[0],
            offset[1],
            offset[2],
            1f
        )
    }

    /**
     * The offset column of the compositor matrix, before the levels stage:
     * contrast's offset, plus a colour matrix's own offset scaled by the same
     * dim and gamma factor as the row it belongs to, so dimming darkens what
     * Smart Dark adds as much as the rest of the picture.
     */
    fun surfaceOffset(): FloatArray {
        val offset = floatArrayOf(
            biasR.finiteIn(-1f, 1f, default = 0f),
            biasG.finiteIn(-1f, 1f, default = 0f),
            biasB.finiteIn(-1f, 1f, default = 0f)
        )
        if (!hasMatrixOffset) return offset
        val dimFactor = 1f - effectiveDim
        offset[0] += matrixOffsetR.matrixCoeff(default = 0f) * rowScale(dimFactor, gammaR)
        offset[1] += matrixOffsetG.matrixCoeff(default = 0f) * rowScale(dimFactor, gammaG)
        offset[2] += matrixOffsetB.matrixCoeff(default = 0f) * rowScale(dimFactor, gammaB)
        return offset
    }

    /**
     * [rgb], a colour as the stages before levels left it, through the black
     * and white points and clamped to what a panel can show. For readouts that
     * describe a transformed colour rather than send the matrix. Returns [rgb]
     * itself at the defaults.
     */
    fun applyLevels(rgb: FloatArray): FloatArray {
        val (black, gain) = levelsOrNull() ?: return rgb
        return FloatArray(rgb.size) { i -> ((rgb[i] - black) * gain).coerceIn(0f, 1f) }
    }

    /** The black point and the gain of the levels stage, or null when there is no stage. */
    private fun levelsOrNull(): Pair<Float, Float>? {
        val (black, white) = safeLevels(blackPoint, whitePoint)
        if (black == 0f && white == 1f) return null
        return black to 1f / (white - black)
    }

    /** ARGB color for the rootless overlay fallback. */
    fun toOverlayArgb(): Int {
        val s = scalarRgb()
        val deficitR = (1f - s[0].coerceIn(0f, 1f)).coerceIn(0f, 1f)
        val deficitG = (1f - s[1].coerceIn(0f, 1f)).coerceIn(0f, 1f)
        val deficitB = (1f - s[2].coerceIn(0f, 1f)).coerceIn(0f, 1f)
        val overlayAlpha = maxOf(deficitR, deficitG, deficitB).coerceIn(0f, MAX_OVERLAY_ALPHA)
        if (overlayAlpha <= 0f) return 0
        val a = (overlayAlpha * 255f).toInt().coerceIn(0, 204)
        val rr = overlayChannel(deficitR, overlayAlpha)
        val gg = overlayChannel(deficitG, overlayAlpha)
        val bb = overlayChannel(deficitB, overlayAlpha)
        return (a shl 24) or (rr shl 16) or (gg shl 8) or bb
    }

    /**
     * Linearly interpolate every field of this matrix toward [target] by
     * factor `t` (clamped to 0..1). At `t = 0` returns `this`; at `t = 1`
     * returns [target]. Each field is interpolated independently — there's
     * no perceptual color-space conversion. This is the right primitive for
     * smooth schedule transitions (roadmap C23/C24): the visual result is
     * a steady glide, and the user sees consecutive intermediate matrices
     * apply over time.
     */
    fun lerp(target: LumenMatrix, t: Float): LumenMatrix {
        val u = t.coerceIn(0f, 1f)
        if (u <= 0f) return this
        if (u >= 1f) return target
        val useMatrix = hasColorMatrix || target.hasColorMatrix
        val fromMatrix = matrixFieldsOrDiagonal()
        val toMatrix = target.matrixFieldsOrDiagonal()
        return LumenMatrix(
            r = lerpF(r, target.r, u),
            g = lerpF(g, target.g, u),
            b = lerpF(b, target.b, u),
            biasR = lerpF(biasR, target.biasR, u),
            biasG = lerpF(biasG, target.biasG, u),
            biasB = lerpF(biasB, target.biasB, u),
            dim = lerpF(dim, target.dim, u),
            gammaR = lerpF(gammaR, target.gammaR, u),
            gammaG = lerpF(gammaG, target.gammaG, u),
            gammaB = lerpF(gammaB, target.gammaB, u),
            amoledClamp = if (u < 0.5f) amoledClamp else target.amoledClamp,
            // A correction mode is a discrete selection, so it switches at the
            // midpoint the way amoledClamp does rather than being averaged into
            // a mode that is neither end of the ramp.
            daltonizer = if (u < 0.5f) daltonizer else target.daltonizer,
            hasColorMatrix = useMatrix,
            matrixRr = lerpF(fromMatrix[0], toMatrix[0], u),
            matrixRg = lerpF(fromMatrix[1], toMatrix[1], u),
            matrixRb = lerpF(fromMatrix[2], toMatrix[2], u),
            matrixGr = lerpF(fromMatrix[3], toMatrix[3], u),
            matrixGg = lerpF(fromMatrix[4], toMatrix[4], u),
            matrixGb = lerpF(fromMatrix[5], toMatrix[5], u),
            matrixBr = lerpF(fromMatrix[6], toMatrix[6], u),
            matrixBg = lerpF(fromMatrix[7], toMatrix[7], u),
            matrixBb = lerpF(fromMatrix[8], toMatrix[8], u),
            matrixOffsetR = lerpF(matrixOffsetOrZero(0), target.matrixOffsetOrZero(0), u),
            matrixOffsetG = lerpF(matrixOffsetOrZero(1), target.matrixOffsetOrZero(1), u),
            matrixOffsetB = lerpF(matrixOffsetOrZero(2), target.matrixOffsetOrZero(2), u),
            desaturation = lerpF(desaturation, target.desaturation, u),
            blackPoint = lerpF(blackPoint, target.blackPoint, u),
            whitePoint = lerpF(whitePoint, target.whitePoint, u)
        )
    }

    /** Scale preset strength from identity to this matrix. */
    fun withIntensity(strength: Float): LumenMatrix {
        val u = strength.coerceIn(0f, 1f)
        val scalar = copy(
            // A correction mode has no partial setting, so it is either
            // selected or not, and it switches at the midpoint the way lerp
            // switches discrete fields. Keeping it selected at any strength
            // above zero made the Intensity slider dead on the drivers that
            // render these presets through the mode: the screen did not move
            // between 100 percent and 1 percent, then snapped off at zero.
            daltonizer = if (u < 0.5f) Daltonizer.NONE else daltonizer,
            r = 1f + (r - 1f) * u,
            g = 1f + (g - 1f) * u,
            b = 1f + (b - 1f) * u,
            dim = dim * u,
            biasR = biasR * u,
            biasG = biasG * u,
            biasB = biasB * u,
            gammaR = 1f + (gammaR - 1f) * u,
            gammaG = 1f + (gammaG - 1f) * u,
            gammaB = 1f + (gammaB - 1f) * u,
            desaturation = desaturation * u
        )
        if (!hasColorMatrix) return scalar
        return scalar.copy(
            matrixRr = lerpF(1f, matrixRr, u),
            matrixRg = lerpF(0f, matrixRg, u),
            matrixRb = lerpF(0f, matrixRb, u),
            matrixGr = lerpF(0f, matrixGr, u),
            matrixGg = lerpF(1f, matrixGg, u),
            matrixGb = lerpF(0f, matrixGb, u),
            matrixBr = lerpF(0f, matrixBr, u),
            matrixBg = lerpF(0f, matrixBg, u),
            matrixBb = lerpF(1f, matrixBb, u),
            matrixOffsetR = matrixOffsetR * u,
            matrixOffsetG = matrixOffsetG * u,
            matrixOffsetB = matrixOffsetB * u
        )
    }

    private fun rowScale(dimFactor: Float, gamma: Float): Float {
        val scaled = Math.pow(
            dimFactor.coerceIn(0f, 1f).toDouble(),
            1.0 / gamma.finiteIn(0.05f, 5f, default = 1f)
        ).toFloat()
        return if (amoledClamp && scaled < AMOLED_CLAMP_THRESHOLD) 0f else scaled
    }

    private fun matrixFieldsOrDiagonal(): FloatArray =
        if (hasColorMatrix) {
            floatArrayOf(
                matrixRr, matrixRg, matrixRb,
                matrixGr, matrixGg, matrixGb,
                matrixBr, matrixBg, matrixBb
            )
        } else {
            floatArrayOf(
                r, 0f, 0f,
                0f, g, 0f,
                0f, 0f, b
            )
        }

    /** The matrix offset for [channel], or 0 when there is no colour matrix to carry it. */
    private fun matrixOffsetOrZero(channel: Int): Float = when {
        !hasColorMatrix -> 0f
        channel == 0 -> matrixOffsetR
        channel == 1 -> matrixOffsetG
        else -> matrixOffsetB
    }

    private fun lerpF(a: Float, b: Float, u: Float): Float = a + (b - a) * u

    private fun Float.finiteIn(min: Float, max: Float, default: Float): Float =
        if (isFinite()) coerceIn(min, max) else default

    private fun Float.matrixCoeff(default: Float): Float =
        finiteIn(MATRIX_COEFF_MIN, MATRIX_COEFF_MAX, default = default)

    private fun overlayChannel(deficit: Float, alpha: Float): Int =
        ((1f - (deficit / alpha)).coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)

    companion object {
        val IDENTITY = LumenMatrix()

        /**
         * Channel scalar below this value snaps to 0 when `amoledClamp` is
         * set. 0.02 is below the noise floor of typical 8-bit panels (which
         * map roughly 1/255 = 0.004 per LSB), so the clamp only affects
         * values the panel would otherwise display as very dim — exactly the
         * range where OLED true-black savings are useful.
         */
        const val AMOLED_CLAMP_THRESHOLD: Float = 0.02f

        private const val MATRIX_COEFF_MIN: Float = -4f
        private const val MATRIX_COEFF_MAX: Float = 4f
        private const val MAX_OVERLAY_ALPHA: Float = 0.80f
    }
}
