package com.openlumen.service

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * #19. Which display mode the refresh hold asks for. Asking for a mode at
 * another resolution would change the resolution too, so only modes the
 * same size as the current one count.
 */
class RefreshRatePickTest {

    private fun fhd(id: Int, hz: Float) = RefreshMode(id, 1080, 2340, hz)
    private fun qhd(id: Int, hz: Float) = RefreshMode(id, 1440, 3120, hz)

    @Test fun `the fastest mode at the current resolution wins`() {
        val current = fhd(1, 60f)

        val top = RefreshRateHold.pickTopMode(current, listOf(current, fhd(2, 90f), fhd(3, 120f)))

        assertThat(top).isEqualTo(fhd(3, 120f))
    }

    @Test fun `a faster mode at another resolution is ignored`() {
        val current = fhd(1, 60f)

        assertThat(RefreshRateHold.pickTopMode(current, listOf(current, fhd(2, 90f), qhd(3, 144f))))
            .isEqualTo(fhd(2, 90f))
        // Faster only at another size means nothing to hold here.
        assertThat(RefreshRateHold.pickTopMode(current, listOf(current, qhd(3, 120f)))).isNull()
    }

    @Test fun `a screen with one rate gets nothing`() {
        val current = fhd(1, 60f)

        assertThat(RefreshRateHold.pickTopMode(current, listOf(current))).isNull()
        // 59.94 and 60 are one rate reported twice.
        assertThat(RefreshRateHold.pickTopMode(current, listOf(fhd(4, 59.94f), current))).isNull()
    }

    @Test fun `a screen already at its fastest rate still gets that mode`() {
        // The hold is what keeps it there once the screen goes idle.
        val current = fhd(3, 120f)

        assertThat(RefreshRateHold.pickTopMode(current, listOf(fhd(1, 60f), current))).isEqualTo(current)
    }

    @Test fun `ties keep the current mode, then the lowest id`() {
        val twins = listOf(fhd(1, 60f), fhd(7, 120f), fhd(5, 120f))

        assertThat(RefreshRateHold.pickTopMode(fhd(1, 60f), twins)?.id).isEqualTo(5)
        assertThat(RefreshRateHold.pickTopMode(fhd(1, 60f), twins.reversed())?.id).isEqualTo(5)
        assertThat(RefreshRateHold.pickTopMode(fhd(7, 120f), twins)?.id).isEqualTo(7)
    }
}
