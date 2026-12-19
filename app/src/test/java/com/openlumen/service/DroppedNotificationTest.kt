package com.openlumen.service

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import com.google.common.truth.Truth.assertThat
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.testing.updateWhileLooping
import com.openlumen.widget.widgetPreferencesStore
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
 * A notification posted while the app's notifications are blocked is gone
 * for good, so the service has to remember it and post again when asked.
 */
@RunWith(RobolectricTestRunner::class)
class DroppedNotificationTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs: PreferencesStore get() = widgetPreferencesStore(app)
    private val manager: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private var service: ServiceController<LumenService>? = null

    @Before fun setUp() {
        LumenService.resetForegroundStateForTest()
        prefs.updateWhileLooping { Preferences(enabled = true) }
    }

    @After fun tearDown() {
        service?.destroy()
        shadowOf(app.mainLooper).idle()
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

    @Test fun `a post while blocked is remembered and the next one clears it`() {
        shadowOf(manager).setNotificationsEnabled(false)
        val controller = Robolectric.buildService(LumenService::class.java).also { service = it }
        controller.create().startCommand(0, 1)
        // The first emission of the settings posts over the placeholder.
        assertThat(waitUntil { manager.activeNotifications.isNotEmpty() }).isTrue()
        assertThat(LumenService.notificationDropped).isTrue()

        shadowOf(manager).setNotificationsEnabled(true)
        // Robolectric keeps the post Android would have dropped.
        manager.cancelAll()
        controller.withIntent(Intent(app, LumenService::class.java).setAction(LumenService.ACTION_REEVALUATE))
            .startCommand(0, 2)

        assertThat(waitUntil { manager.activeNotifications.isNotEmpty() && !LumenService.notificationDropped }).isTrue()
    }

    @Test fun `a post while allowed is not marked as dropped`() {
        val controller = Robolectric.buildService(LumenService::class.java).also { service = it }
        controller.create().startCommand(0, 1)

        assertThat(waitUntil { manager.activeNotifications.isNotEmpty() }).isTrue()
        assertThat(LumenService.notificationDropped).isFalse()
    }
}
