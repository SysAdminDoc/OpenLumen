package com.openlumen.viewmodel

import android.net.Uri
import com.openlumen.engine.DriverProbe
import com.openlumen.prefs.EngineKindDto
import com.openlumen.prefs.NamedProfile
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesRecovery
import com.openlumen.prefs.ScheduleModeDto
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * State and actions consumed by the production screens.
 *
 * Keeping the screen boundary smaller than the Android/Hilt ViewModel lets
 * screenshot and preview harnesses supply deterministic state without
 * constructing DataStore, sensors, or system activity launchers.
 */
interface OpenLumenScreenModel {
    val state: StateFlow<Preferences>
    val preferenceRecovery: StateFlow<PreferencesRecovery?>
    val probes: StateFlow<List<DriverProbe.Probe>>
    val probesRefreshing: StateFlow<Boolean>
    val probeError: StateFlow<String?>
    val lux: StateFlow<Float>
    val lightSensorAvailable: StateFlow<Boolean>
    val exportResult: StateFlow<String?>

    /**
     * Why the filter would not switch on, for the screen the user is
     * looking at when it happens. Kept apart from [exportResult] because
     * that one is only collected on the About tab, so a refused service
     * start used to surface as a toast the next time the user opened
     * About, with nothing at all on Home.
     */
    val serviceStartError: StateFlow<String?>
        get() = NO_SERVICE_START_ERROR
    /**
     * Whether the stored preferences have arrived.
     *
     * DataStore is a file read, so the first frame after a cold start had
     * nothing to draw and drew the defaults: the master switch read Off and
     * every slider sat at its default before jumping to the user's values a
     * frame later. A screen that has nothing to show yet should say so.
     *
     * Defaults to true, so a preview or a screenshot harness that hands over
     * a ready set of preferences is not gated behind a state it never leaves.
     */
    val preferencesLoaded: StateFlow<Boolean>
        get() = ALWAYS_LOADED

    val pendingImport: StateFlow<OpenLumenViewModel.PendingImport?>
    val pendingPresetPack: StateFlow<OpenLumenViewModel.PendingPresetPack?>
        get() = NO_PENDING_PRESET_PACK

    fun setEnabled(enabled: Boolean)

    /** End the notification's pause now; the filter comes back at once. */
    fun endPause(): Job = Job()
    fun selectPreset(key: String): Job
    fun restorePreviousPreset(): Job
    fun saveProfileAs(name: String, replaceExisting: Boolean = false): Job
    fun renameProfile(oldName: String, newName: String): Job = Job()
    fun loadProfile(name: String): Job
    fun deleteProfile(name: String): Job
    fun restoreDeletedProfile(profile: NamedProfile): Job
    fun setScheduleMode(mode: ScheduleModeDto): Job
    fun setScheduleTimes(startH: Int, startM: Int, endH: Int, endM: Int): Job
    fun setEngine(kind: EngineKindDto): Job
    fun setIntensity(value: Float): Job
    fun setDim(value: Float): Job
    fun setAmoledBlackClamp(enabled: Boolean): Job
    fun setGrayscale(enabled: Boolean): Job
    fun setContrast(value: Float): Job
    /** Black and white points (#34), written as a pair through the shared safe range. */
    fun setLevels(blackPoint: Float, whitePoint: Float): Job = Job()
    fun setCustomRgb(r: Float, g: Float, b: Float): Job
    fun setCustomKelvin(kelvin: Int): Job
    fun setGamma(r: Float, g: Float, b: Float): Job
    fun setScheduleOffsets(sunsetMin: Int, sunriseMin: Int): Job
    fun setProgressiveIntensity(
        enabled: Boolean,
        endHour: Int,
        endMinute: Int,
        endIntensity: Float
    ): Job = Job()
    /**
     * Save a location from the dialog in one write: the coordinates, whether
     * they follow the device from now on, and, for the Solar row picked
     * before any location existed, the solar mode. Separate writes could reach
     * the store in either order, and the mode write is refused while the
     * location is missing.
     */
    fun saveLocation(
        lat: Double,
        lng: Double,
        solarTimezone: String?,
        autoLocation: Boolean,
        selectSolar: Boolean
    ): Job = Job()
    fun setDayFilter(enabled: Boolean, kelvin: Int, dim: Float): Job = Job()
    /** The day filter's preset, or null for its color temperature (#32). */
    fun setDayPreset(key: String?): Job = Job()
    /** The bedtime switch, time and preset in one write (#32). */
    fun setBedtime(enabled: Boolean, hour: Int, minute: Int, presetKey: String?): Job = Job()
    fun reconcileExactAlarmPermission(): Job
    fun setLightSensor(enabled: Boolean, threshold: Float): Job
    fun setTransitionDuration(durationMs: Long): Job
    fun refreshProbes(): Job
    fun buildDriverReport(): String
    fun exportTo(uri: Uri): Job
    fun exportCorruptPreferencesTo(uri: Uri): Job
    fun resetCorruptPreferences(): Job
    fun importFrom(uri: Uri): Job
    fun consumeExportResult()
    fun consumeServiceStartError() {}
    fun beginImportPreview(uri: Uri): Job
    fun confirmPendingImport(): Job
    fun cancelPendingImport()
    fun toggleFavorite(key: String): Job
    fun renamePreset(key: String, name: String): Job = Job()
    fun setPresetSortOrder(order: com.openlumen.prefs.PresetSortOrder): Job = Job()
    fun exportPresetPack(uri: Uri): Job = Job()
    fun beginPresetPackPreview(uri: Uri): Job = Job()
    fun confirmPendingPresetPack(): Job = Job()
    fun cancelPendingPresetPack() = Unit

    /** C250: opt in or out of the exported automation surface. */
    fun setAutomationEnabled(enabled: Boolean): Job = Job()

    /** C250: mint a fresh automation token, invalidating scripts holding the old one. */
    fun regenerateAutomationToken(): Job = Job()

    /** C253: use a pinned driver even when its probe reports unavailable. */
    fun setForcePinnedEngine(force: Boolean): Job = Job()

    /**
     * Dismiss the notice that the secure-settings driver gave a system row back
     * because something else changed it (C346).
     */
    fun dismissSecureRowsReleased(): Job = Job()

    /**
     * C254: where Shizuku stands and how the last grant through it went.
     * Defaults to "not installed", which hides nothing but disables the
     * action, so a harness that never mentions Shizuku draws the common case.
     */
    val shizuku: StateFlow<ShizukuUiState>
        get() = NO_SHIZUKU

    /**
     * C254: grant WRITE_SECURE_SETTINGS through Shizuku, asking for Shizuku's
     * own permission first when needed, then re-probe the drivers.
     */
    fun grantWithShizuku(): Job = Job()

    /** C254: read Shizuku's state again, for a screen coming back to the front. */
    fun refreshShizuku() = Unit

    /** C254: the screen has announced a successful grant. */
    fun consumeShizukuOutcome() = Unit

    /**
     * C287: whether per-app saturation can run here, whether a change is in
     * flight, and why the last one did not take. The levels themselves are in
     * [state], saved only once the system took them.
     */
    val appSaturation: StateFlow<AppSaturationUiState>
        get() = NO_APP_SATURATION

    /** C287: set one app's saturation, adding it to the list if it is new. */
    fun setAppSaturation(packageName: String, level: Int): Job = Job()

    /** C287: give one app its full color back and take it off the list. */
    fun removeAppSaturation(packageName: String): Job = Job()

    /**
     * #19: the screen's fastest rate and whether the refresh hold can run.
     * Defaults to unknown, which hides the switch.
     */
    val refreshRate: StateFlow<RefreshRateUiState>
        get() = NO_REFRESH_RATE

    /** #19: read the display and the overlay permission again, for a screen coming back. */
    fun readRefreshRate() = Unit

    /** #19: ask Android to keep the screen at its fastest rate while the filter is on. */
    fun setKeepTopRefreshRate(keep: Boolean): Job = Job()

    companion object {
        // Shared and permanently empty. `get() = MutableStateFlow(null)` handed
        // out a new flow on every read, so anything collecting one of these in
        // composition re-subscribed on every recomposition and never saw the
        // same instance twice (C334).
        private val NO_SERVICE_START_ERROR: StateFlow<String?> = MutableStateFlow(null)
        private val NO_PENDING_PRESET_PACK: StateFlow<OpenLumenViewModel.PendingPresetPack?> =
            MutableStateFlow(null)
        private val ALWAYS_LOADED: StateFlow<Boolean> = MutableStateFlow(true)
        private val NO_SHIZUKU: StateFlow<ShizukuUiState> = MutableStateFlow(ShizukuUiState())
        private val NO_APP_SATURATION: StateFlow<AppSaturationUiState> =
            MutableStateFlow(AppSaturationUiState())
        private val NO_REFRESH_RATE: StateFlow<RefreshRateUiState> = MutableStateFlow(RefreshRateUiState())
    }
}
