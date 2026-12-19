package com.openlumen.service

import android.app.Application
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.openlumen.engine.LumenMatrix
import com.openlumen.engine.Su
import com.openlumen.prefs.EngineKindDto
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.prefs.ScheduleDto
import com.openlumen.prefs.ScheduleModeDto
import com.openlumen.prefs.dayMatrix
import com.openlumen.testing.updateWhileLooping
import com.openlumen.widget.widgetPreferencesStore
import java.time.Duration
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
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
 * Through the real service: a switch that changes what the screen shows right
 * now does so at once. It used to take the schedule's transition, so with 30
 * minutes set the day filter looked like a switch that did nothing.
 */
@RunWith(RobolectricTestRunner::class)
class ManualPhaseChangeTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs: PreferencesStore get() = widgetPreferencesStore(app)
    private val sent = CopyOnWriteArrayList<String>()
    private var service: ServiceController<LumenService>? = null

    /** A window hours away from now, so the test runs outside it at any time of day. */
    private val outside = Preferences(
        enabled = true,
        engine = EngineKindDto.SurfaceFlinger,
        transitionDurationMs = 30 * 60_000L,
        schedule = ZonedDateTime.now().let { now ->
            ScheduleDto(
                mode = ScheduleModeDto.FixedTime,
                startHour = now.plusHours(8).hour,
                endHour = now.plusHours(12).hour,
                dayKelvin = 4000
            )
        }
    )

    @Before fun setUp() {
        LumenService.resetForegroundStateForTest()
        Su.setCachedAvailableForTest(true)
        Su.commandRunnerForTest = { command ->
            sent += command
            Su.SuResult(0, "Result: Parcel(NULL)", "")
        }
    }

    @After fun tearDown() {
        service?.destroy()
        shadowOf(app.mainLooper).idle()
        Su.clearTestRunners()
        Su.setCachedAvailableForTest(null)
        prefs.updateWhileLooping { Preferences() }
        LumenService.resetForegroundStateForTest()
    }

    private fun shows(matrix: LumenMatrix): Boolean {
        val command = matrix.toSurfaceFlinger16()
            .joinToString(" ", prefix = "service call SurfaceFlinger 1015 i32 1 ") { "i32 ${it.toRawBits()}" }
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            // Moves the clock on too, or a fade would never reach its next frame.
            shadowOf(app.mainLooper).idleFor(Duration.ofMillis(20))
            if (sent.lastOrNull { "SurfaceFlinger 1015" in it } == command) return true
            Thread.sleep(20)
        }
        return false
    }

    private fun modeOf(p: Preferences) = mapScheduleMode(p.schedule, nextAlarmAt = null)

    private fun startWith(p: Preferences) {
        prefs.updateWhileLooping { p }
        service = Robolectric.buildService(LumenService::class.java).also { it.create().startCommand(0, 1) }
    }

    @Test fun `switching the day filter on and off outside the schedule does not wait for the transition`() {
        startWith(outside)
        assertWithMessage("nothing on screen outside the schedule").that(shows(LumenMatrix.IDENTITY)).isTrue()

        val on = outside.copy(schedule = outside.schedule.copy(dayFilter = true))
        prefs.updateWhileLooping { on }
        assertWithMessage("day filter on screen").that(shows(on.dayMatrix())).isTrue()

        prefs.updateWhileLooping { outside }
        assertWithMessage("day filter gone").that(shows(LumenMatrix.IDENTITY)).isTrue()
    }

    @Test fun `only an edit counts as the user's change, not the clock`() {
        val night = ZonedDateTime.now().withHour(21)
        val noon = night.withHour(12)
        val p = outside.copy(schedule = outside.schedule.copy(startHour = 20, endHour = 7))
        val withDay = p.copy(schedule = p.schedule.copy(dayFilter = true))

        fun edit(from: Preferences?, to: Preferences, now: ZonedDateTime) =
            settingsMovedPhase(from, to, lightActive = false, now = now, modeOf = ::modeOf)

        assertThat(edit(p, withDay, noon)).isTrue()
        assertThat(edit(withDay, p, noon)).isTrue()
        // The window opening or closing leaves the settings as they were.
        assertThat(edit(withDay, withDay, night)).isFalse()
        assertThat(edit(withDay, withDay, noon)).isFalse()
        // Inside the window the switch changes nothing on screen.
        assertThat(edit(p, withDay, night)).isFalse()
        // The first settings a service sees were not edited.
        assertThat(edit(null, withDay, noon)).isFalse()
    }

    @Test fun `switching the light sensor counts, a new reading does not`() {
        val noon = ZonedDateTime.now().withHour(12)
        val off = outside.copy(schedule = outside.schedule.copy(startHour = 20, endHour = 7))
        val on = off.copy(lightSensorEnabled = true)

        assertThat(settingsMovedPhase(off, on, lightActive = true, now = noon, modeOf = ::modeOf)).isTrue()
        assertThat(settingsMovedPhase(on, on, lightActive = true, now = noon, modeOf = ::modeOf)).isFalse()
    }
}
