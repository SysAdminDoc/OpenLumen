package com.openlumen.service

import com.openlumen.engine.EngineKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Puts the SurfaceFlinger filter back after something outside the app may
 * have taken it off the screen.
 *
 * Two things do that. The system writes its own colour matrix over the
 * filter when Night Light, Extra Dim or an accessibility colour setting
 * changes. And on some phones the screen comes back from sleep without the
 * transform at all: a LineageOS 23.2 phone lost the filter on every screen off
 * and on, and lost the system's own Night Light the same way (issue 32).
 * Neither can be seen from here, because SurfaceFlinger's matrix cannot be
 * read back, so the committed target is sent again a few times over the next
 * two seconds. The first pass is early enough that the untinted screen is
 * brief; the later ones cover a panel or a system_server that is slow to
 * settle.
 *
 * The other drivers keep their state across both events and are left alone.
 * Root is the cost here: each pass is one `su` command.
 */
internal class FilterReassert(
    private val scope: CoroutineScope,
    private val activeEngine: () -> EngineKind?,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val reassert: suspend () -> Boolean
) {
    @Volatile private var job: Job? = null

    /**
     * Start over: one pass at each of [delaysMs], counted from now. A run that
     * was still waiting is dropped, so two events close together cost one set
     * of passes, not two.
     */
    fun schedule(delaysMs: LongArray) {
        job?.cancel()
        job = null
        if (activeEngine() != EngineKind.SURFACE_FLINGER) return
        job = scope.launch {
            var waited = 0L
            for (at in delaysMs) {
                wait(at - waited)
                waited = at
                reassert()
            }
        }
    }

    /** Drop the passes still waiting: the screen went off, or the service is stopping. */
    fun cancel() {
        job?.cancel()
        job = null
    }

    companion object {
        /**
         * Passes after the screen turns on, measured from the broadcast. The
         * display is usually powered within a couple of hundred milliseconds
         * of it, and a transform sent before that can be lost with the rest.
         */
        val SCREEN_ON_DELAYS_MS = longArrayOf(200L, 700L, 2_000L)
    }
}
