package com.openlumen.service

import android.content.Context
import android.os.PowerManager
import com.google.common.truth.Truth.assertThat
import com.openlumen.PresetKeyResolver
import com.openlumen.engine.ColorEngine
import com.openlumen.engine.DriverProbe
import com.openlumen.engine.EngineCapability
import com.openlumen.engine.EngineKind
import com.openlumen.engine.EngineResult
import com.openlumen.engine.Kelvin
import com.openlumen.engine.LumenMatrix
import com.openlumen.prefs.EngineKindDto
import com.openlumen.prefs.MatrixDto
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.prefs.ScheduleDto
import com.openlumen.prefs.ScheduleModeDto
import com.openlumen.schedule.isActive
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * The schedule transition runs on the clock: the screen shows how far along
 * the transition is at the moment it is looked at, not an animation that
 * only played for whoever had the screen on at the flip.
 */
@RunWith(RobolectricTestRunner::class)
class ScheduleTransitionTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val night = Kelvin.toRgb(2500)
    private val prefs = Preferences(
        enabled = true,
        engine = EngineKindDto.Overlay,
        activePresetKey = Preferences.CUSTOM_PRESET_KEY,
        customMatrix = MatrixDto(r = night.r, g = night.g, b = night.b),
        transitionDurationMs = 30 * 60_000L,
        schedule = ScheduleDto(
            mode = ScheduleModeDto.FixedTime,
            startHour = 20,
            endHour = 7,
            dayFilter = true,
            dayKelvin = 5500
        )
    )
    private val zone = ZoneId.of("Europe/Warsaw")
    private val mode = mapScheduleMode(prefs.schedule, nextAlarmAt = null)
    private fun at(h: Int, m: Int, day: Int = 14) = ZonedDateTime.of(2026, 11, day, h, m, 0, 0, zone)

    private fun transitionAt(now: ZonedDateTime, lightActive: Boolean = false, p: Preferences = prefs) =
        scheduleTransitionAt(
            p, mode,
            phase = filterPhase(p, mode, isActive(mode, now), lightActive, now),
            lightActive = lightActive,
            now = now
        )

    private val dayMatrix = phaseMatrix(prefs, FilterPhase.DAY, at(12, 0))
    private val nightMatrix = phaseMatrix(prefs, FilterPhase.NIGHT, at(21, 0))

    @After fun screenBackOn() {
        powerShadow().setIsInteractive(true)
    }

    private fun powerShadow() = shadowOf(context.getSystemService(PowerManager::class.java))

    @Test fun `ten minutes after the window opens the transition from the day filter runs`() {
        val t = transitionAt(at(20, 10))

        assertThat(t).isNotNull()
        assertThat(t!!.startedAt).isEqualTo(at(20, 0))
        assertThat(t.from).isEqualTo(dayMatrix)
        assertThat(t.durationMs).isEqualTo(30 * 60_000L)
    }

    @Test fun `the morning flip runs back to the day filter`() {
        val t = transitionAt(at(7, 20, day = 15))

        assertThat(t).isNotNull()
        assertThat(t!!.startedAt).isEqualTo(at(7, 0, day = 15))
        assertThat(t.from).isEqualTo(nightMatrix)
    }

    @Test fun `outside the stretch there is no transition`() {
        assertThat(transitionAt(at(19, 50))).isNull()
        assertThat(transitionAt(at(20, 31))).isNull()
        assertThat(transitionAt(at(12, 0))).isNull()
    }

    @Test fun `an instant transition never stretches`() {
        assertThat(transitionAt(at(20, 0).plusSeconds(5), p = prefs.copy(transitionDurationMs = 0L))).isNull()
    }

    @Test fun `a dark room that kept the preset on across the flip is not a transition`() {
        assertThat(transitionAt(at(20, 10), lightActive = true)).isNull()
    }

    @Test fun `the screen shows the point the clock has reached`() {
        val engine = ClockRecordingEngine()
        val controller = controllerFor(engine)
        val now = System.currentTimeMillis()
        // A third of the way through a long transition.
        val timed = EngineController.TimedTransition(dayMatrix, now - 600_000L, 1_800_000L)

        runBlocking {
            controller.ensureEngineFor(prefs)
            controller.applyIfNeeded(true, dayMatrix, transitionDurationMs = 0)
            controller.applyScheduleTransition(true, nightMatrix, timed)
        }
        awaitApplied(engine, 2)

        val point = engine.applied[1]
        val expected = dayMatrix.lerp(nightMatrix, 1f / 3f)
        assertThat(point.r).isWithin(0.01f).of(expected.r)
        assertThat(point.g).isWithin(0.01f).of(expected.g)
        assertThat(point.b).isWithin(0.01f).of(expected.b)
        runBlocking { controller.hardClearOutputs("test") }
    }

    @Test fun `a short transition follows the clock to the target`() {
        val engine = ClockRecordingEngine()
        val controller = controllerFor(engine)
        val timed = EngineController.TimedTransition(dayMatrix, System.currentTimeMillis(), 2_000L)

        runBlocking {
            controller.ensureEngineFor(prefs)
            controller.applyIfNeeded(true, dayMatrix, transitionDurationMs = 0)
            controller.applyScheduleTransition(true, nightMatrix, timed)
        }
        awaitLast(engine, nightMatrix)

        assertThat(engine.applied.filter { it != dayMatrix && it != nightMatrix }).isNotEmpty()
        val count = engine.applied.size
        // Done: the same target again is a repeat.
        runBlocking { controller.applyIfNeeded(true, nightMatrix, transitionDurationMs = 0) }
        assertThat(engine.applied).hasSize(count)
    }

    @Test fun `with the screen off the point is set once and a later screen-on jumps to the target`() {
        val engine = ClockRecordingEngine()
        val controller = controllerFor(engine)
        val now = System.currentTimeMillis()
        val timed = EngineController.TimedTransition(dayMatrix, now - 600_000L, 1_800_000L)

        runBlocking {
            controller.ensureEngineFor(prefs)
            controller.applyIfNeeded(true, dayMatrix, transitionDurationMs = 0)
        }
        powerShadow().setIsInteractive(false)
        runBlocking { controller.applyScheduleTransition(true, nightMatrix, timed) }
        Thread.sleep(300)
        assertThat(engine.applied).hasSize(2)
        assertThat(engine.applied[1]).isNotEqualTo(nightMatrix)

        // The screen comes on after the transition is over: the service asks
        // for the target with the long transition and no phase change, which
        // must land at once instead of ramping from the point again.
        powerShadow().setIsInteractive(true)
        runBlocking { controller.applyIfNeeded(true, nightMatrix, transitionDurationMs = 1_800_000L, ramp = false) }
        assertThat(engine.applied).hasSize(3)
        assertThat(engine.applied.last()).isEqualTo(nightMatrix)
    }

    @Test fun `the screen-on re-assert does not jump a running transition to its target`() {
        val engine = ClockRecordingEngine(EngineKind.SURFACE_FLINGER)
        val controller = controllerFor(engine)
        val now = System.currentTimeMillis()
        val timed = EngineController.TimedTransition(dayMatrix, now - 600_000L, 1_800_000L)

        runBlocking {
            controller.ensureEngineFor(prefs.copy(engine = EngineKindDto.SurfaceFlinger))
            controller.applyIfNeeded(true, dayMatrix, transitionDurationMs = 0)
            controller.applyScheduleTransition(true, nightMatrix, timed)
        }
        awaitApplied(engine, 2)
        val point = engine.applied[1]

        assertThat(runBlocking { controller.reassertAfterSystemOverwrite() }).isTrue()
        assertThat(engine.applied.last()).isEqualTo(point)
        assertThat(engine.applied).doesNotContain(nightMatrix)
        runBlocking { controller.hardClearOutputs("test") }
    }

    @Test fun `landing at once cuts a transition to the same target short`() {
        val engine = ClockRecordingEngine()
        val controller = controllerFor(engine)
        val timed = EngineController.TimedTransition(dayMatrix, System.currentTimeMillis() - 600_000L, 1_800_000L)

        runBlocking {
            controller.ensureEngineFor(prefs)
            controller.applyIfNeeded(true, dayMatrix, transitionDurationMs = 0)
            controller.applyScheduleTransition(true, nightMatrix, timed)
        }
        awaitApplied(engine, 2)
        // The step is recorded just before it is committed to the gate.
        Thread.sleep(200)
        runBlocking { controller.applyIfNeeded(true, nightMatrix, transitionDurationMs = 0) }

        assertThat(engine.applied.last()).isEqualTo(nightMatrix)
        runBlocking { controller.hardClearOutputs("test") }
    }

    @Test fun `a target already on screen is not taken back to a point on the way`() {
        val engine = ClockRecordingEngine()
        val controller = controllerFor(engine)
        val timed = EngineController.TimedTransition(dayMatrix, System.currentTimeMillis() - 600_000L, 1_800_000L)

        runBlocking {
            controller.ensureEngineFor(prefs)
            controller.applyIfNeeded(true, nightMatrix, transitionDurationMs = 0)
            controller.applyScheduleTransition(true, nightMatrix, timed)
        }
        Thread.sleep(300)

        assertThat(engine.applied).containsExactly(nightMatrix)
    }

    private fun controllerFor(engine: ColorEngine) = EngineController(
        context = context,
        probe = DriverProbe(engines = listOf(engine)),
        prefs = PreferencesStore(context, PresetKeyResolver.knownKeys),
        scope = scope,
        isUserUnlocked = { true },
        logTag = "test"
    )

    private fun awaitApplied(engine: ClockRecordingEngine, count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (engine.applied.size < count && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertThat(engine.applied.size).isAtLeast(count)
    }

    private fun awaitLast(engine: ClockRecordingEngine, target: LumenMatrix) {
        val deadline = System.currentTimeMillis() + 10_000
        while (engine.applied.lastOrNull() != target && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertThat(engine.applied.last()).isEqualTo(target)
    }
}

private class ClockRecordingEngine(
    override val kind: EngineKind = EngineKind.OVERLAY
) : ColorEngine {
    override val capabilities: Set<EngineCapability> = emptySet()
    val applied = CopyOnWriteArrayList<LumenMatrix>()

    override suspend fun isAvailable(context: Context) = true

    override suspend fun apply(context: Context, matrix: LumenMatrix): EngineResult {
        applied += matrix
        return EngineResult.Success
    }

    override suspend fun clear(context: Context): EngineResult = EngineResult.Success
}
