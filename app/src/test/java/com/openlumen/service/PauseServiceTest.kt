package com.openlumen.service

import android.app.Application
import android.content.Intent
import com.google.common.truth.Truth.assertWithMessage
import com.openlumen.engine.LumenMatrix
import com.openlumen.engine.Su
import com.openlumen.prefs.EngineKindDto
import com.openlumen.prefs.MatrixDto
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.prefs.ScheduleDto
import com.openlumen.prefs.ScheduleModeDto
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
 * Through the real service: a pause clears the screen and its end brings the
 * filter back, both at once, however long the schedule's transition is.
 */
@RunWith(RobolectricTestRunner::class)
class PauseServiceTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs: PreferencesStore get() = widgetPreferencesStore(app)
    private val sent = CopyOnWriteArrayList<String>()
    private var service: ServiceController<LumenService>? = null

    private val filtering = Preferences(
        enabled = true,
        engine = EngineKindDto.SurfaceFlinger,
        transitionDurationMs = 30 * 60_000L,
        activePresetKey = Preferences.CUSTOM_PRESET_KEY,
        customMatrix = MatrixDto(r = 1f, g = 0.6f, b = 0.3f),
        schedule = ScheduleDto(mode = ScheduleModeDto.AlwaysOn)
    )
    private val tint = phaseMatrix(filtering, FilterPhase.NIGHT, ZonedDateTime.now())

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

    private fun send(action: String, minutes: Int = 0) {
        checkNotNull(service).withIntent(
            Intent(app, LumenService::class.java).setAction(action).putExtra(LumenService.EXTRA_MINUTES, minutes)
        ).startCommand(0, 2)
    }

    @Test fun `a pause and its end do not wait for the transition`() {
        prefs.updateWhileLooping { filtering }
        service = Robolectric.buildService(LumenService::class.java).also { it.create().startCommand(0, 1) }
        assertWithMessage("filter on screen").that(shows(tint)).isTrue()

        send(LumenService.ACTION_PAUSE, minutes = 15)
        assertWithMessage("nothing on screen during the pause").that(shows(LumenMatrix.IDENTITY)).isTrue()

        send(LumenService.ACTION_RESUME)
        assertWithMessage("filter back").that(shows(tint)).isTrue()
    }
}
