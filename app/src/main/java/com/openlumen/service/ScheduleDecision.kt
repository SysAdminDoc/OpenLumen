package com.openlumen.service

import com.openlumen.diagnostics.MatrixPreview
import com.openlumen.engine.LumenMatrix
import com.openlumen.prefs.DirectBootState
import com.openlumen.prefs.DirectBootStep
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.ScheduleDto
import com.openlumen.prefs.ScheduleModeDto
import com.openlumen.prefs.bedtimePreferences
import com.openlumen.prefs.dayMatrix
import com.openlumen.prefs.effectiveMatrix
import com.openlumen.prefs.schedulePresetKeyOrNull
import com.openlumen.prefs.toDto
import com.openlumen.schedule.ScheduleMode
import com.openlumen.schedule.activeWindowStart
import com.openlumen.schedule.isActive
import com.openlumen.schedule.isValidFixedTimeWindow
import com.openlumen.schedule.isValidSolarLocation
import com.openlumen.schedule.nextTransition
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The two decisions the service makes that a user can see: which schedule is
 * running, and whether the filter should be on right now. They lived inside
 * LumenService as private methods, where nothing could reach them, so the
 * rules that keep a corrupt import from crashing the foreground service and
 * keep the light sensor from overriding an explicit off were carried by
 * reading alone.
 */

/**
 * Translate the persisted schedule into the engine's own mode.
 *
 * Every bound here matters. An imported blob can carry an hour of 25, a
 * latitude of NaN or a timezone that does not exist on this device, and the
 * calculator is called from the foreground service, so a throw there takes the
 * filter down rather than showing an error.
 */
fun mapScheduleMode(
    schedule: ScheduleDto,
    nextAlarmAt: ZonedDateTime?
): ScheduleMode = when (schedule.mode) {
    ScheduleModeDto.AlwaysOn -> ScheduleMode.AlwaysOn
    ScheduleModeDto.AlwaysOff -> ScheduleMode.AlwaysOff
    ScheduleModeDto.FixedTime -> ScheduleMode.FixedTime(
        LocalTime.of(schedule.startHour.coerceIn(0, 23), schedule.startMinute.coerceIn(0, 59)),
        LocalTime.of(schedule.endHour.coerceIn(0, 23), schedule.endMinute.coerceIn(0, 59))
    )
    ScheduleModeDto.Solar -> {
        val lat = schedule.latitude
        val lng = schedule.longitude
        if (!isValidSolarLocation(lat, lng)) {
            // No usable location means no sunrise to compute. Standing down is
            // the only safe answer: the calculator would throw on NaN.
            ScheduleMode.AlwaysOff
        } else {
            ScheduleMode.Solar(
                latitude = checkNotNull(lat),
                longitude = checkNotNull(lng),
                locationZoneId = schedule.solarTimezone
                    ?.let { runCatching { ZoneId.of(it) }.getOrNull() },
                sunsetOffsetMin = schedule.sunsetOffsetMin.coerceIn(-180, 180),
                sunriseOffsetMin = schedule.sunriseOffsetMin.coerceIn(-180, 180)
            )
        }
    }
    ScheduleModeDto.UntilNextAlarm -> ScheduleMode.UntilNextAlarm(
        start = LocalTime.of(
            schedule.startHour.coerceIn(0, 23),
            schedule.startMinute.coerceIn(0, 59)
        ),
        nextAlarmAt = nextAlarmAt
    )
}

/** Which filter the screen should carry right now. */
enum class FilterPhase {
    OFF,

    /** The schedule window (or the light sensor): the user's preset. */
    NIGHT,

    /**
     * The rest of the schedule window from the bedtime the user set (#32):
     * [com.openlumen.prefs.bedtimePreferences] through the same pipeline as
     * [NIGHT]. Everywhere a phase is shown or mirrored it counts as on.
     */
    BEDTIME,

    /** Outside the window with the day filter on: [com.openlumen.prefs.dayMatrix]. */
    DAY
}

/**
 * [shouldFilterBeActive], plus the day filter for the hours it leaves off and
 * the bedtime preset for the end of the window.
 *
 * The day filter only fills the gap of a schedule that has one. Always on has
 * no gap, and the Off preset and Always off are the user saying "not now",
 * which covers the day as well. A solar schedule without a usable location
 * maps to [ScheduleMode.AlwaysOff], so it never opens a window and must not be
 * read as "day forever" either.
 *
 * Bedtime only splits the schedule's own window. The light sensor bringing
 * the preset on in a dark room during the day is not late in the night, so
 * it gets the evening preset as before.
 */
fun filterPhase(
    prefs: Preferences,
    mode: ScheduleMode,
    scheduleActive: Boolean,
    lightActive: Boolean,
    now: ZonedDateTime = ZonedDateTime.now()
): FilterPhase {
    if (shouldFilterBeActive(prefs, scheduleActive, lightActive)) {
        val bedtime = if (scheduleActive) bedtimeStartIn(prefs, mode, now) else null
        return if (bedtime != null && !now.isBefore(bedtime)) FilterPhase.BEDTIME else FilterPhase.NIGHT
    }
    return if (dayFilterCanShow(prefs, mode)) FilterPhase.DAY else FilterPhase.OFF
}

/**
 * Whether these settings ask for a bedtime preset in [mode] (#32). Only the
 * fixed and solar schedules have one: their window opens at a known moment,
 * so "later in the night" means something. Always on has no evening to split,
 * and until-next-alarm has no opening moment the schedule code can name (the
 * progressive ramp skips it for the same reason). A solar schedule without a
 * location maps to always off and never gets here.
 */
private fun bedtimeArmed(prefs: Preferences, mode: ScheduleMode): Boolean =
    prefs.schedule.bedtimeFilter &&
        schedulePresetKeyOrNull(prefs.schedule.bedtimePresetKey) != null &&
        (mode is ScheduleMode.FixedTime || mode is ScheduleMode.Solar)

/**
 * When bedtime starts in the window open at [at], or null when bedtime is not
 * armed, no window is open, or the bedtime falls outside this window. The
 * answer can be earlier than [at]: bedtime has started already.
 */
private fun bedtimeStartIn(prefs: Preferences, mode: ScheduleMode, at: ZonedDateTime): ZonedDateTime? {
    if (!bedtimeArmed(prefs, mode)) return null
    val windowStart = activeWindowStart(mode, at) ?: return null
    return bedtimeInWindow(prefs.schedule, mode, windowStart, at.zone)
}

/**
 * The first bedtime at or after [windowStart] on the phone's clock in [zone],
 * when it falls inside the window that opened then. A window from 8 PM to
 * 7 AM takes 11 PM the same evening and 1 AM the next morning. Noon is
 * outside it and gives null, so a bedtime the window never reaches never
 * shows.
 *
 * The window start is compared to the minute. A solar window opens at sunset
 * to the second, and a bedtime set on the sunset's minute should start with
 * the window rather than wait a day.
 */
private fun bedtimeInWindow(
    schedule: ScheduleDto,
    mode: ScheduleMode,
    windowStart: ZonedDateTime,
    zone: ZoneId
): ZonedDateTime? {
    val opened = windowStart.withZoneSameInstant(zone)
    val clock = opened
        .withHour(schedule.bedtimeHour.coerceIn(0, 23))
        .withMinute(schedule.bedtimeMinute.coerceIn(0, 59))
        .withSecond(0)
        .withNano(0)
    val first = if (clock.isBefore(opened.truncatedTo(ChronoUnit.MINUTES))) clock.plusDays(1) else clock
    val start = if (first.isBefore(opened)) opened else first
    // A second in, as for the Locked Boot steps: a solar window is open only
    // strictly after sunset. The same opening means the same night, and not
    // the window that opens a day later.
    return start.takeIf { activeWindowStart(mode, it.plusSeconds(1))?.isEqual(windowStart) == true }
}

/**
 * The next bedtime start after [now], in the window open just after it.
 * Only that window is looked at: when none is open, the window's own opening
 * is the sooner flip, and the next look starts from there.
 */
private fun nextBedtimeStart(prefs: Preferences, mode: ScheduleMode, now: ZonedDateTime): ZonedDateTime? =
    bedtimeStartIn(prefs, mode, now.plusSeconds(1))?.takeIf { it.isAfter(now) }

/** The schedule's next flip after [now], bedtime included. */
private fun nextScheduleFlip(prefs: Preferences, mode: ScheduleMode, now: ZonedDateTime): ZonedDateTime? =
    listOfNotNull(nextTransition(mode, now), nextBedtimeStart(prefs, mode, now)).minOrNull()

/**
 * When the service's one schedule alarm fires next: the next flip, bedtime
 * included, or the next step of the progressive ramp, whichever comes first.
 * A clock, date or timezone change goes through the same reschedule as every
 * other flip and asks again with the new clock, so bedtime moves with it.
 */
internal fun nextScheduleWake(prefs: Preferences?, mode: ScheduleMode, now: ZonedDateTime): ZonedDateTime? =
    listOfNotNull(
        nextTransition(mode, now),
        prefs?.let { nextProgressiveStep(it, mode, now) },
        prefs?.let { nextBedtimeStart(it, mode, now) }
    ).minOrNull()

/**
 * Whether the bedtime set in [prefs] falls inside the schedule's window: the
 * one open at [now], or the one that opens next. It does not look at whether
 * bedtime is switched on, because the Schedule tab uses it to say plainly
 * that a bedtime outside the window never shows. Only fixed and solar
 * schedules have a bedtime, so every other mode answers false.
 */
fun bedtimeFitsSchedule(prefs: Preferences, now: ZonedDateTime = ZonedDateTime.now()): Boolean {
    val mode = mapScheduleMode(prefs.schedule, nextAlarmAt = null)
    if (mode !is ScheduleMode.FixedTime && mode !is ScheduleMode.Solar) return false
    val windowStart = activeWindowStart(mode, now)
        ?: nextTransition(mode, now)?.let { activeWindowStart(mode, it.plusSeconds(1)) }
        ?: return false
    return bedtimeInWindow(prefs.schedule, mode, windowStart, now.zone) != null
}

/** Whether [filterPhase] ever answers [FilterPhase.DAY] for these settings. */
private fun dayFilterCanShow(prefs: Preferences, mode: ScheduleMode): Boolean {
    val hasWindow = mode is ScheduleMode.FixedTime ||
        mode is ScheduleMode.Solar ||
        mode is ScheduleMode.UntilNextAlarm
    val explicitStandby = prefs.activePresetKey == Preferences.OFF_PRESET_KEY
    return prefs.schedule.dayFilter && hasWindow && !explicitStandby
}

/**
 * Every matrix these settings put on screen over a day: the preset, and the
 * day filter when the schedule leaves room for it. Auto chooses its driver
 * against all of them (C364), so it does not switch drivers at the evening
 * hand-over, and the screens pass the same list so what they describe is the
 * driver the service runs.
 *
 * The progressive ramp moves the preset's intensity from one end to the other,
 * and warmth moves the same way along it, so both ends stand in for the ramp.
 * The far end only counts in the modes that run the ramp, the ones with an
 * opening moment ([progressiveIntensityAt] answers null for the rest).
 *
 * The bedtime preset (#32) counts when it can show tonight, both ends of the
 * ramp included, because the ramp carries on past bedtime.
 */
fun driverTargets(prefs: Preferences, now: ZonedDateTime = ZonedDateTime.now()): List<LumenMatrix> =
    listOfNotNull(
        prefs.effectiveMatrix(),
        rampEndTarget(prefs),
        dayFilterTarget(prefs)
    ) + listOfNotNull(
        bedtimeTarget(prefs, now),
        bedtimeShowing(prefs, now)?.let(::rampEndTarget)
    )

/** [prefs]'s preset at the far end of the progressive ramp, when the ramp runs. */
private fun rampEndTarget(prefs: Preferences): LumenMatrix? =
    prefs.copy(presetIntensity = prefs.schedule.progressiveEndIntensity)
        .effectiveMatrix()
        .takeIf { rampCanRun(prefs) }

/**
 * The preferences bedtime shows with, when these settings ever show it
 * tonight: bedtime is on with a preset, the schedule has a bedtime, the
 * bedtime falls inside its window, and the Off preset is not standing the
 * filter down.
 */
private fun bedtimeShowing(prefs: Preferences, now: ZonedDateTime): Preferences? {
    if (prefs.activePresetKey == Preferences.OFF_PRESET_KEY) return null
    val mode = mapScheduleMode(prefs.schedule, nextAlarmAt = null)
    if (!bedtimeArmed(prefs, mode) || !bedtimeFitsSchedule(prefs, now)) return null
    return prefs.bedtimePreferences()
}

/** The bedtime preset's matrix when these settings ever show it, otherwise null. */
fun bedtimeTarget(prefs: Preferences, now: ZonedDateTime = ZonedDateTime.now()): LumenMatrix? =
    bedtimeShowing(prefs, now)?.effectiveMatrix()

private fun rampCanRun(prefs: Preferences): Boolean {
    if (!prefs.schedule.progressiveIntensity) return false
    return when (val mode = mapScheduleMode(prefs.schedule, nextAlarmAt = null)) {
        // A window that starts where it ends never opens.
        is ScheduleMode.FixedTime -> isValidFixedTimeWindow(mode.start, mode.end)
        is ScheduleMode.Solar -> true
        else -> false
    }
}

/** The day filter's matrix when these settings ever show it, otherwise null. */
fun dayFilterTarget(prefs: Preferences): LumenMatrix? =
    prefs.dayMatrix().takeIf {
        dayFilterCanShow(prefs, mapScheduleMode(prefs.schedule, nextAlarmAt = null))
    }

/**
 * What the screen carries in [phase]. The service applies this and mirrors it
 * for Direct Boot, so a reboot outside the window restores the day filter and
 * one inside it restores the preset.
 *
 * The night side goes through `MatrixPreview.matrixFor`, which applies the
 * progressive ramp, so the service and the Home tab's readouts cannot disagree
 * about what is on screen (C61's blue-suppression indicator depends on it).
 * Bedtime takes the same road with its own preset, ramp included.
 */
fun phaseMatrix(
    prefs: Preferences,
    phase: FilterPhase,
    now: ZonedDateTime = ZonedDateTime.now()
): LumenMatrix = when (phase) {
    FilterPhase.NIGHT -> MatrixPreview.matrixFor(prefs, now)
    FilterPhase.BEDTIME -> MatrixPreview.matrixFor(prefs.bedtimePreferences() ?: prefs, now)
    FilterPhase.DAY -> prefs.dayMatrix()
    FilterPhase.OFF -> LumenMatrix.IDENTITY
}

/** Whose preset is on screen: the user's own, or one the schedule swapped in. */
enum class ShownPresetSource { OWN, DAY, BEDTIME }

data class ShownPreset(val key: String, val source: ShownPresetSource)

/**
 * The preset the schedule has on screen at [now], for the places that name
 * it (the Quick Settings tiles and the Home header): the bedtime preset from
 * bedtime on and the day preset outside the window (#32), otherwise the
 * user's own.
 *
 * A tile has the settings and a clock, nothing else. Until-next-alarm needs
 * the alarm to know its window, and with the light sensor on the hours
 * outside the window carry either the day preset or the user's, so both keep
 * the user's own name instead of guessing.
 */
fun shownPreset(prefs: Preferences, now: ZonedDateTime = ZonedDateTime.now()): ShownPreset {
    val own = ShownPreset(prefs.activePresetKey, ShownPresetSource.OWN)
    val mode = mapScheduleMode(prefs.schedule, nextAlarmAt = null)
    if (mode !is ScheduleMode.FixedTime && mode !is ScheduleMode.Solar) return own
    val phase = filterPhase(prefs, mode, scheduleActive = isActive(mode, now), lightActive = false, now = now)
    val scheduled = when (phase) {
        FilterPhase.BEDTIME -> schedulePresetKeyOrNull(prefs.schedule.bedtimePresetKey)
            ?.let { ShownPreset(it, ShownPresetSource.BEDTIME) }
        FilterPhase.DAY -> schedulePresetKeyOrNull(prefs.schedule.dayPresetKey.takeUnless { prefs.lightSensorEnabled })
            ?.let { ShownPreset(it, ShownPresetSource.DAY) }
        FilterPhase.NIGHT, FilterPhase.OFF -> null
    }
    return scheduled ?: own
}

fun shownPresetKey(prefs: Preferences, now: ZonedDateTime = ZonedDateTime.now()): String =
    shownPreset(prefs, now).key

/**
 * A schedule flip the screen is still crossing: the matrix the phase before
 * it showed, and when the flip happened. [durationMs] is the transition the
 * user chose.
 */
data class ScheduleTransition(
    val from: LumenMatrix,
    val startedAt: ZonedDateTime,
    val durationMs: Long
)

/**
 * The flip whose transition is still running at [now], or null outside one.
 *
 * The transition is a stretch of the clock, not an animation started by the
 * alarm: the screen at sunset plus ten minutes of a thirty-minute transition
 * is a third of the way, whether or not it was on at sunset. Played from the
 * alarm instead, it only showed to someone looking at the screen at that
 * moment, and every other look landed on one end or the other.
 *
 * The phase before the flip is read a second before it, as for the Locked
 * Boot steps, with the same light reading as now, so a dark room that keeps
 * the preset on across the flip is not a transition. Of several flips inside
 * the stretch the latest counts.
 */
fun scheduleTransitionAt(
    prefs: Preferences,
    mode: ScheduleMode,
    phase: FilterPhase,
    lightActive: Boolean,
    now: ZonedDateTime,
    durationMs: Long = prefs.transitionDurationMs
): ScheduleTransition? {
    if (durationMs <= 0L) return null
    var from = now.minus(durationMs, ChronoUnit.MILLIS)
    var flip: ZonedDateTime? = null
    for (i in 0 until MAX_FLIPS_IN_TRANSITION) {
        val next = nextScheduleFlip(prefs, mode, from)
            ?.takeIf { it.isAfter(from) && !it.isAfter(now) }
            ?: break
        flip = next
        from = next
    }
    val at = flip ?: return null
    val before = at.minusSeconds(1)
    val previous = filterPhase(prefs, mode, isActive(mode, before), lightActive, before)
    if (previous == phase) return null
    return ScheduleTransition(phaseMatrix(prefs, previous, before), at, durationMs)
}

private const val MAX_FLIPS_IN_TRANSITION = 4

/**
 * How many flips the Locked Boot mirror may carry for [mode].
 *
 * The mirror sits in device-protected storage, readable before the first
 * unlock, and it must not say where the phone is. A sunrise and a sunset for
 * the same day give the day's length and its middle, which is a latitude and
 * a longitude. One of them alone is a line across the map, so a solar
 * schedule mirrors its next flip only. Fixed times are the user's own and say
 * nothing about a place.
 *
 * A fixed schedule mirrors one day of flips: the window opening and closing,
 * and the bedtime between them when [bedtime] is set. Without the third, a
 * phone that rebooted before the window opened and stayed locked overnight
 * would keep the bedtime preset on the lock screen past the morning.
 */
fun directBootStepCount(mode: ScheduleMode, bedtime: Boolean = false): Int = when {
    mode is ScheduleMode.Solar -> 1
    bedtime -> DirectBootState.MAX_UPCOMING_STEPS
    else -> DirectBootState.MAX_UPCOMING_STEPS - 1
}

/**
 * The schedule's next flips after [now], for the Locked Boot mirror: when each
 * happens and what the screen carries from then on. A phone that reboots just
 * before a flip and stays locked past it otherwise keeps the old phase on
 * screen until the first unlock.
 *
 * The light sensor is left out. It does not run before the first unlock, and
 * a reading taken now says nothing about the room at the next flip.
 *
 * Bedtime (#32) is a flip like the window's own edges. One that lands on the
 * window's opening is a single step showing the bedtime preset, and a solar
 * schedule still mirrors one step, whichever flip comes next.
 */
fun directBootSteps(
    prefs: Preferences,
    mode: ScheduleMode,
    now: ZonedDateTime = ZonedDateTime.now(),
    count: Int = directBootStepCount(mode, bedtime = bedtimeArmed(prefs, mode)),
    next: (ScheduleMode, ZonedDateTime) -> ZonedDateTime? = { m, at -> nextScheduleFlip(prefs, m, at) }
): List<DirectBootStep> {
    val steps = ArrayList<DirectBootStep>(count)
    var from = now
    repeat(count) {
        val at = next(mode, from)?.takeIf { it.isAfter(from) } ?: return steps
        // A second in: the boundary itself still belongs to the phase before
        // it for the solar schedule (strictly after sunset is night).
        val inside = at.plusSeconds(1)
        val phase = filterPhase(prefs, mode, isActive(mode, inside), lightActive = false, now = inside)
        val matrix = phaseMatrix(prefs, phase, inside)
        steps += DirectBootStep(
            atEpochMs = at.toInstant().toEpochMilli(),
            active = phase != FilterPhase.OFF,
            matrix = matrix.toDto(),
            amoledBlackClamp = matrix.amoledClamp
        )
        from = at
    }
    return steps
}

/**
 * Remembers the phase the service last applied, so the hand-over between the
 * day filter and the preset fades like an off to on flip. To the apply gate
 * that hand-over is one active target replacing another, which a slider drag
 * also is, and a slider drag must not fade.
 *
 * The first phase a service instance sees counts as a change. A fresh service
 * has nothing on screen and the gate fades or snaps it in as usual, but one
 * that restored a tint before the first unlock has, and that restored phase
 * can be stale by the time the user unlocks: a reboot at 19:59 restores the
 * day filter, and an unlock at 20:05 has to fade into the preset, not jump.
 */
internal class FilterPhaseTracker {
    private val last = AtomicReference<FilterPhase?>(null)

    fun changedTo(phase: FilterPhase): Boolean = last.getAndSet(phase) != phase
}

/**
 * Whether the filter should be on.
 *
 * The Off preset and the Always off schedule are the user saying "not now".
 * The light sensor is an extra trigger for an ordinary schedule, never a way
 * to overrule either of those: a user who picks Off and walks into a dark room
 * should not have the screen tint itself.
 */
fun shouldFilterBeActive(
    prefs: Preferences,
    scheduleActive: Boolean,
    lightActive: Boolean
): Boolean {
    val explicitStandby = prefs.activePresetKey == Preferences.OFF_PRESET_KEY ||
        prefs.schedule.mode == ScheduleModeDto.AlwaysOff
    return !explicitStandby && (scheduleActive || lightActive)
}
