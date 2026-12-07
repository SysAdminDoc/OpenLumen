package com.openlumen.engine

import com.google.common.truth.Truth.assertThat
import com.openlumen.engine.engines.KcalEngine
import com.openlumen.engine.engines.OverlayEngine
import com.openlumen.engine.engines.SecureSettingsEngine
import com.openlumen.engine.engines.SurfaceFlingerEngine
import org.junit.Test

/**
 * #34. Black and white points: every output channel becomes
 * `(v - black) / (white - black)`, after everything else the filter does. The
 * expected values are that formula worked by hand, and the pixels are pushed
 * through the column-major 4x4 the compositor receives, so a wrong slot or a
 * transposed offset shows up as a wrong colour.
 */
class LevelsTest {

    private val eps = 1e-4f

    /** One pixel through the 4x4: column j is input j, column 3 is the offset. */
    private fun FloatArray.render(r: Float, g: Float, b: Float): List<Float> =
        (0 until 3).map { row -> this[row] * r + this[4 + row] * g + this[8 + row] * b + this[12 + row] }

    private fun gray(v: Float): List<Float> = listOf(v, v, v)

    private fun assertClose(actual: List<Float>, expected: List<Float>) {
        assertThat(actual.size).isEqualTo(expected.size)
        actual.zip(expected).forEach { (a, e) -> assertThat(a).isWithin(eps).of(e) }
    }

    @Test fun `the black point shows as black and the white point as white`() {
        val sf = LumenMatrix.IDENTITY.withLevels(0.2f, 0.8f).toSurfaceFlinger16()

        assertClose(sf.render(0.2f, 0.2f, 0.2f), gray(0f))
        assertClose(sf.render(0.8f, 0.8f, 0.8f), gray(1f))
        // Halfway between them is halfway up the screen.
        assertClose(sf.render(0.5f, 0.5f, 0.5f), gray(0.5f))
    }

    @Test fun `a white point of 2 percent shows 1 percent gray at half brightness`() {
        val sf = LumenMatrix.IDENTITY.withLevels(0f, 0.02f).toSurfaceFlinger16()

        assertClose(sf.render(0.01f, 0.01f, 0.01f), gray(0.5f))
        assertClose(sf.render(0.02f, 0.02f, 0.02f), gray(1f))
        // A gain of 50 on each channel and no offset, since black stays put.
        assertThat(sf[0]).isWithin(eps).of(50f)
        assertThat(sf[5]).isWithin(eps).of(50f)
        assertThat(sf[10]).isWithin(eps).of(50f)
        assertClose(listOf(sf[12], sf[13], sf[14]), gray(0f))
    }

    @Test fun `levels keep each channel's colour`() {
        // The stage is per channel, so a tint is stretched rather than mixed:
        // Night's blue of 0.55 under a white point of 0.55 reaches full blue.
        val sf = Presets.NIGHT.withLevels(0f, 0.55f).toSurfaceFlinger16()

        assertClose(sf.render(1f, 1f, 1f), listOf(1f / 0.55f, 0.78f / 0.55f, 1f))
        assertClose(sf.render(1f, 0f, 0f), listOf(1f / 0.55f, 0f, 0f))
    }

    @Test fun `the defaults leave the compositor matrix bit for bit as it was`() {
        val expectedNight = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 0.78f, 0f, 0f,
            0f, 0f, 0.55f, 0f,
            0f, 0f, 0f, 1f
        )
        val night = Presets.NIGHT.copy(blackPoint = 0f, whitePoint = 1f)

        assertThat(night.toSurfaceFlinger16().map { it.toRawBits() })
            .isEqualTo(expectedNight.map { it.toRawBits() })
        assertThat(Presets.NIGHT.withLevels(0f, 1f)).isSameInstanceAs(Presets.NIGHT)
        assertThat(night.hasLevels).isFalse()

        // Every preset, against the formula the compositor matrix used before
        // levels existed: the transposed 3x3 and the clamped bias. Smart Dark
        // came later with an offset of its own, which SmartDarkPresetTest
        // covers.
        for (entry in Presets.ALL.filter { !it.matrix.hasMatrixOffset }) {
            val m = entry.matrix
            val r = m.surfaceRgbMatrix()
            val before = floatArrayOf(
                r[0], r[3], r[6], 0f,
                r[1], r[4], r[7], 0f,
                r[2], r[5], r[8], 0f,
                m.biasR.coerceIn(-1f, 1f), m.biasG.coerceIn(-1f, 1f), m.biasB.coerceIn(-1f, 1f), 1f
            )
            assertThat(m.withLevels(0f, 1f).toSurfaceFlinger16().map { it.toRawBits() })
                .isEqualTo(before.map { it.toRawBits() })
        }
    }

    @Test fun `levels act on the picture contrast already shaped`() {
        // Contrast 2 maps v to 2v - 0.5. A white point of 0.5 then doubles
        // what is left: 0.3 goes to 0.1 and then 0.2, and 0.5 to 0.5 and then
        // 1. The other order would take 0.3 to 0.6 and then 0.7.
        val base = LumenMatrix(hasColorMatrix = true)
        val after = base.withContrast(2f).withLevels(0f, 0.5f).toSurfaceFlinger16()

        assertClose(after.render(0.3f, 0.3f, 0.3f), gray(0.2f))
        assertClose(after.render(0.5f, 0.5f, 0.5f), gray(1f))

        // The stage sits in the matrix, so it is last whichever way round the
        // two were set.
        val levelsFirst = base.withLevels(0f, 0.5f).withContrast(2f).toSurfaceFlinger16()
        assertClose(levelsFirst.toList(), after.toList())
    }

    @Test fun `the compositor command carries the offset`() {
        // Black 0.1 and white 0.6: a gain of 2 and an offset of -0.2.
        val command = SurfaceFlingerEngine.buildServiceCallCommand(
            1015,
            LumenMatrix.IDENTITY.withLevels(0.1f, 0.6f)
        )
        val floats = command.split(" i32 ").drop(2).map { Float.fromBits(it.toInt()) }

        assertThat(floats).hasSize(16)
        assertThat(floats[0]).isWithin(eps).of(2f)
        assertThat(floats[5]).isWithin(eps).of(2f)
        assertThat(floats[10]).isWithin(eps).of(2f)
        assertClose(listOf(floats[12], floats[13], floats[14]), gray(-0.2f))
        assertThat(floats[15]).isEqualTo(1f)
        // Nothing leaks into the cross terms or the fourth row.
        for (i in listOf(1, 2, 3, 4, 6, 7, 8, 9, 11)) assertThat(floats[i]).isEqualTo(0f)
    }

    @Test fun `only the compositor can show levels`() {
        val black = LumenMatrix.IDENTITY.withLevels(0.05f, 1f)
        val white = LumenMatrix.IDENTITY.withLevels(0f, 0.5f)

        for (levels in listOf(black, white)) {
            assertThat(levels.requiredCapabilities()).containsExactly(EngineCapability.OFFSET)
            assertThat(levels.unsupportedBy(SurfaceFlingerEngine().capabilities)).isEmpty()
            assertThat(levels.unsupportedBy(KcalEngine().capabilities))
                .containsExactly(EngineCapability.OFFSET)
            assertThat(levels.unsupportedBy(OverlayEngine().capabilities))
                .containsExactly(EngineCapability.OFFSET)
            assertThat(levels.unsupportedBy(SecureSettingsEngine().capabilities))
                .containsExactly(EngineCapability.OFFSET)
        }
        assertThat(LumenMatrix.IDENTITY.withLevels(0f, 1f).requiredCapabilities()).isEmpty()
    }

    @Test fun `the drivers that cannot show levels leave them out`() {
        // They get the tint they always got, not a guess at the stretch.
        val withLevels = Presets.NIGHT.withLevels(0.1f, 0.5f)

        assertThat(withLevels.toOverlayArgb()).isEqualTo(Presets.NIGHT.toOverlayArgb())
        assertThat(withLevels.scalarRgb().toList()).isEqualTo(Presets.NIGHT.scalarRgb().toList())
    }

    @Test fun `out of range pairs land on the nearest safe pair`() {
        assertThat(safeLevels(Float.NaN, Float.NaN)).isEqualTo(0f to 1f)
        assertThat(safeLevels(-0.2f, 1f)).isEqualTo(0f to 1f)
        assertThat(safeLevels(0.9f, 1f)).isEqualTo(0.5f to 1f)
        assertThat(safeLevels(0f, 4f)).isEqualTo(0f to 1f)
        assertThat(safeLevels(0f, Float.POSITIVE_INFINITY)).isEqualTo(0f to 1f)
        assertThat(safeLevels(0f, -1f).second).isWithin(eps).of(0.01f)

        // An inverted pair keeps the black point and lifts the white point
        // just clear of it, so the gain never passes 100.
        val (black, white) = safeLevels(0.3f, 0.1f)
        assertThat(black).isEqualTo(0.3f)
        assertThat(white).isWithin(eps).of(0.31f)
        assertThat(1f / (white - black)).isAtMost(100f + 0.01f)
    }

    @Test fun `a pair stored out of range renders as the safe pair`() {
        val raw = LumenMatrix(blackPoint = 0.9f, whitePoint = 0.2f).toSurfaceFlinger16()
        val safe = LumenMatrix(blackPoint = 0.5f, whitePoint = 0.51f).toSurfaceFlinger16()

        assertClose(raw.toList(), safe.toList())
        assertThat(LumenMatrix(blackPoint = Float.NaN, whitePoint = Float.NaN).hasLevels).isFalse()
    }

    @Test fun `a transition moves the points along with the rest`() {
        val from = LumenMatrix.IDENTITY
        val to = LumenMatrix.IDENTITY.withLevels(0.2f, 0.6f)
        val mid = from.lerp(to, 0.5f)

        assertThat(mid.blackPoint).isWithin(eps).of(0.1f)
        assertThat(mid.whitePoint).isWithin(eps).of(0.8f)
    }
}
