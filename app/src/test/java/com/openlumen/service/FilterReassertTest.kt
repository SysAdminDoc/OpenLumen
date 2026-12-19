package com.openlumen.service

import com.google.common.truth.Truth.assertThat
import com.openlumen.engine.EngineKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A LineageOS 23.2 phone on the SurfaceFlinger driver lost the filter every
 * time the screen went off and came back (issue 32). The service did apply
 * again on screen on, but with the target it had already committed, which the
 * gate drops as a duplicate, so nothing was sent. These cover what is sent now.
 */
@RunWith(RobolectricTestRunner::class)
class FilterReassertTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val clock = HeldClock()
    private var engine: EngineKind? = EngineKind.SURFACE_FLINGER
    private var passes = 0

    private val reassert = FilterReassert(
        scope = scope,
        activeEngine = { engine },
        wait = clock::wait,
        reassert = { passes++; true }
    )

    @After fun tearDown() {
        scope.cancel()
    }

    @Test fun `screen on sends the filter again at each delay`() {
        reassert.schedule(FilterReassert.SCREEN_ON_DELAYS_MS)

        assertThat(passes).isEqualTo(0)
        clock.release()
        assertThat(passes).isEqualTo(1)
        clock.release()
        assertThat(passes).isEqualTo(2)
        clock.release()
        assertThat(passes).isEqualTo(3)

        // Each wait is the gap to the next delay, so the passes land at the
        // delays themselves and the last one inside two seconds.
        assertThat(clock.waits).containsExactly(200L, 500L, 1_300L).inOrder()
        assertThat(clock.release()).isFalse()
    }

    @Test fun `the filter is back once the system's Night Light fade is over`() {
        reassert.schedule(SystemColorSettingsWatcher.REASSERT_DELAYS_MS)
        while (clock.release()) Unit

        // The system writes its own matrix on every frame of the fade, so only
        // a pass that comes after the last frame stays on screen.
        val passTimes = clock.waits.runningReduce(Long::plus)
        assertThat(passes).isEqualTo(passTimes.size)
        assertThat(passTimes.last()).isGreaterThan(SystemColorSettingsWatcher.NIGHT_LIGHT_FADE_MS)
    }

    @Test fun `a second event starts over instead of stacking passes`() {
        reassert.schedule(longArrayOf(500L, 2_000L))
        clock.release()
        assertThat(passes).isEqualTo(1)

        reassert.schedule(longArrayOf(200L))
        clock.release()

        assertThat(passes).isEqualTo(2)
        assertThat(clock.waits).containsExactly(500L, 1_500L, 200L).inOrder()
        // The first run's 2 s pass went with it.
        assertThat(clock.release()).isFalse()
    }

    @Test fun `screen off drops the passes still waiting`() {
        reassert.schedule(FilterReassert.SCREEN_ON_DELAYS_MS)
        clock.release()

        reassert.cancel()

        assertThat(clock.release()).isFalse()
        assertThat(passes).isEqualTo(1)
    }

    @Test fun `drivers that keep their state are left alone`() {
        for (kind in listOf(null, EngineKind.OVERLAY, EngineKind.KCAL, EngineKind.COLOR_DISPLAY_MANAGER)) {
            engine = kind
            reassert.schedule(FilterReassert.SCREEN_ON_DELAYS_MS)

            assertThat(clock.waits).isEmpty()
            assertThat(passes).isEqualTo(0)
        }
    }

    @Test fun `a driver change drops the passes meant for SurfaceFlinger`() {
        reassert.schedule(FilterReassert.SCREEN_ON_DELAYS_MS)

        engine = EngineKind.OVERLAY
        reassert.schedule(FilterReassert.SCREEN_ON_DELAYS_MS)

        assertThat(clock.release()).isFalse()
        assertThat(passes).isEqualTo(0)
    }
}

/** Stands in for `delay`: each wait is held until the test lets it go. */
private class HeldClock {
    val waits = mutableListOf<Long>()
    private var held: CompletableDeferred<Unit>? = null

    suspend fun wait(ms: Long) {
        waits += ms
        val gate = CompletableDeferred<Unit>()
        held = gate
        try {
            gate.await()
        } finally {
            if (held === gate) held = null
        }
    }

    /** Let the current wait finish. False when nothing was waiting. */
    fun release(): Boolean {
        val gate = held ?: return false
        held = null
        gate.complete(Unit)
        return true
    }
}
