package com.openlumen.diagnostics

import com.google.common.truth.Truth.assertThat
import com.openlumen.engine.Presets
import com.openlumen.prefs.MatrixDto
import com.openlumen.prefs.Preferences
import org.junit.Test

class MatrixPreviewTest {

    @Test fun `perceived luminance reduction is zero for identity custom matrix`() {
        val prefs = Preferences(
            activePresetKey = "custom",
            customMatrix = MatrixDto(),
            presetIntensity = 1f,
            dim = 0f,
            contrast = 1f
        )

        val reduction = MatrixPreview.perceivedLuminanceReduction(prefs)

        assertThat(reduction).isWithin(0.0001f).of(0f)
    }

    @Test fun `smart dark counts its offset the way the compositor does`() {
        // #34. White goes black on screen, so the whole of white's brightness
        // is taken away. Without the offset the preview would read the bare
        // coefficients and land on the same number for the wrong reason, so
        // the low contrast case checks it: white comes out at 0.25 there, and
        // at 0 with the offset missing.
        val prefs = Preferences(activePresetKey = "smart_dark", presetIntensity = 1f, contrast = 1f)

        assertThat(MatrixPreview.perceivedLuminanceReduction(prefs)).isWithin(0.0001f).of(1f)
        assertThat(
            MatrixPreview.perceivedLuminanceReduction(prefs.copy(contrast = 0.5f))
        ).isWithin(0.0001f).of(0.75f)
    }

    @Test fun `smart dark's swatch shows what white turns into, which is black`() {
        // #34. Smart Dark keeps its scalars at white for the drivers that
        // can't multiply, and the swatch drew those, so the Presets list
        // showed it as a white square.
        val smart = Presets.byKey("smart_dark")!!.matrix
        assertThat(listOf(smart.r, smart.g, smart.b)).containsExactly(1f, 1f, 1f)

        MatrixPreview.swatchRgb(smart).forEach { assertThat(it).isWithin(0.0001f).of(0f) }

        // A tint's swatch is still its own scalars.
        val amber = Presets.byKey("amber")!!.matrix
        assertThat(MatrixPreview.swatchRgb(amber).toList())
            .containsExactly(amber.r, amber.g, amber.b).inOrder()
    }

    @Test fun `Home leaves the white readouts out for smart dark`() {
        // White turns black under Smart Dark while blue stays blue, so "100%
        // less blue" would describe a preset that keeps every color.
        assertThat(MatrixPreview.readoutsApply(Preferences(activePresetKey = "smart_dark"))).isFalse()
        assertThat(MatrixPreview.readoutsApply(Preferences(activePresetKey = "night"))).isTrue()
        // The black point adds an offset too, but white still reads as white.
        assertThat(
            MatrixPreview.readoutsApply(Preferences(activePresetKey = "night", blackPoint = 0.05f))
        ).isTrue()
        // At zero intensity Smart Dark is no filter at all, and the lines read 0%.
        assertThat(
            MatrixPreview.readoutsApply(Preferences(activePresetKey = "smart_dark", presetIntensity = 0f))
        ).isTrue()
    }

    @Test fun `perceived luminance reduction follows dim factor`() {
        val prefs = Preferences(
            activePresetKey = "custom",
            customMatrix = MatrixDto(),
            presetIntensity = 1f,
            dim = 0.5f,
            contrast = 1f
        )

        val reduction = MatrixPreview.perceivedLuminanceReduction(prefs)

        assertThat(reduction).isWithin(0.0001f).of(0.5f)
    }

    @Test fun `perceived luminance reduction uses sRGB channel weights`() {
        val prefs = Preferences(
            activePresetKey = "custom",
            customMatrix = MatrixDto(r = 1f, g = 0.5f, b = 0f),
            presetIntensity = 1f,
            dim = 0f,
            contrast = 1f
        )

        val reduction = MatrixPreview.perceivedLuminanceReduction(prefs)

        assertThat(reduction).isWithin(0.0001f).of(0.4298f)
    }

    @Test fun `contrast metrics use the same white endpoint as scalar projection`() {
        val prefs = Preferences(
            activePresetKey = "custom",
            customMatrix = MatrixDto(),
            presetIntensity = 1f,
            dim = 0f,
            contrast = Preferences.CONTRAST_MIN
        )

        val matrix = MatrixPreview.matrixFor(prefs)

        assertThat(matrix.scalarRgb()[0]).isWithin(0.0001f).of(0.75f)
        assertThat(MatrixPreview.blueSuppression(prefs)).isWithin(0.0001f).of(0.25f)
        assertThat(MatrixPreview.perceivedLuminanceReduction(prefs))
            .isWithin(0.0001f)
            .of(0.25f)
    }

    @Test fun `preset intensity applies to CVD matrix coefficients`() {
        val prefs = Preferences(
            activePresetKey = "protan",
            presetIntensity = 0.5f,
            dim = 0f,
            contrast = 1f
        )

        val matrix = MatrixPreview.matrixFor(prefs)

        assertThat(matrix.hasColorMatrix).isTrue()
        assertThat(matrix.matrixRr).isWithin(0.0001f).of(0.55619f)
        assertThat(matrix.matrixRg).isWithin(0.0001f).of(0.44381f)
        assertThat(matrix.matrixGg).isWithin(0.0001f).of(0.94381f)
    }

    @Test fun `deep preset keeps its built in dim when global dim is zero`() {
        val prefs = Preferences(
            activePresetKey = "deep",
            presetIntensity = 1f,
            dim = 0f
        )

        assertThat(MatrixPreview.matrixFor(prefs).dim)
            .isWithin(0.0001f)
            .of(0.30f)
    }

    @Test fun `pwm preset composes built in and global dim`() {
        val prefs = Preferences(
            activePresetKey = "pwm",
            presetIntensity = 1f,
            dim = 0.5f
        )

        // 1 - (1 - 0.20) * (1 - 0.50) = 0.60.
        assertThat(MatrixPreview.matrixFor(prefs).dim)
            .isWithin(0.0001f)
            .of(0.60f)
    }

    @Test fun `preset intensity scales preset dim before global dim`() {
        val prefs = Preferences(
            activePresetKey = "deep",
            presetIntensity = 0.5f,
            dim = 0f
        )

        assertThat(MatrixPreview.matrixFor(prefs).dim)
            .isWithin(0.0001f)
            .of(0.15f)
    }

    @Test fun `perceived luminance reduction treats CVD white point as white`() {
        val prefs = Preferences(
            activePresetKey = "deutan",
            presetIntensity = 1f,
            dim = 0f,
            contrast = 1f
        )

        val reduction = MatrixPreview.perceivedLuminanceReduction(prefs)

        assertThat(reduction).isWithin(0.0001f).of(0f)
    }

    @Test fun `off preset remains identity even with aggressive controls`() {
        val prefs = Preferences(
            activePresetKey = Preferences.OFF_PRESET_KEY,
            customMatrix = MatrixDto(gammaR = 0.5f, gammaG = 0.5f, gammaB = 0.5f),
            presetIntensity = 1f,
            dim = 0.75f,
            contrast = Preferences.CONTRAST_MIN
        )

        val matrix = MatrixPreview.matrixFor(prefs)

        assertThat(matrix).isEqualTo(com.openlumen.engine.LumenMatrix.IDENTITY)
        assertThat(MatrixPreview.blueSuppression(prefs)).isWithin(0.0001f).of(0f)
        assertThat(MatrixPreview.perceivedLuminanceReduction(prefs)).isWithin(0.0001f).of(0f)
    }

    @Test fun `the readouts see the black and white points the screen gets`() {
        // #34. Night's white is (1, 0.78, 0.55). A white point of 0.78 lifts
        // the blue to 0.55 / 0.78, and a black point of 0.1 under a white
        // point of 1 takes it to (0.55 - 0.1) / 0.9 = 0.5.
        val lifted = Preferences(activePresetKey = "night", whitePoint = 0.78f)
        val lowered = Preferences(activePresetKey = "night", blackPoint = 0.1f)

        assertThat(MatrixPreview.blueSuppression(lifted)).isWithin(0.0001f).of(1f - 0.55f / 0.78f)
        assertThat(MatrixPreview.blueSuppression(lowered)).isWithin(0.0001f).of(0.5f)
        assertThat(MatrixPreview.blueSuppression(Preferences(activePresetKey = "night")))
            .isWithin(0.0001f).of(0.45f)
    }
}
