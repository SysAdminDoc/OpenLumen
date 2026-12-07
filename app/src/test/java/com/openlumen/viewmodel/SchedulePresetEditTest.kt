package com.openlumen.viewmodel

import com.google.common.truth.Truth.assertThat
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.ScheduleDto
import com.openlumen.prefs.ScheduleModeDto
import org.junit.Test

/** Issue #32. What the day preset picker and the bedtime card write. */
class SchedulePresetEditTest {

    private val evening = Preferences(
        schedule = ScheduleDto(
            mode = ScheduleModeDto.FixedTime,
            startHour = 20,
            endHour = 7,
            dayFilter = true,
            dayKelvin = 5500
        )
    )

    @Test fun `picking a day preset keeps the color temperature for later`() {
        val preset = evening.withDayPreset("amber")

        assertThat(preset.schedule.dayPresetKey).isEqualTo("amber")
        assertThat(preset.schedule.dayKelvin).isEqualTo(5500)
        assertThat(preset.withDayPreset(null).schedule).isEqualTo(evening.schedule)
    }

    @Test fun `Off and a preset that does not exist are not stored as the day preset`() {
        assertThat(evening.withDayPreset(Preferences.OFF_PRESET_KEY).schedule.dayPresetKey).isNull()
        assertThat(evening.withDayPreset("removed-preset").schedule.dayPresetKey).isNull()
        assertThat(evening.withDayPreset(Preferences.CUSTOM_PRESET_KEY).schedule.dayPresetKey)
            .isEqualTo(Preferences.CUSTOM_PRESET_KEY)
    }

    @Test fun `bedtime lands in one write`() {
        val next = evening.withBedtime(enabled = true, hour = 23, minute = 30, presetKey = "red")

        assertThat(next.schedule.bedtimeFilter).isTrue()
        assertThat(next.schedule.bedtimeHour).isEqualTo(23)
        assertThat(next.schedule.bedtimeMinute).isEqualTo(30)
        assertThat(next.schedule.bedtimePresetKey).isEqualTo("red")
        assertThat(
            next.schedule.copy(bedtimeFilter = false, bedtimeMinute = 0, bedtimePresetKey = null)
        ).isEqualTo(evening.schedule)
    }

    @Test fun `turning bedtime off keeps its time and preset for next time`() {
        val on = evening.withBedtime(enabled = true, hour = 1, minute = 15, presetKey = "red")
        val off = on.withBedtime(enabled = false, hour = 1, minute = 15, presetKey = "red")

        assertThat(off.schedule.bedtimeFilter).isFalse()
        assertThat(off.schedule.bedtimeHour).isEqualTo(1)
        assertThat(off.schedule.bedtimeMinute).isEqualTo(15)
        assertThat(off.schedule.bedtimePresetKey).isEqualTo("red")
    }

    @Test fun `a time or preset the card cannot produce is cleaned up`() {
        val next = evening.withBedtime(enabled = true, hour = 27, minute = -5, presetKey = Preferences.OFF_PRESET_KEY)

        assertThat(next.schedule.bedtimeHour).isEqualTo(23)
        assertThat(next.schedule.bedtimeMinute).isEqualTo(0)
        assertThat(next.schedule.bedtimePresetKey).isNull()
    }
}
