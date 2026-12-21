package com.openlumen.service

import android.app.Application
import android.content.Intent
import androidx.lifecycle.Lifecycle
import com.google.common.truth.Truth.assertThat
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.testing.updateWhileLooping
import com.openlumen.widget.widgetPreferencesStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * TURN_ON and TOGGLE can be what starts the service. The first settings it
 * reads still say off, and it used to stop on them before the command's own
 * write landed: the switch said on and nothing was running.
 */
@RunWith(RobolectricTestRunner::class)
class TurnOnStoppedServiceTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs: PreferencesStore get() = widgetPreferencesStore(app)
    private val services = mutableListOf<ServiceController<LumenService>>()

    @Before fun setUp() {
        LumenService.resetForegroundStateForTest()
        prefs.updateWhileLooping { Preferences(enabled = false) }
    }

    @After fun tearDown() {
        shadowOf(app.mainLooper).idle()
        services.filter { it.get().lifecycle.currentState != Lifecycle.State.DESTROYED }
            .forEach { it.destroy() }
        prefs.updateWhileLooping { it }
        LumenService.resetForegroundStateForTest()
    }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(app.mainLooper).idle()
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    private fun start(intent: Intent? = null): ServiceController<LumenService> {
        val controller = Robolectric.buildService(LumenService::class.java, intent)
        services += controller
        return controller.create().startCommand(0, 1)
    }

    private fun enabled(): Boolean = runBlocking { prefs.flow.first().enabled }

    private fun turnsOnAndStays(action: String) {
        val controller = start(Intent(app, LumenService::class.java).setAction(action))
        assertThat(waitUntil { enabled() }).isTrue()
        // Long enough for a stop queued behind the write to show.
        val until = System.currentTimeMillis() + 1_000
        waitUntil { System.currentTimeMillis() > until }
        assertThat(shadowOf(controller.get()).isStoppedBySelf).isFalse()
    }

    @Test fun `TURN_ON sent to a stopped service keeps it running`() = turnsOnAndStays(LumenService.ACTION_TURN_ON)

    @Test fun `TOGGLE sent to a stopped service keeps it running`() = turnsOnAndStays(LumenService.ACTION_TOGGLE)
}
