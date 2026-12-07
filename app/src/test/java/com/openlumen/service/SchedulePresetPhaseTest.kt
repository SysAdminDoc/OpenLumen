package com.openlumen.service

import com.google.common.truth.Truth.assertThat
import com.openlumen.diagnostics.MatrixPreview
import com.openlumen.engine.Kelvin
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.ScheduleDto
import com.openlumen.prefs.ScheduleModeDto
import com.openlumen.prefs.effectiveMatrix
import com.openlumen.schedule.SolarCalculator
import com.openlumen.schedule.isActive
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Test

/**
 * Issue #32: a preset for the day filter, and a second preset from a bedtime
 * until the schedule window closes. Each case runs the service's own chain:
 * the persisted schedule, the window test, the phase and the matrix.
 */
class SchedulePresetPhaseTest {

    private val zone = ZoneId.of("America/New_York")

    private fun at(day: Int, hour: Int, minute: Int, second: Int = 0) =
        ZonedDateTime.of(2026, 11, day, hour, minute, second, 0, zone)

    /** Night preset from 8 PM to 7 AM, Red from 11 PM unless told otherwise. */
    private fun evening(
        bedtimeHour: Int = 23,
        bedtimeMinute: Int = 0,
        bedtimeFilter: Boolean = true,
        bedtimePresetKey: String? = "red",
        dayFilter: Boolean = false,
        mode: ScheduleModeDto = ScheduleModeDto.FixedTime
    ) = Preferences(
        enabled = true,
        activePresetKey = "night",
        presetIntensity = 0.8f,
        schedule = ScheduleDto(
            mode = mode,
            startHour = 20,
            startMinute = 0,
            endHour = 7,
            endMinute = 0,
            dayFilter = dayFilter,
            bedtimeFilter = bedtimeFilter,
            bedtimeHour = bedtimeHour,
            bedtimeMinute = bedtimeMinute,
            bedtimePresetKey = bedtimePresetKey
        )
    )

    private fun phaseAt(p: Preferences, now: ZonedDateTime, lightActive: Boolean = false): FilterPhase {
        val mode = mapScheduleMode(p.schedule, nextAlarmAt = null)
        return filterPhase(p, mode, isActive(mode, now), lightActive, now)
    }

    private fun wakeAt(p: Preferences?, now: ZonedDateTime): ZonedDateTime? =
        nextScheduleWake(p, mapScheduleMode((p ?: evening()).schedule, nextAlarmAt = null), now)

    // Bedtime on a fixed window.

    @Test fun `the evening preset shows until bedtime`() {
        assertThat(phaseAt(evening(), at(14, 20, 0))).isEqualTo(FilterPhase.NIGHT)
        assertThat(phaseAt(evening(), at(14, 22, 59, 59))).isEqualTo(FilterPhase.NIGHT)
    }

    @Test fun `the bedtime preset takes over at bedtime and stays until the window ends`() {
        val p = evening()

        assertThat(phaseAt(p, at(14, 23, 0))).isEqualTo(FilterPhase.BEDTIME)
        assertThat(phaseAt(p, at(15, 2, 0))).isEqualTo(FilterPhase.BEDTIME)
        assertThat(phaseAt(p, at(15, 6, 59, 59))).isEqualTo(FilterPhase.BEDTIME)
        assertThat(phaseAt(p, at(15, 7, 0))).isEqualTo(FilterPhase.OFF)
    }

    @Test fun `with the day filter on the morning goes to the day and the evening starts over`() {
        val p = evening(dayFilter = true)

        assertThat(phaseAt(p, at(15, 6, 59, 59))).isEqualTo(FilterPhase.BEDTIME)
        assertThat(phaseAt(p, at(15, 7, 0))).isEqualTo(FilterPhase.DAY)
        assertThat(phaseAt(p, at(15, 19, 59))).isEqualTo(FilterPhase.DAY)
        assertThat(phaseAt(p, at(15, 20, 0))).isEqualTo(FilterPhase.NIGHT)
    }

    @Test fun `a bedtime after midnight starts then`() {
        val p = evening(bedtimeHour = 1)

        assertThat(phaseAt(p, at(14, 23, 30))).isEqualTo(FilterPhase.NIGHT)
        assertThat(phaseAt(p, at(15, 0, 59, 59))).isEqualTo(FilterPhase.NIGHT)
        assertThat(phaseAt(p, at(15, 1, 0))).isEqualTo(FilterPhase.BEDTIME)
        assertThat(phaseAt(p, at(15, 6, 30))).isEqualTo(FilterPhase.BEDTIME)
    }

    @Test fun `a bedtime outside the window never shows`() {
        val p = evening(bedtimeHour = 12)

        for (now in listOf(at(14, 20, 0), at(14, 23, 30), at(15, 6, 59))) {
            assertThat(phaseAt(p, now)).isEqualTo(FilterPhase.NIGHT)
        }
        assertThat(phaseAt(p, at(15, 12, 30))).isEqualTo(FilterPhase.OFF)
        assertThat(bedtimeFitsSchedule(p, at(14, 21, 0))).isFalse()
        assertThat(bedtimeFitsSchedule(evening(), at(14, 21, 0))).isTrue()
        assertThat(bedtimeFitsSchedule(evening(bedtimeHour = 1), at(14, 12, 0))).isTrue()
    }

    @Test fun `bedtime switched off or without a usable preset stays on the evening preset`() {
        val noBedtime = listOf(
            evening(bedtimeFilter = false),
            evening(bedtimePresetKey = null),
            evening(bedtimePresetKey = Preferences.OFF_PRESET_KEY),
            evening(bedtimePresetKey = "removed-preset")
        )

        for (p in noBedtime) {
            assertThat(phaseAt(p, at(14, 23, 30))).isEqualTo(FilterPhase.NIGHT)
            assertThat(phaseAt(p, at(15, 3, 0))).isEqualTo(FilterPhase.NIGHT)
        }
    }

    @Test fun `the light sensor during the day brings the evening preset, not bedtime`() {
        assertThat(phaseAt(evening(), at(15, 14, 0), lightActive = true)).isEqualTo(FilterPhase.NIGHT)
    }

    @Test fun `schedules without an opening moment have no bedtime`() {
        for (mode in listOf(ScheduleModeDto.AlwaysOn, ScheduleModeDto.UntilNextAlarm)) {
            assertThat(phaseAt(evening(mode = mode), at(14, 23, 30))).isEqualTo(FilterPhase.NIGHT)
            assertThat(bedtimeFitsSchedule(evening(mode = mode), at(14, 21, 0))).isFalse()
        }
    }

    @Test fun `the Off preset keeps bedtime off too`() {
        val p = evening().copy(activePresetKey = Preferences.OFF_PRESET_KEY)

        assertThat(phaseAt(p, at(14, 23, 30))).isEqualTo(FilterPhase.OFF)
    }

    // Bedtime on a solar window.

    private val lat = 40.71
    private val lng = -74.01

    private fun solar(bedtimeHour: Int, bedtimeMinute: Int = 0): Preferences {
        val p = evening(bedtimeHour = bedtimeHour, bedtimeMinute = bedtimeMinute, mode = ScheduleModeDto.Solar)
        return p.copy(schedule = p.schedule.copy(latitude = lat, longitude = lng))
    }

    private fun sun(day: Int) = SolarCalculator.computeTimes(at(day, 0, 0).toLocalDate(), lat, lng, zone)

    @Test fun `a solar schedule switches at bedtime and ends at sunrise`() {
        val p = solar(bedtimeHour = 23)
        val sunrise = sun(15).sunrise

        assertThat(phaseAt(p, at(14, 22, 59))).isEqualTo(FilterPhase.NIGHT)
        assertThat(phaseAt(p, at(14, 23, 0))).isEqualTo(FilterPhase.BEDTIME)
        assertThat(phaseAt(p, sunrise.minusMinutes(1))).isEqualTo(FilterPhase.BEDTIME)
        assertThat(phaseAt(p, sunrise.plusMinutes(1))).isEqualTo(FilterPhase.OFF)
        assertThat(wakeAt(p, at(14, 20, 0))).isEqualTo(at(14, 23, 0))
    }

    @Test fun `a solar bedtime before sunset never shows`() {
        val sunset = sun(14).sunset
        val early = sunset.minusMinutes(30)
        val p = solar(early.hour, early.minute)

        assertThat(phaseAt(p, sunset.plusMinutes(1))).isEqualTo(FilterPhase.NIGHT)
        assertThat(phaseAt(p, at(14, 23, 0))).isEqualTo(FilterPhase.NIGHT)
        assertThat(bedtimeFitsSchedule(p, at(14, 12, 0))).isFalse()
    }

    @Test fun `a solar bedtime on the sunset minute starts with the window`() {
        // Sunset falls on a second; a bedtime picked on its minute should not
        // wait for the next evening.
        val sunset = sun(14).sunset
        val p = solar(sunset.hour, sunset.minute)

        assertThat(phaseAt(p, sunset.plusSeconds(1))).isEqualTo(FilterPhase.BEDTIME)
    }

    // What each phase puts on screen.

    @Test fun `bedtime shows the bedtime preset through the evening pipeline`() {
        val p = evening().copy(dim = 0.2f, contrast = 1.2f)

        assertThat(phaseMatrix(p, FilterPhase.BEDTIME, at(14, 23, 30)))
            .isEqualTo(p.copy(activePresetKey = "red").effectiveMatrix())
        assertThat(phaseMatrix(p, FilterPhase.NIGHT, at(14, 22, 30))).isEqualTo(p.effectiveMatrix())
    }

    @Test fun `the progressive ramp carries on through bedtime`() {
        val base = evening()
        val p = base.copy(
            schedule = base.schedule.copy(
                progressiveIntensity = true,
                progressiveEndHour = 1,
                progressiveEndMinute = 0,
                progressiveEndIntensity = 0.2f
            )
        )
        val now = at(15, 0, 0)
        val ramped = MatrixPreview.matrixFor(p.copy(activePresetKey = "red"), now)

        assertThat(phaseMatrix(p, FilterPhase.BEDTIME, now)).isEqualTo(ramped)
        assertThat(ramped).isNotEqualTo(p.copy(activePresetKey = "red").effectiveMatrix())
    }

    @Test fun `a day preset shows through the same pipeline with the day dim`() {
        val base = evening(dayFilter = true)
        val p = base.copy(dim = 0.4f, schedule = base.schedule.copy(dayDim = 0.25f, dayPresetKey = "amber"))
        val noon = at(15, 12, 0)

        assertThat(phaseAt(p, noon)).isEqualTo(FilterPhase.DAY)
        assertThat(phaseMatrix(p, FilterPhase.DAY, noon))
            .isEqualTo(p.copy(activePresetKey = "amber", dim = 0.25f).effectiveMatrix())
        assertThat(dayFilterTarget(p)).isEqualTo(phaseMatrix(p, FilterPhase.DAY, noon))
    }

    @Test fun `without a day preset the day is the color temperature as before`() {
        val base = evening(dayFilter = true)
        val p = base.copy(schedule = base.schedule.copy(dayKelvin = 5500, dayDim = 0.25f))
        val rgb = Kelvin.toRgb(5500)

        val m = phaseMatrix(p, FilterPhase.DAY, at(15, 12, 0))

        assertThat(m.r).isWithin(1e-4f).of(rgb.r)
        assertThat(m.g).isWithin(1e-4f).of(rgb.g)
        assertThat(m.b).isWithin(1e-4f).of(rgb.b)
        assertThat(m.dim).isEqualTo(0.25f)
    }

    // When the service wakes up.

    @Test fun `the alarm wakes at bedtime when it is the next flip`() {
        val p = evening()

        assertThat(wakeAt(p, at(14, 21, 0))).isEqualTo(at(14, 23, 0))
        assertThat(wakeAt(p, at(14, 23, 0))).isEqualTo(at(15, 7, 0))
        assertThat(wakeAt(p, at(15, 12, 0))).isEqualTo(at(15, 20, 0))
        assertThat(wakeAt(evening(bedtimeHour = 1), at(14, 23, 0))).isEqualTo(at(15, 1, 0))
    }

    @Test fun `without a bedtime the alarm keeps the flips it had`() {
        assertThat(wakeAt(evening(bedtimeFilter = false), at(14, 21, 0))).isEqualTo(at(15, 7, 0))
        assertThat(wakeAt(null, at(14, 21, 0))).isEqualTo(at(15, 7, 0))
        assertThat(wakeAt(evening(bedtimeHour = 12), at(14, 21, 0))).isEqualTo(at(15, 7, 0))
        assertThat(wakeAt(evening(bedtimeHour = 12), at(15, 8, 0))).isEqualTo(at(15, 20, 0))
    }

    @Test fun `after a timezone change the bedtime alarm follows the phone's clock`() {
        // The clock receiver re-runs the reschedule, which asks again with the
        // phone's new zone: bedtime is a wall-clock time there too.
        val la = ZoneId.of("America/Los_Angeles")
        val p = evening()

        assertThat(wakeAt(p, at(14, 21, 0).withZoneSameInstant(la)))
            .isEqualTo(ZonedDateTime.of(2026, 11, 14, 20, 0, 0, 0, la))
        assertThat(wakeAt(p, ZonedDateTime.of(2026, 11, 14, 21, 0, 0, 0, la)))
            .isEqualTo(ZonedDateTime.of(2026, 11, 14, 23, 0, 0, 0, la))
    }

    // The name the Quick Settings tiles show.

    @Test fun `the tiles name the preset the schedule has on screen`() {
        val p = evening(dayFilter = true).let { it.copy(schedule = it.schedule.copy(dayPresetKey = "amber")) }

        assertThat(shownPresetKey(p, at(14, 21, 0))).isEqualTo("night")
        assertThat(shownPresetKey(p, at(14, 23, 0))).isEqualTo("red")
        assertThat(shownPresetKey(p, at(15, 6, 59))).isEqualTo("red")
        assertThat(shownPresetKey(p, at(15, 12, 0))).isEqualTo("amber")
    }

    @Test fun `the tiles keep the user's preset when the schedule shows no other`() {
        // A day filter set by temperature has no preset to name.
        assertThat(shownPresetKey(evening(dayFilter = true), at(15, 12, 0))).isEqualTo("night")
        // Bedtime switched off, or pointing at a preset that is gone.
        assertThat(shownPresetKey(evening(bedtimeFilter = false), at(14, 23, 30))).isEqualTo("night")
        assertThat(shownPresetKey(evening(bedtimePresetKey = "no-such-preset"), at(14, 23, 30))).isEqualTo("night")
        // Always on has no evening to split.
        assertThat(shownPresetKey(evening(mode = ScheduleModeDto.AlwaysOn), at(14, 23, 30))).isEqualTo("night")
    }

    // Home's header says why another preset is showing (#32).

    @Test fun `the header learns whether the day or bedtime preset is showing`() {
        val p = evening(dayFilter = true).let { it.copy(schedule = it.schedule.copy(dayPresetKey = "amber")) }

        assertThat(shownPreset(p, at(14, 21, 0))).isEqualTo(ShownPreset("night", ShownPresetSource.OWN))
        assertThat(shownPreset(p, at(14, 23, 0))).isEqualTo(ShownPreset("red", ShownPresetSource.BEDTIME))
        assertThat(shownPreset(p, at(15, 12, 0))).isEqualTo(ShownPreset("amber", ShownPresetSource.DAY))
        // A day filter set by temperature names no preset, so the header keeps the user's.
        assertThat(shownPreset(evening(dayFilter = true), at(15, 12, 0)))
            .isEqualTo(ShownPreset("night", ShownPresetSource.OWN))
    }

    @Test fun `with the light sensor on the day keeps the user's preset name`() {
        // The sensor can bring the user's preset on at noon, and a tile has no
        // reading to tell which of the two is showing.
        val p = evening(dayFilter = true).let {
            it.copy(lightSensorEnabled = true, schedule = it.schedule.copy(dayPresetKey = "amber"))
        }

        assertThat(shownPresetKey(p, at(15, 12, 0))).isEqualTo("night")
        assertThat(shownPresetKey(p, at(14, 23, 0))).isEqualTo("red")
    }
}
