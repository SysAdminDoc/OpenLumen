package com.openlumen.prefs

import com.google.common.truth.Truth.assertThat
import com.openlumen.engine.Daltonizer
import com.openlumen.engine.Kelvin
import org.junit.Test

class DayMatrixTest {

    private fun day(kelvin: Int = 4000, dim: Float = 0f) =
        Preferences(schedule = ScheduleDto(dayFilter = true, dayKelvin = kelvin, dayDim = dim))

    @Test fun `the day matrix is the chosen temperature with its own dim`() {
        val m = day(kelvin = 4000, dim = 0.2f).dayMatrix()
        val rgb = Kelvin.toRgb(4000)

        assertThat(m.r).isEqualTo(rgb.r)
        assertThat(m.g).isEqualTo(rgb.g)
        assertThat(m.b).isEqualTo(rgb.b)
        assertThat(m.dim).isEqualTo(0.2f)
    }

    @Test fun `the evening preset does not leak into the day`() {
        val p = day().copy(activePresetKey = "night", presetIntensity = 1f, dim = 0.5f)

        assertThat(p.dayMatrix().dim).isEqualTo(0f)
        assertThat(p.dayMatrix().b).isEqualTo(Kelvin.toRgb(4000).b)
    }

    @Test fun `grayscale carries into the day, contrast does not`() {
        // The Grayscale tile stays lit outside the window, so the screen has
        // to be gray there too. Contrast belongs to the evening preset.
        val p = day(kelvin = 4000).copy(grayscale = true, contrast = 1.5f)

        val m = p.dayMatrix()

        assertThat(m.daltonizer).isEqualTo(Daltonizer.MONOCHROMACY)
        assertThat(m.hasColorMatrix).isTrue()
        assertThat(m.biasR).isEqualTo(0f)
        assertThat(day(kelvin = 4000).dayMatrix().hasColorMatrix).isFalse()
    }

    @Test fun `out of range values are clamped rather than applied`() {
        assertThat(day(kelvin = 100).dayMatrix().b)
            .isEqualTo(Kelvin.toRgb(ScheduleDto.DAY_KELVIN_MIN).b)
        assertThat(day(dim = Float.NaN).dayMatrix().dim).isEqualTo(0f)
        assertThat(day(dim = 5f).dayMatrix().dim).isEqualTo(ScheduleDto.DAY_DIM_MAX)
    }

    private fun Preferences.withDayPreset(key: String?) =
        copy(schedule = schedule.copy(dayPresetKey = key))

    @Test fun `a day preset goes through the evening pipeline with the day dim`() {
        // #32. Intensity and contrast apply to the day preset the way they do
        // at night. The day card's dim takes the place of the Home tab's.
        val p = day(kelvin = 4000, dim = 0.3f)
            .copy(activePresetKey = "night", presetIntensity = 0.7f, contrast = 1.2f, dim = 0.5f)
            .withDayPreset("amber")

        assertThat(p.dayMatrix()).isEqualTo(p.copy(activePresetKey = "amber", dim = 0.3f).effectiveMatrix())
        assertThat(p.dayMatrix()).isNotEqualTo(p.withDayPreset(null).dayMatrix())
    }

    @Test fun `the custom color can be the day preset`() {
        val p = day(dim = 0.1f).withDayPreset(Preferences.CUSTOM_PRESET_KEY)

        assertThat(p.dayMatrix())
            .isEqualTo(p.copy(activePresetKey = Preferences.CUSTOM_PRESET_KEY, dim = 0.1f).effectiveMatrix())
    }

    @Test fun `a day preset that is gone or Off falls back to the color temperature`() {
        val kelvin = day(kelvin = 4000, dim = 0.2f)

        for (key in listOf("removed-preset", Preferences.OFF_PRESET_KEY)) {
            assertThat(kelvin.withDayPreset(key).dayMatrix()).isEqualTo(kelvin.dayMatrix())
        }
    }

    @Test fun `the bedtime preferences swap in the bedtime preset and nothing else`() {
        val p = Preferences(
            activePresetKey = "night",
            dim = 0.4f,
            schedule = ScheduleDto(bedtimeFilter = true, bedtimePresetKey = "red")
        )

        assertThat(p.bedtimePreferences()).isEqualTo(p.copy(activePresetKey = "red"))
        for (key in listOf(null, Preferences.OFF_PRESET_KEY, "removed-preset")) {
            assertThat(p.copy(schedule = p.schedule.copy(bedtimePresetKey = key)).bedtimePreferences()).isNull()
        }
    }
}
