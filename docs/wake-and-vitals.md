# Wake, Alarm, and Vitals Audit

> Tied to roadmap candidate **C54** (Wake/alarm/battery audit).

OpenLumen is a long-running foreground service. Android's vitals framework treats long-running services as high-suspicion by default, so we document here exactly what wakes the device, when, and why. That's for our own discipline, and so a paranoid user (or F-Droid reviewer) can audit it.

## Foreground-service starts and the Android 15 rule

Android 15 narrowed the `SYSTEM_ALERT_WINDOW` exemption. An app targeting SDK 35 that relies on it to start a foreground service from the background needs the permission **and** an already-visible `TYPE_APPLICATION_OVERLAY` window, or `startForegroundService` throws `ForegroundServiceStartNotAllowedException`.

OpenLumen holds `SYSTEM_ALERT_WINDOW`, targets SDK 35, and doesn't rely on that exemption. `LumenService.onCreate` calls `startInForeground()` before any engine is chosen, and the overlay window is installed later, inside `EngineController.ensureEngineFor`. So at the moment of every start there's no overlay window, and there doesn't need to be, because each caller is covered by a different exemption.

Every call site names the one it's relying on, as `LumenServiceStarter.Exemption`, and the value goes into the diagnostics log with the start. A refused start records the same thing, so a user's driver report says which exemption failed rather than only that something did.

| Start path | Exemption | Why it holds |
|---|---|---|
| `MainActivity` recovery | `USER_INTERACTION` | The activity is in the foreground. |
| `LumenTileService.onClick`, `FilterActionTileService.onClick` | `USER_INTERACTION` | The user tapped the tile (the main one, Grayscale, or a preset tile). |
| `WidgetActionReceiver` | `USER_INTERACTION` | The user tapped the widget, and the platform exempts widget interaction. |
| `ShortcutActivity` | `USER_INTERACTION` | A launcher shortcut starts an activity of ours first. |
| `BootReceiver`, `LockedBootReceiver` | `BOOT` | `BOOT_COMPLETED` and `LOCKED_BOOT_COMPLETED` are exempt. |
| `ScheduleAlarmReceiver` | `EXACT_ALARM` | The transition fires from `setExactAndAllowWhileIdle` with the exact-alarm permission held. |
| `ScheduleClockChangeReceiver`, `ExactAlarmPermissionReceiver` | `NONE` | These feel like they should be exempt and aren't. Android exempts boot, package replaced, timezone, time set and locale. The date change, the next-alarm-clock change and the exact-alarm permission change are none of those. |
| `AutomationReceiver` | `NONE` | Driven by other apps and by adb, from the background, with nothing exempting it. |

The last row is the honest one. An automation start can be refused, and that's why `AutomationReceiver` clears the display itself when the service won't come up, and why `TURN_OFF` never depends on the service at all.

`BlockedForegroundStartRecovery` handles the case where a start we expected to be exempt is refused anyway. The preference stays as the user set it while a visible activity obtains what is missing and retries.

## What never wakes the device

- **The schedule's `nextTransition` clock.** Even though we use `AlarmManager.setExactAndAllowWhileIdle()`, the transitions fire twice a day (sunset + sunrise, or two fixed-time boundaries), plus one at bedtime when a bedtime preset is set. Wake count is bounded by the schedule mode, not by app behavior.
- **The light sensor.** When the ambient-light trigger is enabled, the service registers a `SensorManager.SENSOR_DELAY_NORMAL` listener (~5 Hz), but only while both `enabled` and `lightSensorEnabled` are true. The listener runs in the app's process. It doesn't hold a separate wake lock, and the sensor framework batches readings.
- **Preference changes.** `PreferencesStore.flow` is collected in the service via a normal coroutine, and there's no scheduler involved. A preference write fires an emission immediately, not via an alarm.
- **The QS tile / widget / notification button.** All of these route through `Intent` start-service calls. They don't hold wake locks.
- **The crash logger.** It writes to a local file on the uncaught-exception thread, with no alarms and no wake locks.

## What does (legitimately) wake the device

- **Schedule transitions** via `AlarmManager.setExactAndAllowWhileIdle()`. One alarm per pending transition, replaced each time the transition is recomputed. A fixed-time schedule fires twice in 24h, and a solar schedule fires twice in 24h (sunset + sunrise). A bedtime preset adds one more alarm a night at its start time. An `AlwaysOn` / `AlwaysOff` schedule fires zero times.
- **Boot completion** wakes the boot receiver, which decides whether to start the service. It fires once per device boot.
- **Smooth-transition ramps** while the device is awake. The ramp runs on `lifecycleScope`, which is the service's own scope. It doesn't register an alarm and doesn't hold a wake lock.

## Why we use `setExactAndAllowWhileIdle` (not just `set`)

A schedule that flips the filter at 22:00 should flip at 22:00, not "sometime in the next Doze maintenance window". Color tinting for sleep hygiene loses value if the transition slips 30 minutes.

But `SCHEDULE_EXACT_ALARM` was demoted to a runtime permission in Android 12, and we handle the demotion gracefully:

```kotlin
try {
    if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
        am.setAndAllowWhileIdle(RTC_WAKEUP, triggerMs, pi)
    } else {
        am.setExactAndAllowWhileIdle(RTC_WAKEUP, triggerMs, pi)
    }
} catch (e: SecurityException) {
    // Some OEMs revoke the exact-alarm grant after install.
    am.setAndAllowWhileIdle(RTC_WAKEUP, triggerMs, pi)
}
```

The inexact path can slip up to the Doze maintenance window (it varies by Android version and is typically tens of minutes). That's documented as expected behavior in `docs/troubleshooting.md`.

## Battery cost

Categorized by Android vitals' own framing:

| Vital | OpenLumen contribution | Why |
|---|---|---|
| Background wake-ups | Bounded by schedule (0 to 2/day) | Only schedule alarms, no polling |
| Wake locks | None held directly | The foreground notification keeps the service alive, not a wake lock |
| Mobile network use | Zero | No INTERNET permission |
| Stuck wake-locks | None held | See above |
| Frozen frames / slow rendering | Compose UI only | No custom drawing, no SurfaceView animation |
| ANRs | Service callbacks have bounded execution time | `applyMutex.withLock {}` and `withTimeoutOrNull(2000)` on engine clear |

We don't collect actual battery telemetry, since there's no INTERNET permission. If a contributor reports drain, the right path is:

1. Open Settings → Battery → see the OpenLumen attribution.
2. Compare across a session with and without the filter enabled.
3. Capture `adb shell dumpsys batterystats com.openlumen` if you have ADB available.
4. File an issue with the device fingerprint and the dumpsys excerpt.

## How to audit independently

```bash
# What alarms does OpenLumen own?
adb shell dumpsys alarm | grep -A 10 com.openlumen

# Sensors registered?
adb shell dumpsys sensorservice | grep -B 2 -A 10 OpenLumen

# Foreground service state?
adb shell dumpsys activity services com.openlumen

# Wake locks held?
adb shell dumpsys power | grep -A 3 PARTIAL_WAKE_LOCK
```

You should see:
- At most one pending alarm (the schedule's next transition).
- A registered light sensor listener if and only if the ambient trigger is enabled.
- A single `LumenService` entry running in the foreground.
- Zero `PARTIAL_WAKE_LOCK` entries attributed to `com.openlumen`.

If you see anything different, it's a bug. File it.

## Boot-restore validation rows (C106)

Android 14+ blocks `BOOT_COMPLETED` receivers from launching some foreground-service types. OpenLumen uses `specialUse`, which isn't in the blocked set, but every target-SDK / Android-version pass should explicitly re-check boot restore instead of assuming it works.

Run this on a release build with a normal user-unlocked boot:

1. Enable the filter and select a preset that is easy to see.
2. Reboot the device.
3. Unlock once, then confirm the foreground notification appears and the expected engine/tint is active.
4. Capture:
   ```bash
   adb shell dumpsys activity services com.openlumen
   adb shell dumpsys activity broadcasts | grep -A 10 com.openlumen
   ```
5. Add or update the matching row below and link the device-matrix row or issue that contains the driver report. Don't mark a row passed without a real device or emulator run.

| Android | Build / device | Boot restore | Evidence | Notes |
|---|---|---|---|---|
| 14 | pending | ? | pending | C106 row. Verify `specialUse` FGS start after `BOOT_COMPLETED` |
| 15 | pending | ? | pending | C106 row. Verify alongside SAW/FGS background restrictions |
| 16 | pending | ? | pending | C106 row. Verify receiver timeout behavior remains bounded |
| 17 | Emulator, CE2A.260420.051.A3, debug build | ✅ | Emulator run, 2026-11-15 | `LockedBootReceiver` started the process before unlock and the overlay filter was back in the foreground once the boot finished. An app update over a running filter brought the service back in about 2 seconds too. Not yet repeated on a phone, since the phones here aren't rebooted for tests. |

## Future work

- The ramp coroutine currently runs at a 1-second cadence by default. For long ramps (15+ min) we could reduce to 5-second cadence without visible jerk. Tracked under C99 (event-driven ambient sampling) on the roadmap.
- Direct Boot (C28/C102) adds a `LOCKED_BOOT_COMPLETED` wake fire, but only when the device-protected mirror says a tint was active, and even then only once per boot. It doesn't change the steady-state vitals story.

## WorkManager / JobScheduler policy (C107)

OpenLumen does **not** use `WorkManager` or `JobScheduler` today. Every wake source is either an `AlarmManager` schedule alarm (documented above) or a system broadcast (`BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `ACTION_SCREEN_OFF`). Foreground-service runtime quotas added in Android 16 (rev-5 source S85, S130) and their per-FGS-type budgets therefore don't apply to OpenLumen.

This is a forward-policy note. **If** the project ever adds `WorkManager` (e.g. for a periodic profile-backup task or a sysfs-availability re-probe), the integration must:

1. Tag the work request with the correct constraints (`requiresCharging`, `requiresBatteryNotLow`, etc.), and never default to "always run."
2. Use `WorkRequest.setExpedited(...)` only when the work is user-visible and can't be deferred. Per Android 16 quota rules, expedited work consumes a non-renewable per-period budget, and spending it on background backup would be wrong.
3. Stay under the Android 16 quota of ~30 seconds of expedited work per app per 10-minute window. Background tint apply runs inside the existing FGS and doesn't count against this budget, but new WorkManager jobs would.
4. Surface the new wake source in this document so the audit stays accurate.

The deliberate decision today is "no WorkManager", because the FGS plus two daily AlarmManager fires is enough surface area. If a future candidate needs periodic background work (e.g. a daily SBOM refresh fetch, which we don't do because there's no INTERNET), that candidate should re-justify against this policy.

Tied to roadmap candidate **C107**.
