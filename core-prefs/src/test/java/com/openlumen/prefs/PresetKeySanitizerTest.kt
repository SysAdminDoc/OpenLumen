package com.openlumen.prefs

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PresetKeySanitizerTest {

    private val known = setOf("night", "amber", "off")

    @Test fun `active unknown key falls back to custom`() {
        assertThat(PresetKeySanitizer.active("removed-preset", known))
            .isEqualTo(Preferences.CUSTOM_PRESET_KEY)
    }

    @Test fun `previous unknown key is discarded`() {
        assertThat(PresetKeySanitizer.previous("removed-preset", known)).isNull()
        assertThat(PresetKeySanitizer.previous("custom", known)).isNull()
    }

    @Test fun `favorites keep only current named presets`() {
        assertThat(
            PresetKeySanitizer.favorites(
                listOf("night", "removed-preset", "custom", "night", "amber", "\u0000"),
                known
            )
        ).containsExactly("night", "amber").inOrder()
    }

    @Test fun `a day or bedtime preset keeps a known preset or the custom color`() {
        assertThat(PresetKeySanitizer.schedulePhase("amber", known)).isEqualTo("amber")
        assertThat(PresetKeySanitizer.schedulePhase(Preferences.CUSTOM_PRESET_KEY, known))
            .isEqualTo(Preferences.CUSTOM_PRESET_KEY)
        assertThat(PresetKeySanitizer.schedulePhase(null, known)).isNull()
    }

    @Test fun `a day or bedtime preset drops a removed preset, Off and junk`() {
        val junk = listOf("removed-preset", Preferences.OFF_PRESET_KEY, "", "   ", "n".repeat(65), Char(0).toString())

        for (key in junk) {
            assertThat(PresetKeySanitizer.schedulePhase(key, known)).isNull()
        }
    }
}
