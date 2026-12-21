package com.openlumen.service

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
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
 * Turn off on the notification used to take the notification with it, and the
 * way back on was in the app. It leaves one with Turn on instead, which needs
 * no service behind it.
 */
@RunWith(RobolectricTestRunner::class)
class OffNotificationTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs: PreferencesStore get() = widgetPreferencesStore(app)
    private val manager: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private val services = mutableListOf<ServiceController<LumenService>>()

    @Before fun setUp() {
        LumenService.resetForegroundStateForTest()
        prefs.updateWhileLooping { Preferences(enabled = true) }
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

    private fun shown(): Notification? = manager.activeNotifications.singleOrNull()?.notification
    private fun actions(): List<String> = shown()?.actions.orEmpty().map { it.title.toString() }
    private fun enabled(): Boolean = runBlocking { prefs.flow.first().enabled }
    private fun stopped(c: ServiceController<LumenService>) = shadowOf(c.get()).isStoppedBySelf

    private fun runningService(): ServiceController<LumenService> {
        val controller = start()
        assertThat(waitUntil { "Turn off" in actions() }).isTrue()
        return controller
    }

    private fun send(controller: ServiceController<LumenService>, intent: Intent) {
        controller.withIntent(intent).startCommand(0, 2)
    }

    @Test fun `turning off from the notification leaves one with Turn on`() {
        val controller = runningService()

        send(controller, LumenService.ordinaryTurnOffIntent(app))

        assertThat(waitUntil { stopped(controller) }).isTrue()
        controller.destroy()
        assertThat(enabled()).isFalse()
        assertThat(actions()).containsExactly("Turn on")
        val left = checkNotNull(shown())
        assertThat(left.flags and Notification.FLAG_ONGOING_EVENT).isEqualTo(0)
        val tap = shadowOf(left.actions.single().actionIntent)
        assertThat(tap.isForegroundService).isTrue()
        assertThat(tap.savedIntent.action).isEqualTo(LumenService.ACTION_TURN_ON)
    }

    @Test fun `Turn on brings the filter and its notification back`() {
        val first = runningService()
        send(first, LumenService.ordinaryTurnOffIntent(app))
        assertThat(waitUntil { stopped(first) }).isTrue()
        first.destroy()

        val second = start(LumenService.turnOnIntent(app))

        assertThat(waitUntil { enabled() && "Turn off" in actions() }).isTrue()
        assertThat(stopped(second)).isFalse()
        assertThat(manager.activeNotifications).hasLength(1)
    }

    @Test fun `the emergency off leaves nothing behind`() {
        val controller = runningService()

        send(controller, Intent(app, LumenService::class.java).setAction(LumenService.ACTION_TURN_OFF))

        assertThat(waitUntil { stopped(controller) }).isTrue()
        controller.destroy()
        assertThat(actions()).doesNotContain("Turn on")
    }

    @Test fun `switching off in the app leaves nothing behind`() {
        val controller = runningService()

        prefs.updateWhileLooping { it.copy(enabled = false) }

        assertThat(waitUntil { stopped(controller) }).isTrue()
        controller.destroy()
        assertThat(actions()).doesNotContain("Turn on")
    }
}
