package com.openlumen.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * #34. The white point slider is squared so the low end, where a white point
 * of 2 percent lives, is wide enough to land on with a thumb. These pin the
 * scale to what the issue asked for rather than to a formula.
 */
class LevelsSliderScaleTest {

    @Test fun `the ends of the track are 1 percent and 100 percent`() {
        assertThat(whitePointAt(0f)).isEqualTo(0.01f)
        assertThat(whitePointAt(1f)).isEqualTo(1f)
        // Out of range positions stay on the track.
        assertThat(whitePointAt(-1f)).isEqualTo(0.01f)
        assertThat(whitePointAt(2f)).isEqualTo(1f)
    }

    @Test fun `2 percent has a stretch of track wide enough to stop on`() {
        // A straight 1 to 100 scale gives each percent about 1 percent of the
        // track. Count the positions, a thousandth of the track apart, that
        // land on exactly 0.02.
        val hits = (0..1000).count { whitePointAt(it / 1000f) == 0.02f }

        assertThat(hits).isAtLeast(40)
    }

    @Test fun `every whole percent survives the trip through the thumb position`() {
        for (percent in 1..100) {
            val value = percent / 100f
            assertThat(whitePointAt(whitePointPosition(value))).isEqualTo(value)
        }
    }

    @Test fun `the scale never runs backwards`() {
        var last = 0f
        for (step in 0..1000) {
            val value = whitePointAt(step / 1000f)
            assertThat(value).isAtLeast(last)
            last = value
        }
    }

    @Test fun `snapping lands on the same float as the written percent`() {
        assertThat(snapLevel(0.0249f)).isEqualTo(0.02f)
        assertThat(snapLevel(0.015f + 0.0001f)).isEqualTo(0.02f)
        assertThat(snapLevel(0.1f + LEVELS_STEP)).isEqualTo(0.11f)
        assertThat(snapLevel(0.5f)).isEqualTo(0.5f)
    }
}
