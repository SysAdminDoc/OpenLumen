package com.openlumen.engine

import com.google.common.truth.Truth.assertThat
import com.openlumen.engine.engines.SurfaceFlingerEngine
import org.junit.Test

/**
 * #34. Smart Dark flips brightness and keeps colour: each channel becomes
 * `v + 1 - 2L`, with `L` the Rec. 709 luma of the source pixel. The pixels go
 * through the column-major 4x4 the compositor receives and are clamped the way
 * the panel clamps them, so a wrong slot or a lost offset shows as a wrong
 * colour.
 */
class SmartDarkPresetTest {

    private val eps = 1e-4f

    private val smartDark = Presets.byKey("smart_dark")!!.matrix

    /** One pixel through the 4x4, clamped to what a panel can show. */
    private fun LumenMatrix.show(r: Float, g: Float, b: Float): List<Float> {
        val m = toSurfaceFlinger16()
        return (0 until 3).map { row ->
            (m[row] * r + m[4 + row] * g + m[8 + row] * b + m[12 + row]).coerceIn(0f, 1f)
        }
    }

    private fun gray(v: Float): List<Float> = listOf(v, v, v)

    private fun assertClose(actual: List<Float>, expected: List<Float>) {
        assertThat(actual.size).isEqualTo(expected.size)
        actual.zip(expected).forEach { (a, e) -> assertThat(a).isWithin(eps).of(e) }
    }

    @Test fun `white turns black and black turns white`() {
        assertClose(smartDark.show(1f, 1f, 1f), gray(0f))
        assertClose(smartDark.show(0f, 0f, 0f), gray(1f))
    }

    @Test fun `mid gray stays where it is`() {
        assertClose(smartDark.show(0.5f, 0.5f, 0.5f), gray(0.5f))
        // A light page gray goes as dark as it was light.
        assertClose(smartDark.show(0.9f, 0.9f, 0.9f), gray(0.1f))
    }

    @Test fun `red stays red`() {
        // L of pure red is 0.2126, so each channel gains 1 - 0.4252: red stays
        // full and green and blue rise to 0.5748. A lighter red, still red.
        val red = smartDark.show(1f, 0f, 0f)

        assertClose(red, listOf(1f, 1f - 2f * LUMA_R, 1f - 2f * LUMA_R))
        assertThat(red[0]).isGreaterThan(red[1])
        assertThat(red[1]).isWithin(eps).of(red[2])
    }

    @Test fun `a colour keeps the gaps between its channels`() {
        // Only the gray part moves, so the differences that make the hue stay.
        val pixel = floatArrayOf(0.6f, 0.3f, 0.2f)
        val shown = smartDark.show(pixel[0], pixel[1], pixel[2])

        assertThat(shown[0] - shown[1]).isWithin(eps).of(pixel[0] - pixel[1])
        assertThat(shown[1] - shown[2]).isWithin(eps).of(pixel[1] - pixel[2])
    }

    @Test fun `the offset rides in the compositor's offset slots`() {
        val m = smartDark.toSurfaceFlinger16()

        assertThat(listOf(m[12], m[13], m[14])).containsExactly(1f, 1f, 1f).inOrder()
        assertThat(m[15]).isEqualTo(1f)
        assertThat(smartDark.hasMatrixOffset).isTrue()

        // And the root shell command carries them as the last column.
        val words = SurfaceFlingerEngine.buildServiceCallCommand(1015, smartDark)
            .split(" i32 ").drop(2).map { Float.fromBits(it.trim().toInt()) }
        assertThat(words).hasSize(16)
        assertThat(words.subList(12, 16)).containsExactly(1f, 1f, 1f, 1f).inOrder()
    }

    @Test fun `contrast keeps mid gray fixed`() {
        val contrasted = smartDark.withContrast(1.5f)

        assertClose(contrasted.show(0.5f, 0.5f, 0.5f), gray(0.5f))
        // 0.4 is 0.6 after the flip, and contrast 1.5 pushes that to 0.65.
        assertClose(contrasted.show(0.4f, 0.4f, 0.4f), gray(0.65f))
    }

    @Test fun `dim darkens what the preset brightened too`() {
        // Dim scales the offset with its row, so black-turned-white comes down
        // with everything else and white stays black.
        val dimmed = smartDark.copy(dim = 0.5f)

        assertClose(dimmed.show(0f, 0f, 0f), gray(0.5f))
        assertClose(dimmed.show(1f, 1f, 1f), gray(0f))
        assertClose(dimmed.show(0.5f, 0.5f, 0.5f), gray(0.25f))
    }

    @Test fun `the scalar drivers keep only the dim`() {
        // The overlay, KCAL and Night Light read the channel scales, which stay
        // at 1, so the colour is untouched there and dim still works.
        assertThat(smartDark.scalarRgb().toList()).containsExactly(1f, 1f, 1f).inOrder()
        assertClose(smartDark.copy(dim = 0.4f).scalarRgb().toList(), gray(0.6f))
    }

    @Test fun `grayscale on top gives an inverted gray`() {
        val grayed = smartDark.withGrayscale(1f)

        assertClose(grayed.show(1f, 0f, 0f), gray(1f - LUMA_R))
        assertClose(grayed.show(1f, 1f, 1f), gray(0f))
        assertClose(grayed.show(0f, 0f, 0f), gray(1f))
    }

    @Test fun `zero intensity is the identity`() {
        val off = smartDark.withIntensity(0f)

        assertThat(off.hasMatrixOffset).isFalse()
        assertThat(off.requiredCapabilities()).isEmpty()
        assertClose(off.show(0.3f, 0.6f, 0.9f), listOf(0.3f, 0.6f, 0.9f))
        // At full intensity the preset is untouched.
        assertClose(smartDark.withIntensity(1f).show(1f, 1f, 1f), gray(0f))
    }

    @Test fun `a ramp from a warm preset brings the offset in gradually`() {
        val half = Presets.NIGHT.lerp(smartDark, 0.5f)

        assertThat(half.matrixOffsetR).isWithin(eps).of(0.5f)
        assertThat(half.matrixOffsetB).isWithin(eps).of(0.5f)
        // A preset with no colour matrix never contributes an offset, even
        // when one is set on it by mistake.
        val stray = LumenMatrix(matrixOffsetR = 1f)
        assertThat(stray.hasMatrixOffset).isFalse()
        assertThat(stray.toSurfaceFlinger16()[12]).isEqualTo(0f)
    }

    @Test fun `levels apply after the flip`() {
        // White point 0.5: Smart Dark's mid gray 0.5 becomes full white, and
        // the black page stays black.
        val leveled = smartDark.withLevels(0f, 0.5f)

        assertClose(leveled.show(0.5f, 0.5f, 0.5f), gray(1f))
        assertClose(leveled.show(1f, 1f, 1f), gray(0f))
        assertClose(leveled.show(0.75f, 0.75f, 0.75f), gray(0.5f))
    }
}
