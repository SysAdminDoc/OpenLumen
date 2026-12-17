package com.openlumen.prefs

import kotlinx.serialization.Serializable

/**
 * Frozen snapshot of the user-tunable fields of [Preferences], used as the
 * payload of a [NamedProfile]. Tied to roadmap candidate **C31** (Named
 * profile library).
 *
 * Excludes runtime state — `enabled`, `firstRunComplete`,
 * `previousPresetKey`, and `schemaVersion`. Importing a profile must never
 * silently flip the filter on or change the schema-version marker.
 */
@Serializable
data class ProfileSnapshot(
    val activePresetKey: String,
    val customMatrix: MatrixDto,
    val presetIntensity: Float,
    val dim: Float,
    val schedule: ScheduleDto,
    val engine: EngineKindDto,
    val lightSensorEnabled: Boolean,
    val lightSensorLuxThreshold: Float,
    val favoritePresetKeys: List<String>,
    val transitionDurationMs: Long,
    val contrast: Float = 1.0f,
    val amoledBlackClamp: Boolean = false,
    val grayscale: Boolean = false,
    val blackPoint: Float = 0f,
    val whitePoint: Float = 1f
)

@Serializable
data class NamedProfile(
    val name: String,
    val snapshot: ProfileSnapshot,
    /** Last save/load time used by the optional recency sort. */
    val lastUsedAtEpochMs: Long = 0L
)

@Serializable
enum class PresetSortOrder { Alphabetical, Recent }

/** Portable preset-only payload. It deliberately excludes runtime settings. */
@Serializable
data class PresetPack(
    val format: String = FORMAT,
    val version: Int = CURRENT_VERSION,
    val profiles: List<NamedProfile> = emptyList(),
    val presetNameOverrides: Map<String, String> = emptyMap()
) {
    companion object {
        const val FORMAT: String = "openlumen-preset-pack"
        const val CURRENT_VERSION: Int = 1

        fun from(preferences: Preferences): PresetPack = PresetPack(
            profiles = preferences.savedProfiles,
            presetNameOverrides = preferences.presetNameOverrides
        )
    }
}

/** Serializable mirror of LumenMatrix (core-engine has no kotlinx-serialization dep). */
@Serializable
data class MatrixDto(
    val r: Float = 1f,
    val g: Float = 1f,
    val b: Float = 1f,
    val biasR: Float = 0f,
    val biasG: Float = 0f,
    val biasB: Float = 0f,
    val dim: Float = 0f,
    val gammaR: Float = 1f,
    val gammaG: Float = 1f,
    val gammaB: Float = 1f,
    val hasColorMatrix: Boolean = false,
    val matrixRr: Float = 1f,
    val matrixRg: Float = 0f,
    val matrixRb: Float = 0f,
    val matrixGr: Float = 0f,
    val matrixGg: Float = 1f,
    val matrixGb: Float = 0f,
    val matrixBr: Float = 0f,
    val matrixBg: Float = 0f,
    val matrixBb: Float = 1f,
    /**
     * [com.openlumen.engine.LumenMatrix.matrixOffsetR] and its two siblings.
     * The direct-boot mirror needs them: Smart Dark without its offset would
     * restore as a black screen.
     */
    val matrixOffsetR: Float = 0f,
    val matrixOffsetG: Float = 0f,
    val matrixOffsetB: Float = 0f,
    /**
     * Name of the system colour-correction mode the matrix names, or null for
     * none. Carried as a string rather than the engine enum because core-prefs
     * does not depend on core-engine, and so that a mode written by a newer
     * build degrades to none instead of failing the whole decode.
     */
    val daltonizer: String? = null,
    /** [com.openlumen.engine.LumenMatrix.desaturation]; zero for every stored preset. */
    val desaturation: Float = 0f,
    /** [com.openlumen.engine.LumenMatrix.blackPoint], so the direct-boot mirror keeps levels. */
    val blackPoint: Float = 0f,
    val whitePoint: Float = 1f
)

@Serializable
data class ScheduleDto(
    val mode: ScheduleModeDto = ScheduleModeDto.AlwaysOff,
    val startHour: Int = 22,
    val startMinute: Int = 0,
    val endHour: Int = 7,
    val endMinute: Int = 0,
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** IANA zone selected with a bundled city; null follows the device zone. */
    val solarTimezone: String? = null,
    val sunsetOffsetMin: Int = 0,
    val sunriseOffsetMin: Int = 0,

    /**
     * Deepen the filter across the evening rather than arriving at full
     * strength when the schedule opens.
     *
     * Off by default, and additive with defaults, so an existing schedule
     * decodes unchanged and keeps the single fade it already had.
     */
    val progressiveIntensity: Boolean = false,

    /** When the ramp reaches [progressiveEndIntensity]. Usually after midnight. */
    val progressiveEndHour: Int = 1,
    val progressiveEndMinute: Int = 0,

    /** Where the ramp ends. The start is the preset's own intensity. */
    val progressiveEndIntensity: Float = 1f,

    /**
     * Refresh [latitude]/[longitude] from coarse device location when the app
     * is opened. Picking a city or typing coordinates turns it off, so a
     * manual choice is never overwritten.
     */
    val autoLocation: Boolean = false,

    /** When the automatic location was last confirmed; 0 for never. */
    val locationFixAtMs: Long = 0L,

    /**
     * The device timezone when the location was saved. A later timezone
     * change is the one cheap signal that the user travelled; null for a
     * location saved before this was recorded.
     */
    val locationZoneId: String? = null,

    /**
     * Keep a lighter filter outside the schedule window instead of none, so
     * the evening preset takes over at the window and [dayKelvin] holds the
     * rest of the day.
     *
     * Off by default and additive with defaults, like the ramp above, so an
     * existing schedule decodes unchanged.
     */
    val dayFilter: Boolean = false,
    val dayKelvin: Int = DEFAULT_DAY_KELVIN,
    val dayDim: Float = 0f,

    /**
     * A preset for the day filter instead of [dayKelvin] (#32). Null keeps
     * the plain colour temperature. A key that no longer names a preset reads
     * as null, so the day falls back to the temperature rather than to nothing.
     */
    val dayPresetKey: String? = null,

    /**
     * Switch to [bedtimePresetKey] from [bedtimeHour]:[bedtimeMinute] until
     * the schedule window closes (#32). Only the fixed and solar schedules
     * have a window it can sit inside, and a time outside the window never
     * shows. Additive with defaults, so an existing schedule decodes unchanged.
     */
    val bedtimeFilter: Boolean = false,
    val bedtimeHour: Int = 23,
    val bedtimeMinute: Int = 0,
    val bedtimePresetKey: String? = null
) {
    companion object {
        const val DEFAULT_DAY_KELVIN = 4000
        const val DAY_KELVIN_MIN = 2500
        const val DAY_KELVIN_MAX = 6500
        const val DAY_DIM_MAX = 0.95f
    }
}

@Serializable
enum class ScheduleModeDto { AlwaysOn, AlwaysOff, FixedTime, Solar, UntilNextAlarm }

@Serializable
enum class EngineKindDto { Auto, ColorDisplayManager, SurfaceFlinger, Kcal, Overlay }

/**
 * Single persisted preferences blob. See [PreferencesStore] for the read/write path.
 *
 * Schema versioning (tied to roadmap candidate C29):
 * - [schemaVersion] is the canonical version of the on-disk layout.
 * - Bump [Preferences.CURRENT_SCHEMA_VERSION] when a field's *interpretation*
 *   changes — adding a field with a default does NOT require a bump because
 *   `ignoreUnknownKeys = true` plus Kotlin defaults already handle additive
 *   evolution.
 * - When you bump, add a migration entry to [PreferencesMigrations]. The
 *   `[PreferencesStore]` runs migrations on every read AND every import.
 *
 * Favorites (tied to roadmap candidate C15):
 * - [favoritePresetKeys] is the user-marked list of preset keys to surface in
 *   command surfaces (notification cycle, 4x1 widget). Cardinality is bounded
 *   by the preset library size; we re-validate against [com.openlumen.engine.Presets]
 *   at use sites rather than coupling core-prefs to core-engine.
 */
@Serializable
data class Preferences(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val enabled: Boolean = false,
    val activePresetKey: String = DEFAULT_ACTIVE_PRESET_KEY,
    val customMatrix: MatrixDto = MatrixDto(r = 1f, g = 0.78f, b = 0.55f),
    /** 0.0 = identity (no shift), 1.0 = full preset strength. Lerps RGB toward 1.0. */
    val presetIntensity: Float = 1f,
    /** 0.0 = no extra dim, 0.95 = max dim (Android 12+ overlay cap). */
    val dim: Float = 0f,
    val schedule: ScheduleDto = ScheduleDto(),
    val engine: EngineKindDto = EngineKindDto.Auto,
    val lightSensorEnabled: Boolean = false,
    val lightSensorLuxThreshold: Float = 2f,
    val firstRunComplete: Boolean = false,
    val favoritePresetKeys: List<String> = DEFAULT_FAVORITES,
    /** User-selected ordering for the Presets surface. */
    val presetSortOrder: PresetSortOrder = PresetSortOrder.Alphabetical,
    /** Last-use timestamps for built-in preset keys, bounded by the store. */
    val presetUsage: Map<String, Long> = emptyMap(),
    /** Optional user labels for built-in preset keys; localized defaults remain the fallback. */
    val presetNameOverrides: Map<String, String> = emptyMap(),
    /**
     * Smooth-transition duration in milliseconds (roadmap C23/C24). 0 means
     * instant — the engine receives the new matrix in a single apply call,
     * which is the legacy behavior. Non-zero values cause the foreground
     * service to interpolate from the last-applied matrix toward the new
     * target over this duration. Clamped to `0..TRANSITION_MAX_MS`.
     */
    val transitionDurationMs: Long = 0L,
    /**
     * AMOLED true-black clamp (roadmap **C66**). Opt-in. When set, the
     * engine respects `LumenMatrix.amoledClamp` and snaps any channel
     * scalar below the panel-noise threshold to true zero. Effective on
     * the SurfaceFlinger and KCAL engines (and the CDM engine where the
     * AOSP path passes scalars through unchanged); the overlay engine
     * also benefits because its alpha is derived from the same scalars.
     */
    val amoledBlackClamp: Boolean = false,
    /**
     * Per-channel contrast multiplier (roadmap C64). 1.0 = identity, <1.0
     * compresses mid-tones, >1.0 expands them. Clamped to
     * `CONTRAST_MIN..CONTRAST_MAX`. Applied as a final transform on top of
     * the preset/custom RGB and intensity lerp — see
     * `LumenService.matrixFor()`.
     */
    val contrast: Float = 1.0f,
    /**
     * Take the screen to gray before the preset's tint, so amber stays amber
     * with the colour taken out (#32). A modifier on whatever preset is
     * active rather than a preset of its own, so it can be switched on and
     * off without losing the tint. Rendered by the SurfaceFlinger driver as a
     * matrix and by the secure-settings driver as the system's monochromacy
     * mode under Night Light; the overlay and KCAL cannot take colour out of
     * the picture and ignore it.
     */
    val grayscale: Boolean = false,
    /**
     * Black and white points (#34), the last stage after contrast and
     * everything else. Input at or under [blackPoint] shows as black, input
     * at or over [whitePoint] as white, and the range between is stretched
     * across the screen. Kept to 0..0.5 and black + 0.01..1 by
     * [com.openlumen.engine.safeLevels] on every read and write. Only the
     * SurfaceFlinger driver can show it; the others leave it out and the
     * Home screen says so.
     */
    val blackPoint: Float = 0f,
    val whitePoint: Float = 1f,
    /**
     * Previous named-preset key, tracked across user-driven preset changes so
     * the "Undo last preset change" action and the in-app
     * [PresetCycle.restorePrevious] can flip back to it. Custom matrices are
     * intentionally excluded because this key has no matching matrix snapshot.
     * Tied to roadmap candidate C14. Null means "no previous preset recorded".
     */
    val previousPresetKey: String? = null,
    /**
     * Named profile library (C31). Each entry is a (name, snapshot) pair;
     * normalized names (trimmed, case-insensitive) are unique within the
     * list and capped at [MAX_PROFILES] to keep the persisted blob bounded.
     */
    val savedProfiles: List<NamedProfile> = emptyList(),
    /**
     * Master switch for the exported automation surface (C250). Off by
     * default: a fresh install accepts no configuration commands from other
     * apps at all. `ACTION_TURN_OFF` stays reachable regardless — it is the
     * documented emergency escape hatch and can only move the filter toward
     * off.
     */
    val automationEnabled: Boolean = false,
    /**
     * Shared secret an inbound automation broadcast must present in
     * `AutomationReceiver.EXTRA_TOKEN` (C250). Blank until the user first
     * opens the automation section, which generates one.
     *
     * A broadcast receiver cannot identify its sender: `Binder.getCallingUid()`
     * returns the *receiving* app's UID because a manifest receiver runs after
     * the binder transaction has ended, and `getSentFromUid()` (API 34+) only
     * reports a real UID when the sender opts in via
     * `BroadcastOptions.setShareIdentityEnabled`, which no automation app
     * does. A shared secret is the only mechanism that works across the whole
     * supported API range while still admitting Tasker, Termux and ADB.
     */
    val automationToken: String = "",
    /**
     * Honour a pinned driver even when its probe reports unavailable (C253,
     * closed issue #16). Root-hiding setups (Magisk DenyList, Shamiko) make
     * `su` detection unreliable, and a probe that times out while the user is
     * still looking at the grant prompt reads as "no root". With this set the
     * pinned engine is used anyway, so the apply either works or reports a
     * concrete failure instead of the app silently reverting to Auto.
     *
     * Only meaningful when [engine] is not [EngineKindDto.Auto].
     */
    val forcePinnedEngine: Boolean = false,
    /**
     * `Settings.Secure` rows the secure-settings driver handed back because
     * something outside OpenLumen changed them while it held them (C346).
     *
     * Runtime state, not configuration: it records a thing that happened to
     * this device, so it is excluded from profile snapshots and from export
     * like `enabled` is. Non-empty means the Driver tab shows the notice; the
     * user dismisses it, and enabling the filter again clears it, because the
     * next apply re-takes whatever rows it needs and the old news would then
     * be describing a state that no longer exists.
     *
     * Holds activation keys only (`night_display_activated`,
     * `reduce_bright_colors_activated`, `accessibility_display_daltonizer`),
     * because a temperature moving and its flag moving are the same event to
     * a reader.
     */
    val secureRowsReleased: List<String> = emptyList(),
    /**
     * Saturation for apps the user picked, by package name, from 0 (gray) to
     * 100 (full color) (C287). The system applies it through Shizuku and
     * forgets it at every restart, so this map is what puts it back.
     *
     * Device-local like [secureRowsReleased]: the package names and the
     * Shizuku that applies them belong to this phone, so an export leaves the
     * map out and an import keeps the one already here.
     */
    val appSaturation: Map<String, Int> = emptyMap(),
    /**
     * Ask Android to keep the screen at its fastest refresh rate while the
     * filter is on (issue #19). The service holds a one-pixel, fully
     * transparent overlay window whose preferred display mode is the fastest
     * one at the current resolution.
     *
     * Device-local like [appSaturation]: the rate belongs to this phone's
     * screen and the cost lands on this phone's battery, so an export leaves
     * it off and an import keeps the value already here. Blobs saved before
     * the field existed decode as off.
     */
    val keepTopRefreshRate: Boolean = false,
    /**
     * Wall-clock time, in epoch milliseconds, until which the filter stands
     * down without switching off: the notification's pause. The schedule
     * runs on underneath and takes over again when the time passes. 0 or any
     * moment in the past means not paused.
     *
     * Device-local and short-lived: an export leaves it out and an import
     * keeps the value already here.
     */
    val pausedUntilMs: Long = 0L
) {
    /** Whether the notification's pause holds the filter off at [nowMs]. */
    fun isPausedAt(nowMs: Long): Boolean = pausedUntilMs > nowMs

    companion object {
        /**
         * Bump this when the *meaning* of an existing field changes.
         *
         * Pre-history:
         * - v0 (implicit, before C29): no `schemaVersion` field. All shipped
         *   v0.1.0–v0.4.0 builds wrote pre-v1 blobs. The migration runner
         *   treats any decoded `schemaVersion == 0` as a pre-history blob.
         * - v1 (v0.5.0+): introduced `schemaVersion` and
         *   `favoritePresetKeys`. Both have defaults, so v0 blobs upgrade
         *   transparently on the next read.
         * - v2: root driver selections from pre-recovery builds reset to Auto
         *   once so upgraded installs do not keep silently using a risky
         *   display backend. Users can still pin root drivers manually after
         *   the migration.
         * - v3 (current): the automation surface became token-authenticated
         *   and opt-in (C250). Upgrading installs land with
         *   `automationEnabled = false` and no token, so previously working
         *   third-party automation stops until the user enables it and copies
         *   the generated token. This is a deliberate breaking change to the
         *   contract in `docs/automation.md`.
         */
        const val CURRENT_SCHEMA_VERSION: Int = 3

        /** Hex characters in a generated automation token (128 bits). */
        const val AUTOMATION_TOKEN_LENGTH: Int = 32

        /** Canonical no-op preset key from the engine preset catalog. */
        const val OFF_PRESET_KEY: String = "off"

        /** Sentinel for a user-tuned matrix that is not in the built-in catalog. */
        const val CUSTOM_PRESET_KEY: String = "custom"

        /** Safe visible preset when a user turns the master switch on from Off. */
        const val DEFAULT_ACTIVE_PRESET_KEY: String = "night"

        /**
         * Default favorites for new installs: the four most-commonly-used
         * presets across competitor projects (Red Moon, Twilight, CF.Lumen).
         * Validated against [com.openlumen.engine.Presets] at use sites.
         */
        val DEFAULT_FAVORITES: List<String> = listOf("night", "amber", "red", "deep")

        /**
         * Upper bound on smooth-transition duration. 30 minutes matches the
         * longest sensible ramp for a sunset/sunrise transition and prevents
         * an imported profile from pinning the service into a multi-hour
         * interpolation loop.
         */
        const val TRANSITION_MAX_MS: Long = 30L * 60 * 1000

        /** Contrast slider bounds (C64). 0.5 = compressed, 2.0 = expanded. */
        const val CONTRAST_MIN: Float = 0.5f
        const val CONTRAST_MAX: Float = 2.0f

        /**
         * Maximum number of [NamedProfile] entries persisted. Bounds the size
         * of the JSON blob and the rendering cost of the in-app profile
         * list. Sanitize drops the tail beyond this.
         */
        const val MAX_PROFILES: Int = 32

        /** Full color for [appSaturation]: the level that leaves an app as it is. */
        const val APP_SATURATION_FULL: Int = 100

        /**
         * Most apps [appSaturation] keeps. Each one is a command through
         * Shizuku at every restart, and a hand-edited blob does not get to
         * make that list unbounded.
         */
        const val APP_SATURATION_MAX_APPS: Int = 32

        /**
         * Maximum length of a [NamedProfile.name]. Long enough for "After-
         * dinner reading, dim" and short enough that the profile list fits
         * on a phone screen.
         */
        const val MAX_PROFILE_NAME_LENGTH: Int = 48
    }
}

/**
 * Apply the user-facing master switch semantics.
 *
 * Turning the filter on from the master switch should produce a visible
 * effect immediately. This explicit action may restore a prior named preset
 * and activate an AlwaysOff schedule. It is deliberately separate from
 * [normalizedEnabledFilterState], because selecting the Off preset or the
 * AlwaysOff schedule while the service is enabled is a valid standby choice.
 */
fun Preferences.withFilterEnabled(enabled: Boolean): Preferences {
    if (!enabled) return copy(enabled = false)

    val restoredPreset = when {
        activePresetKey != Preferences.OFF_PRESET_KEY -> activePresetKey
        previousPresetKey != null &&
            previousPresetKey != Preferences.OFF_PRESET_KEY &&
            previousPresetKey != Preferences.CUSTOM_PRESET_KEY -> previousPresetKey
        else -> Preferences.DEFAULT_ACTIVE_PRESET_KEY
    }
    return copy(
        enabled = true,
        activePresetKey = restoredPreset,
        schedule = schedule.activatingForManualOn(),
        // Turning the filter back on is the user answering the notice. The
        // next apply re-takes whatever rows it needs, so a list of rows given
        // up before that would be describing a state that no longer holds
        // (C346).
        secureRowsReleased = emptyList(),
        // Switching on means now, not when a pause from before ends.
        pausedUntilMs = 0L
    )
}

fun Preferences.toggledFilterEnabled(): Preferences = withFilterEnabled(!enabled)

/**
 * Preserve explicit standby choices when preferences are emitted.
 *
 * Kept as a named compatibility seam for callers that used the old
 * normalization hook; it is now intentionally idempotent so an enabled Off
 * preset or AlwaysOff schedule is not silently rewritten.
 */
fun Preferences.normalizedEnabledFilterState(): Preferences = this

/** Record a built-in preset use for the recency sort without changing filter state. */
fun Preferences.touchPreset(key: String, nowMs: Long = System.currentTimeMillis()): Preferences =
    copy(presetUsage = presetUsage + (key to nowMs.coerceAtLeast(0L)))

private fun ScheduleDto.activatingForManualOn(): ScheduleDto =
    if (mode == ScheduleModeDto.AlwaysOff) copy(mode = ScheduleModeDto.AlwaysOn) else this
