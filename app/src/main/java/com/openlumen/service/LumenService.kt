package com.openlumen.service

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.UserManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.openlumen.CrashLogger
import com.openlumen.MainActivity
import com.openlumen.PresetKeyResolver
import com.openlumen.R
import com.openlumen.diagnostics.DiagnosticsLog
import com.openlumen.engine.DriverProbe
import com.openlumen.engine.EngineKind
import com.openlumen.engine.LumenMatrix
import com.openlumen.prefs.DirectBootStateStore
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.prefs.toggledFilterEnabled
import com.openlumen.prefs.withBlackPoint
import com.openlumen.prefs.withFilterEnabled
import com.openlumen.prefs.withWhitePoint
import com.openlumen.schedule.AmbientLightGate
import com.openlumen.schedule.LightSensorAdapter
import com.openlumen.schedule.ScheduleMode
import com.openlumen.schedule.isActive
import com.openlumen.schedule.isValidSolarLocation
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

/**
 * Foreground service that orchestrates the active display filter. Lives as long as the
 * user has the filter enabled. The schedule's next state-flip targets this service
 * directly; [ScheduleAlarmReceiver] remains only for bounded blocked-start retries and
 * legacy alarms. The light sensor drives a Flow collector — no polling.
 *
 * IMPORTANT: We declare `foregroundServiceType="specialUse"` because Android 14+ requires
 * a typed FGS and `dataSync` / `systemExempted` are likely to be rejected on Play / F-Droid
 * review. The `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` manifest property documents the use.
 *
 * Concurrency model:
 *   - Prefs and lux are AtomicReferences so the schedule alarm / sensor callback can
 *     read the latest snapshot without coupling to the collector coroutine.
 *   - [EngineController] serializes engine `apply()` / `clear()` calls and ramp
 *     cancellation so root subprocesses and transition jobs do not race.
 *   - The prefs flow is `.conflate()`d before collection — if the user drags a slider
 *     and produces many emissions while a slow su apply is in flight, only the latest
 *     value is queued.
 */
@AndroidEntryPoint
class LumenService : LifecycleService() {

    private val tag = "OpenLumen/LumenSvc"

    @Inject lateinit var prefs: PreferencesStore
    @Inject lateinit var directBootState: DirectBootStateStore
    @Inject lateinit var probe: DriverProbe
    @Inject lateinit var lightSensor: LightSensorAdapter

    @Volatile private var preferencesObserved: Boolean = false
    private lateinit var engineController: EngineController
    private lateinit var scheduleAlarms: ScheduleAlarmOrchestrator

    /**
     * startForeground was refused and an alarm is queued to try again. This
     * instance is only stopping: it must not apply the filter, and nothing
     * it does may cancel that alarm. The shutdown sweep in onDestroy still
     * runs, so a root tint is never left behind by a service that is gone.
     */
    private var foregroundStartBlocked = false

    /** Logs the first ignored foreground start only, since every start retries it. */
    private var foregroundIgnoredLogged = false
    private lateinit var lightSubscription: LightSensorSubscription
    private lateinit var widgetBridge: WidgetBridge
    private lateinit var refreshRateHold: RefreshRateHold
    private lateinit var systemColorWatcher: SystemColorSettingsWatcher
    private val filterReassert by lazy {
        FilterReassert(
            scope = lifecycleScope,
            activeEngine = { engineController.activeEngineKind() },
            reassert = { engineController.reassertAfterSystemOverwrite() }
        )
    }
    @Volatile private var reportedSystemConflicts: Set<SystemColorConflict> = emptySet()

    /**
     * Whether the system is showing the screen in gray by itself, read when
     * the watcher registers and again on every change it reports, so an apply
     * never has to make Binder calls to find out (#32).
     */
    @Volatile private var systemGrayscaleActive = false
    private val filterPhaseTracker = FilterPhaseTracker()
    private val ambientLightGate = AmbientLightGate()
    private val directBootMirror: DirectBootMirror by lazy {
        DirectBootMirror(directBootState, tag)
    }

    /**
     * Screen-state listener. Tied to roadmap candidate C99 (event-driven
     * ambient sampling). Screen-off owns only the ambient trigger: invalidate
     * the latest lux and immediately re-evaluate, which clears a light-only
     * tint but leaves a schedule-owned tint unchanged. The OS pauses sensor
     * delivery while the display is off, so screen-on restarts collection and
     * re-evaluates the current schedule without waiting for a new sample.
     *
     * Also handles `ACTION_USER_UNLOCKED` so a service that was started
     * pre-unlock via `LockedBootReceiver` can transition to observing
     * credential-protected preferences as soon as the user unlocks the
     * device. Without this, the service would otherwise hold the
     * direct-boot mirrored matrix until the user explicitly opened the app
     * or interacted with the tile/widget.
     */
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    lightSubscription.invalidate()
                    filterReassert.cancel()
                    lifecycleScope.launch {
                        latestPrefs.get()?.let { p ->
                            val active = applyIfShouldBeActive(p)
                            updateNotification(p, active, force = true)
                        }
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    latestPrefs.get()?.let { p ->
                        lightSubscription.restart(p.enabled && p.lightSensorEnabled)
                        lifecycleScope.launch {
                            val active = applyIfShouldBeActive(p)
                            updateNotification(p, active, force = true)
                        }
                    }
                    // The apply above is dropped as a duplicate when the target
                    // did not change while the screen was off, and that is the
                    // usual case. Some screens come back without the transform.
                    filterReassert.schedule(FilterReassert.SCREEN_ON_DELAYS_MS)
                }
                Intent.ACTION_USER_UNLOCKED -> {
                    DiagnosticsLog.log(
                        this@LumenService,
                        DiagnosticsLog.Level.INFO,
                        DiagnosticsLog.Category.SERVICE,
                        "USER_UNLOCKED: transitioning to credential-protected prefs"
                    )
                    ensurePreferencesObserved()
                }
            }
        }
    }
    @Volatile private var screenStateReceiverRegistered = false

    private val latestPrefs = AtomicReference<Preferences?>(null)

    override fun onCreate() {
        super.onCreate()
        DiagnosticsLog.log(this, DiagnosticsLog.Level.INFO, DiagnosticsLog.Category.SERVICE, "onCreate")
        engineController = EngineController(
            context = this,
            probe = probe,
            prefs = prefs,
            scope = lifecycleScope,
            isUserUnlocked = ::isUserUnlocked,
            logTag = tag,
            onSecureRowsReleased = ::onSecureRowsReleased,
            systemGrayscale = { systemGrayscaleActive }
        )
        scheduleAlarms = ScheduleAlarmOrchestrator(
            context = this,
            logTag = tag,
            // The progressive ramp needs a wake-up at each of its steps, and
            // bedtime (#32) at its start. Rather than more alarms, or a ticker,
            // the one alarm this class already owns fires at whichever comes
            // first: the next schedule flip, bedtime or the next step. Waking
            // re-evaluates and reschedules, which is what the transition path
            // already does.
            nextTransitionProvider = { mode ->
                nextScheduleWake(latestPrefs.get(), mode, java.time.ZonedDateTime.now())
            }
        )
        lightSubscription = LightSensorSubscription(
            luxFlow = lightSensor::lux,
            scope = lifecycleScope,
            onLuxChanged = {
                latestPrefs.get()?.let { p ->
                    val active = applyIfShouldBeActive(p)
                    updateNotification(p, active)
                }
            },
            onUnavailable = {
                DiagnosticsLog.log(
                    this@LumenService,
                    DiagnosticsLog.Level.WARN,
                    DiagnosticsLog.Category.SENSOR,
                    "ambient sensor unavailable after bounded retry budget"
                )
                try {
                    prefs.update { current ->
                        if (current.lightSensorEnabled) {
                            current.copy(lightSensorEnabled = false)
                        } else {
                            current
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(tag, "could not disable unavailable ambient sensor: ${t.message}")
                }
            }
        )
        widgetBridge = WidgetBridge(this, tag)
        // #19: added from this context so the window lives and dies with the service.
        refreshRateHold = RefreshRateHold(this, ::isUserUnlocked)
        systemColorWatcher = SystemColorSettingsWatcher(
            resolver = contentResolver,
            handler = Handler(Looper.getMainLooper()),
            onChange = ::onSystemColorSettingsChanged
        )
        systemColorWatcher.register()
        systemGrayscaleActive = systemColorWatcher.readState().systemGrayscale
        startInForeground()
        // Observing preferences would apply the filter from a service that is
        // about to stop, and its first reschedule would cancel the retry.
        if (foregroundStartBlocked) return
        registerScreenStateReceiver()
        ensurePreferencesObserved()
        running = true
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            // USER_UNLOCKED is a protected broadcast and (like SCREEN_OFF) is
            // exempt from Android 8+ background-execution limits when received
            // via a runtime registration. Manifest-registered receivers stopped
            // getting it on modern Android, so we listen here from the service.
            addAction(Intent.ACTION_USER_UNLOCKED)
        }
        // Implicit broadcast for ACTION_SCREEN_OFF is exempt from Android 8+
        // background-execution limits, so a runtime registration here is
        // safe and the right approach (manifest-registered receivers don't
        // get screen-off on modern Android).
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(screenStateReceiver, filter)
            }
            screenStateReceiverRegistered = true
        } catch (t: Throwable) {
            Log.w(tag, "registerReceiver(SCREEN_OFF) failed: ${t.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // An instance Android left in the background asks again on every
        // start. A start made with startForegroundService has to be answered
        // with startForeground or Android kills the app 30 seconds later, and
        // opening the app is usually the start that gets through.
        if (!foregroundStartBlocked && !inForeground) startInForeground()
        if (foregroundStartBlocked) {
            // The start that created this instance still arrives after the
            // stopSelf() in onCreate. Only a turn-off is acted on, and it
            // drops the retry first so the alarm cannot switch the filter
            // back on afterwards.
            if (intent?.action == ACTION_TURN_OFF) {
                scheduleAlarms.cancelAlarm()
                lifecycleScope.launch {
                    turnOffImmediately("intent", blunt = isEmergencyTurnOff(intent))
                }
            }
            return START_NOT_STICKY
        }
        ensurePreferencesObserved()
        when (intent?.action) {
            ACTION_DIRECT_BOOT_RESTORE -> lifecycleScope.launch {
                restoreDirectBootState()
            }
            ACTION_TURN_OFF -> lifecycleScope.launch {
                turnOffImmediately("intent", blunt = isEmergencyTurnOff(intent))
            }
            ACTION_TURN_ON -> lifecycleScope.launch {
                if (isUserUnlocked()) prefs.update { it.withFilterEnabled(true) }
            }
            ACTION_TOGGLE -> lifecycleScope.launch {
                if (isUserUnlocked()) prefs.update { it.toggledFilterEnabled() }
            }
            ACTION_REEVALUATE -> lifecycleScope.launch {
                if (isUserUnlocked()) latestPrefs.get()?.let { p ->
                    val active = applyIfShouldBeActive(p)
                    // An alarm may have changed the next system alarm without
                    // changing the current filter state, so this is forced.
                    updateNotification(p, active, force = true)
                }
            }
            ACTION_CHECK_OVERLAY -> lifecycleScope.launch {
                // #19: the refresh hold needs the same permission, whatever
                // the driver.
                refreshRateHold.recheck()
                // Auto's driver can change with no setting changing: a warm
                // preset Night Light would clamp moves to the overlay once
                // "display over other apps" is granted (C364). The controller
                // re-reads only the overlay and reports whether that moved it.
                if (!isUserUnlocked()) return@launch
                val p = latestPrefs.get() ?: return@launch
                if (!p.enabled || !engineController.refreshOverlayChoice(p)) return@launch
                // The refresh may have waited on another resolve; apply what
                // the settings say now, and nothing if they say off.
                val fresh = latestPrefs.get()?.takeIf { it.enabled } ?: return@launch
                val active = applyIfShouldBeActive(fresh)
                updateNotification(fresh, active, force = true)
            }
            ACTION_RECONCILE_EXACT_ALARM -> lifecycleScope.launch {
                if (isUserUnlocked()) {
                    latestPrefs.get()?.let { p ->
                        val active = applyIfShouldBeActive(p, reconcileExactAlarmPermission = true)
                        updateNotification(p, active, force = true)
                    }
                }
            }
            ACTION_CYCLE_PRESET -> lifecycleScope.launch {
                if (!isUserUnlocked()) return@launch
                // PresetCycle.next is a no-op when favorites is empty, so
                // without this breadcrumb a user troubleshooting the shortcut
                // or an automation via the diagnostics log sees nothing happen.
                prefs.update { current ->
                    val next = com.openlumen.prefs.PresetCycle.next(
                        current,
                        PresetKeyResolver::isKnown
                    )
                    if (next === current && current.favoritePresetKeys.isEmpty()) {
                        DiagnosticsLog.log(
                            this@LumenService,
                            DiagnosticsLog.Level.INFO,
                            DiagnosticsLog.Category.PROFILE,
                            "cycle ignored: no favorites set"
                        )
                    }
                    next
                }
            }
            ACTION_SET_PRESET -> lifecycleScope.launch {
                if (!isUserUnlocked()) return@launch
                val key = intent.getStringExtra(EXTRA_PRESET_KEY)
                    ?.takeIf { it.isNotBlank() && it.length <= 64 && it.none { ch -> ch.isISOControl() } }
                // Reject keys that don't resolve to a known preset; a
                // Tasker/ADB caller passing "wrong" silently swapping
                // active preset to garbage is worse than a no-op. "custom"
                // is allowed because the in-app picker uses it as the
                // sentinel for a user-tuned RGB matrix.
                val accepted = key?.takeIf(PresetKeyResolver::isSelectable)
                if (accepted != null) {
                    prefs.update {
                        com.openlumen.prefs.PresetCycle.setActiveKey(
                            it,
                            accepted,
                            PresetKeyResolver::isKnown
                        )
                    }
                } else if (key != null) {
                    Log.w(tag, "ACTION_SET_PRESET rejected unknown key: $key")
                }
            }
            ACTION_RESTORE_PREVIOUS -> lifecycleScope.launch {
                if (isUserUnlocked()) {
                    prefs.update {
                        com.openlumen.prefs.PresetCycle.restorePrevious(
                            it,
                            PresetKeyResolver::isKnown
                        )
                    }
                }
            }
            ACTION_PAUSE -> lifecycleScope.launch {
                if (!isUserUnlocked()) return@launch
                val minutes = intent.getIntExtra(EXTRA_MINUTES, 0)
                if (minutes in 1..MAX_PAUSE_MINUTES) {
                    DiagnosticsLog.log(
                        this@LumenService,
                        DiagnosticsLog.Level.INFO,
                        DiagnosticsLog.Category.SERVICE,
                        "paused for $minutes min"
                    )
                    val until = System.currentTimeMillis() + minutes * 60_000L
                    prefs.update { it.copy(pausedUntilMs = until) }
                }
            }
            ACTION_RESUME -> lifecycleScope.launch {
                if (!isUserUnlocked()) return@launch
                prefs.update { it.copy(pausedUntilMs = 0L) }
            }
            ACTION_SET_INTENSITY -> lifecycleScope.launch {
                if (!isUserUnlocked()) return@launch
                val v = intent.getFloatExtra(EXTRA_VALUE, Float.NaN)
                if (v.isFinite()) {
                    prefs.update { it.copy(presetIntensity = v.coerceIn(0f, 1f)) }
                }
            }
            ACTION_SET_DIM -> lifecycleScope.launch {
                if (!isUserUnlocked()) return@launch
                val v = intent.getFloatExtra(EXTRA_VALUE, Float.NaN)
                if (v.isFinite()) {
                    prefs.update { it.copy(dim = v.coerceIn(0f, 0.95f)) }
                }
            }
            // #34. Same shape as dim: NaN is ignored, everything else lands on
            // the nearest safe pair, so a script cannot push the stretch past
            // 100x or invert the two points.
            ACTION_SET_BLACK_POINT -> lifecycleScope.launch {
                if (!isUserUnlocked()) return@launch
                val v = intent.getFloatExtra(EXTRA_VALUE, Float.NaN)
                if (v.isFinite()) {
                    prefs.update { it.withBlackPoint(v) }
                }
            }
            ACTION_SET_WHITE_POINT -> lifecycleScope.launch {
                if (!isUserUnlocked()) return@launch
                val v = intent.getFloatExtra(EXTRA_VALUE, Float.NaN)
                if (v.isFinite()) {
                    prefs.update { it.withWhitePoint(v) }
                }
            }
        }
        return START_STICKY
    }

    /**
     * Defensive notification-channel registration. [OpenLumenApp] also
     * registers the channel, but skips it pre-unlock (some OEM
     * `NotificationManager` calls throw before credential storage is
     * unlocked). On a `LOCKED_BOOT_COMPLETED` → service-start path the
     * channel may not exist yet by the time we hit `startForeground` —
     * Android creates a placeholder default channel which leaks a "default"
     * label into the user's notification settings. Calling
     * `createNotificationChannel` here is idempotent on the platform side
     * (re-registering the same channel ID is a no-op), so the cheap call
     * site is the right place to belt-and-suspenders the race.
     */
    private fun ensureNotificationChannelRegistered() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return@runCatching
            val channelId = getString(R.string.notif_channel_id)
            if (nm.getNotificationChannel(channelId) != null) return@runCatching
            val channel = NotificationChannel(
                channelId,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }.onFailure { Log.w(tag, "ensureNotificationChannel: ${it.message}") }
    }

    private fun startInForeground() {
        ensureNotificationChannelRegistered()
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val offIntent = PendingIntent.getService(
            this, 1,
            ordinaryTurnOffIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title_standby))
            .setContentText(getString(R.string.notif_status_standby))
            .setContentIntent(tapIntent)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.notif_action_off), offIntent)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundRefusalsInARow.set(0)
            inForeground = foregroundHonoured()
            if (!inForeground && !foregroundIgnoredLogged) {
                foregroundIgnoredLogged = true
                DiagnosticsLog.log(
                    this,
                    DiagnosticsLog.Level.WARN,
                    DiagnosticsLog.Category.SERVICE,
                    "startForeground ignored by Android; running in the background until a start lets it through"
                )
            }
        } catch (t: Throwable) {
            Log.e(tag, "startForeground failed: ${t.message}", t)
            if (LumenServiceStarter.isForegroundStartNotAllowed(t)) {
                onForegroundStartRefused()
            } else {
                // Anything else (a bad service type, a missing permission) is
                // not going to change on its own, so retrying would only loop.
                DiagnosticsLog.log(
                    this,
                    DiagnosticsLog.Level.ERROR,
                    DiagnosticsLog.Category.SERVICE,
                    "startForeground failed: ${t.javaClass.simpleName}; filter turned off"
                )
                lifecycleScope.launch {
                    runCatching { prefs.update { it.copy(enabled = false) } }
                        .onFailure { Log.w(tag, "Failed to roll back enabled state: ${it.message}") }
                }
            }
            stopSelf()
        }
    }

    /**
     * Whether Android really made this a foreground service. With the app's
     * battery use set to Restricted, startForeground returns normally and is
     * ignored (Android 17 logs "not allowed due to bg restriction"), so the
     * service runs in the background while it believes otherwise. A record
     * that isn't listed, or a query that fails, counts as foreground: the
     * list only promises the caller's own services and proves nothing when
     * it comes back empty.
     */
    @Suppress("DEPRECATION")
    private fun foregroundHonoured(): Boolean {
        val am = getSystemService(ActivityManager::class.java) ?: return true
        val me = ComponentName(this, LumenService::class.java)
        val record = runCatching { am.getRunningServices(Int.MAX_VALUE) }.getOrNull()
            ?.firstOrNull { it.service == me && it.pid == Process.myPid() }
            ?: return true
        return record.foreground
    }

    /**
     * Android 12+ refused the foreground start because the app is in the
     * background. A sticky restart after a low-memory kill lands here with
     * the user nowhere near the app, and turning the filter off then left the
     * screen unfiltered until they noticed. The switch stays on instead and
     * an alarm tries again; MainActivity also restarts it on the next visit.
     */
    private fun onForegroundStartRefused() {
        foregroundStartBlocked = true
        val refusals = foregroundRefusalsInARow.incrementAndGet()
        if (refusals > ScheduleAlarmReceiver.MAX_BLOCKED_START_RETRIES) {
            // A start the alarm itself got through and that was still
            // refused here. Waking every minute would not change that.
            DiagnosticsLog.log(
                this,
                DiagnosticsLog.Level.WARN,
                DiagnosticsLog.Category.SERVICE,
                "startForeground refused $refusals times; waiting for the app to open"
            )
            return
        }
        DiagnosticsLog.log(
            this,
            DiagnosticsLog.Level.WARN,
            DiagnosticsLog.Category.SERVICE,
            "startForeground refused; filter kept on, retry $refusals queued"
        )
        scheduleAlarms.scheduleBlockedStartRetry(
            attempt = refusals,
            delayMs = ScheduleAlarmReceiver.blockedStartRetryDelayMs(refusals - 1)
        )
    }

    private val lastNotificationActive = AtomicReference<Boolean?>(null)

    private fun updateNotification(p: Preferences, active: Boolean, force: Boolean = false) {
        if (!p.enabled) return
        if (!force && lastNotificationActive.get() == active) return
        lastNotificationActive.set(active)

        val status = getString(
            if (active) R.string.notif_status_filtering else R.string.notif_status_standby
        )
        val detail: String? = when {
            p.schedule.mode == com.openlumen.prefs.ScheduleModeDto.Solar &&
                !isValidSolarLocation(p.schedule.latitude, p.schedule.longitude) ->
                getString(R.string.notif_solar_location_required)
            p.schedule.mode == com.openlumen.prefs.ScheduleModeDto.UntilNextAlarm ->
                scheduleAlarms.nextAlarmClockAt()?.let { alarmAt ->
                    val nowMs = System.currentTimeMillis()
                    val remainMs = alarmAt.toInstant().toEpochMilli() - nowMs
                    if (remainMs > 0) {
                        val h = (remainMs / 3_600_000L).toInt()
                        val m = ((remainMs % 3_600_000L) / 60_000L).toInt()
                        getString(R.string.notif_alarm_countdown, h, m)
                    } else null
                }
            else -> null
        }
        // The separator lives in a resource: a language that does not use a
        // middle dot, or wants the parts the other way round, cannot change a
        // literal baked into the code.
        val nowMs = System.currentTimeMillis()
        val pausedUntil = p.pausedUntilMs.takeIf { p.isPausedAt(nowMs) }
        val contentText = when {
            pausedUntil != null -> getString(
                R.string.notif_status_paused,
                android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(pausedUntil))
            )
            detail == null -> status
            else -> getString(R.string.notif_status_detail, status, detail)
        }

        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val tapIntent = PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val offIntent = PendingIntent.getService(
                this, 1,
                ordinaryTurnOffIntent(this),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(
                    getString(
                        when {
                            pausedUntil != null -> R.string.notif_title_paused
                            active -> R.string.notif_title_filtering
                            else -> R.string.notif_title_standby
                        }
                    )
                )
                .setContentText(contentText)
                .setContentIntent(tapIntent)
                .setOngoing(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addPauseControls(this, pausedUntil, canPause = active)
                .addAction(0, getString(R.string.notif_action_off), offIntent)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
        }.onFailure { Log.w(tag, "notification update failed: ${it.message}") }
    }

    /**
     * Single long-lived collector on the prefs flow. `.conflate()` drops intermediate
     * emissions while the current apply is in flight, so slider drags can't queue up
     * dozens of su calls.
     *
     * Resilience: each emission is wrapped in a runCatching so a single
     * failure (engine apply throwing, widget broadcast hitting a
     * RemoteException, etc.) doesn't cancel the collector and silently
     * leave the service deaf to future prefs changes.
     */
    private fun observePreferences() {
        preferencesObserved = true
        lifecycleScope.launch {
            prefs.flow.conflate().collect { p ->
                try {
                    handlePreferenceEmission(p)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    // Don't swallow cancellation — let the lifecycleScope tear down cleanly.
                    throw cancel
                } catch (t: Throwable) {
                    Log.e(tag, "prefs emission handler crashed: ${t.message}", t)
                    DiagnosticsLog.log(
                        this@LumenService,
                        DiagnosticsLog.Level.ERROR,
                        DiagnosticsLog.Category.SERVICE,
                        "prefs handler crash: ${t.javaClass.simpleName}"
                    )
                }
            }
        }
    }

    private suspend fun handlePreferenceEmission(p: Preferences) {
        latestPrefs.set(p)
        lightSubscription.update(p.enabled && p.lightSensorEnabled)
        // #19: held whenever the filter is on, off hours included, so the
        // screen does not change speed when the schedule flips.
        refreshRateHold.setWanted(p.enabled && p.keepTopRefreshRate)
        // Nudge installed widget instances only when fields they actually
        // render have changed. A slider drag (intensity / dim / gamma /
        // contrast / schedule offsets) is invisible to both widgets and
        // would otherwise re-broadcast Glance updates per conflated
        // emission — measurable jank on lower-end devices.
        widgetBridge.maybeBroadcastRefresh(p)
        if (!p.enabled) {
            directBootMirror.mirror(p, active = false, matrix = LumenMatrix.IDENTITY)
            maybeBroadcastFilterStateChanged(p)
            clearAndStop()
            return
        }
        engineController.ensureEngineFor(p)
        val active = applyIfShouldBeActive(p)
        updateNotification(p, active, force = true)
        maybeBroadcastFilterStateChanged(p)
    }

    private data class FilterBroadcastState(
        val enabled: Boolean,
        val activePresetKey: String,
        val intensity: Float,
        val dim: Float
    )
    private val lastFilterBroadcast = AtomicReference<FilterBroadcastState?>(null)

    private fun maybeBroadcastFilterStateChanged(p: Preferences) {
        val state = FilterBroadcastState(
            enabled = p.enabled,
            activePresetKey = p.activePresetKey,
            intensity = p.presetIntensity,
            dim = p.dim
        )
        if (lastFilterBroadcast.getAndSet(state) == state) return
        runCatching {
            sendBroadcast(
                Intent(EVENT_FILTER_STATE_CHANGED).apply {
                    putExtra(EXTRA_ENABLED, state.enabled)
                    putExtra(EXTRA_ACTIVE_PRESET_KEY, state.activePresetKey)
                    putExtra(EXTRA_INTENSITY, state.intensity)
                    putExtra(EXTRA_DIM, state.dim)
                },
                automationPermission(this)
            )
        }.onFailure { Log.w(tag, "filter state broadcast failed: ${it.message}") }
    }

    private suspend fun clearAndStop() {
        engineController.hardClearOutputs("filter disabled")
        stopSelf()
    }

    private suspend fun turnOffImmediately(source: String, blunt: Boolean) {
        if (isUserUnlocked()) {
            val disabledPrefs = (latestPrefs.get() ?: Preferences()).copy(enabled = false)
            directBootMirror.mirror(disabledPrefs, active = false, matrix = LumenMatrix.IDENTITY)
            prefs.update { it.copy(enabled = false) }
        } else {
            directBootMirror.markDisabled()
            // A turn-off before the first unlock ends the mirrored steps too.
            scheduleAlarms.cancelDirectBootRestore()
        }
        engineController.hardClearOutputs("turn off from $source", blunt = blunt)
        // After the clear, not before. The mirror above is written first on
        // purpose, so a process killed mid-clear does not restore the tint on
        // the next boot; that means it cannot tell anyone the clear actually
        // happened. This can, and the automation receiver waits for it.
        TurnOffAcknowledgement.record(this)
        stopSelf()
    }

    /**
     * Filter is active when either:
     *  - The schedule is active right now (time / solar / always-on), OR
     *  - The light sensor is enabled and the latest lux reading is below threshold.
     *
     * The light sensor acts as an "additional" trigger — it can engage the filter even
     * outside the user's schedule window, useful for dark-room sessions during the day.
     *
     * Outside both, the day filter (when it is on) keeps its own temperature on
     * screen instead of identity; see [filterPhase].
     */
    private suspend fun applyIfShouldBeActive(
        p: Preferences,
        reconcileExactAlarmPermission: Boolean = false
    ): Boolean {
        val mode = mapMode(p)
        // One clock reading for the whole decision, so the window test, the
        // bedtime test and the ramp cannot straddle a minute boundary.
        val now = java.time.ZonedDateTime.now()
        val scheduleActive = isActive(mode, now)
        val luxNow = lightSubscription.currentLuxOrNegative()
        val lightActive = ambientLightGate.update(
            enabled = p.lightSensorEnabled,
            thresholdLux = p.lightSensorLuxThreshold,
            lux = luxNow
        )
        // The notification's pause stands the filter down without touching
        // the schedule, which carries on underneath and is back when it ends.
        if (p.isPausedAt(now.toInstant().toEpochMilli())) {
            return standDownForPause(p, mode, now, reconcileExactAlarmPermission)
        }
        if (p.pausedUntilMs != 0L) clearEndedPause(p.pausedUntilMs)

        val phase = filterPhase(p, mode, scheduleActive, lightActive, now)
        val shouldBeActive = phase != FilterPhase.OFF
        val matrix = phaseMatrix(p, phase, now)
        // The end of a pause is the user's own switch, so it lands at once
        // instead of taking the schedule's transition, and leaves the apply
        // below nothing to do.
        if (lastPaused.getAndSet(false)) {
            engineController.applyIfNeeded(shouldBeActive, matrix, transitionDurationMs = 0L)
        }
        // Day to evening, evening to bedtime and back are schedule transitions
        // like off to on, so they fade; the gate alone would treat them as a
        // slider move and jump.
        val phaseChanged = filterPhaseTracker.changedTo(phase)
        directBootMirror.mirror(
            p,
            active = shouldBeActive,
            matrix = matrix,
            upcoming = directBootSteps(p, mode, now)
        )
        engineController.applyIfNeeded(shouldBeActive, matrix, p.transitionDurationMs, ramp = phaseChanged)
        // Always reschedule — the next transition time depends on the current mode and clock.
        if (reconcileExactAlarmPermission) {
            scheduleAlarms.rescheduleIfExactAlarmPermissionChanged(mode)
        } else {
            scheduleAlarms.rescheduleNextTransition(mode)
        }
        return shouldBeActive
    }

    /** Whether the last decision was a pause; see [standDownForPause]. */
    private val lastPaused = AtomicBoolean(false)

    /**
     * [applyIfShouldBeActive] during a pause: nothing on the screen, at once.
     * The alarm is still set, and wakes at the end of the pause at the latest.
     */
    private suspend fun standDownForPause(
        p: Preferences,
        mode: ScheduleMode,
        now: java.time.ZonedDateTime,
        reconcileExactAlarmPermission: Boolean
    ): Boolean {
        lastPaused.set(true)
        directBootMirror.mirror(
            p,
            active = false,
            matrix = LumenMatrix.IDENTITY,
            upcoming = directBootSteps(p, mode, now)
        )
        engineController.applyIfNeeded(shouldBeActive = false, LumenMatrix.IDENTITY, transitionDurationMs = 0L)
        if (reconcileExactAlarmPermission) {
            scheduleAlarms.rescheduleIfExactAlarmPermissionChanged(mode)
        } else {
            scheduleAlarms.rescheduleNextTransition(mode)
        }
        return false
    }

    /**
     * A pause that has run out is cleared from the settings, so Home stops
     * showing it. Only the pause that ended: a new one set meanwhile stays.
     */
    private fun clearEndedPause(endedAtMs: Long) {
        lifecycleScope.launch {
            runCatching {
                prefs.update { if (it.pausedUntilMs == endedAtMs) it.copy(pausedUntilMs = 0L) else it }
            }.onFailure { Log.w(tag, "clearing an ended pause failed: ${it.message}") }
        }
    }

    /**
     * Night Light, Extra Dim or colour inversion changed. On the SurfaceFlinger
     * driver the system has just written, or is about to write, its own matrix
     * over the filter, in both directions: switching Night Light off sends
     * identity. Put the filter back once the system's write has landed.
     */
    private fun onSystemColorSettingsChanged() {
        val state = systemColorWatcher.readState()
        systemGrayscaleActive = state.systemGrayscale
        if (engineController.activeEngineKind() != EngineKind.SURFACE_FLINGER) return
        val conflicts = systemColorConflicts(engineController.activeEngineKind(), state)
        DiagnosticsLog.log(
            this,
            DiagnosticsLog.Level.WARN,
            DiagnosticsLog.Category.ENGINE,
            "system colour settings changed; conflicts=${conflicts.joinToString().ifEmpty { "none" }}"
        )
        // A Night Light schedule has not written anything yet; the Home card
        // names it, and the notification is kept for an actual overwrite.
        val fresh = conflicts - reportedSystemConflicts - SystemColorConflict.NIGHT_LIGHT_SCHEDULED
        reportedSystemConflicts = conflicts
        if (fresh.isNotEmpty()) postSystemConflictNotification()
        filterReassert.schedule(SystemColorSettingsWatcher.REASSERT_DELAYS_MS)
    }

    /**
     * Say once that a system feature started overwriting the filter. The
     * filter is already being put back, so this is low importance and leads
     * to the Home card, which names the setting and opens its screen. A
     * conflict that stays on does not repeat; one that clears and returns
     * does, because the user switched it back on.
     */
    private fun postSystemConflictNotification() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return@runCatching
            val channelId = getString(R.string.notif_conflict_channel_id)
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        getString(R.string.notif_conflict_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply { description = getString(R.string.notif_conflict_channel_desc) }
                )
            }
            val tapIntent = PendingIntent.getActivity(
                this, 3,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(this, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.notif_conflict_title))
                .setContentText(getString(R.string.notif_conflict_text))
                .setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.notif_conflict_text)))
                .setContentIntent(tapIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            nm.notify(CONFLICT_NOTIFICATION_ID, notification)
        }.onFailure { Log.w(tag, "system conflict notification: ${it.message}") }
    }

    private fun ensurePreferencesObserved() {
        if (preferencesObserved || !isUserUnlocked()) return
        CrashLogger.install(this)
        // From here the ordinary schedule alarm owns the flips.
        scheduleAlarms.cancelDirectBootRestore()
        // Before anything reads the automation surface: preferences restored
        // from another device carry that device's token, and the contract
        // everywhere else is that the token never leaves the device it was
        // minted on. On IO: both calls touch a file, and onCreate is on the
        // main thread.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                AutomationRestoreGuard.reconcile(this@LumenService, prefs)
                AutomationRestoreGuard.claimInstall(this@LumenService)
            }.onFailure { Log.w(tag, "automation restore check failed: ${it.message}") }
        }
        observePreferences()
    }

    private fun isUserUnlocked(): Boolean =
        (getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked != false

    /**
     * The secure-settings driver let go of rows something else changed (C346).
     *
     * The filter goes off rather than fighting for the rows back. The user
     * reached into system Settings, Quick Settings or another app and set the
     * value they want; it is already on screen and it is already right. Taking
     * it back on the next ramp step is the defect this exists to end, so the
     * only honest thing left is to stop claiming a filter is running when the
     * thing rendering it now belongs to someone else, and to say so.
     */
    private suspend fun onSecureRowsReleased(released: Map<String, String>) {
        if (released.isEmpty()) return
        DiagnosticsLog.log(
            this,
            DiagnosticsLog.Level.WARN,
            DiagnosticsLog.Category.ENGINE,
            "secure rows changed outside OpenLumen, ownership released: " +
                released.values.joinToString("; ")
        )
        if (!isUserUnlocked()) return
        prefs.update { current ->
            current.copy(
                enabled = false,
                secureRowsReleased = released.keys.sorted()
            )
        }
    }

    /**
     * Runs at Locked Boot and again at each mirrored schedule step, from the
     * alarm set here, until the user unlocks. Each run puts on screen what the
     * mirror says for this moment and arms the alarm for the step after it.
     */
    private suspend fun restoreDirectBootState() {
        if (isUserUnlocked()) {
            scheduleAlarms.cancelDirectBootRestore()
            return
        }
        val state = directBootMirror.readSnapshot().at(System.currentTimeMillis())
        val nextStep = state.upcoming.firstOrNull()
            ?.takeIf { state.enabled }
        if (nextStep != null) {
            scheduleAlarms.scheduleDirectBootRestore(nextStep.atEpochMs)
        } else {
            scheduleAlarms.cancelDirectBootRestore()
        }
        if (!state.enabled || !state.active) {
            Log.d(tag, "Direct-boot state inactive; stopping service")
            clearAndStop()
            return
        }
        engineController.restoreDirectBootState(state)
    }

    /** See [mapScheduleMode] for the bounds a corrupt import has to survive. */
    private fun mapMode(p: Preferences): ScheduleMode =
        mapScheduleMode(
            p.schedule,
            // Only the alarm-driven mode reads the alarm clock. Asking for it
            // on every apply would be a needless AlarmManager call in the
            // other four modes.
            nextAlarmAt = if (p.schedule.mode == com.openlumen.prefs.ScheduleModeDto.UntilNextAlarm) {
                scheduleAlarms.nextAlarmClockAt()
            } else {
                null
            }
        )

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        // Blocking: the process is going away and a queued write would be
        // lost, which is exactly the line you want when diagnosing a kill.
        DiagnosticsLog.logBlocking(
            this,
            DiagnosticsLog.Level.INFO,
            DiagnosticsLog.Category.SERVICE,
            "onDestroy"
        )
        if (screenStateReceiverRegistered) {
            runCatching { unregisterReceiver(screenStateReceiver) }
                .onFailure { Log.w(tag, "unregisterReceiver(SCREEN_OFF): ${it.message}") }
            screenStateReceiverRegistered = false
        }
        systemColorWatcher.unregister()
        refreshRateHold.release()
        filterReassert.cancel()
        inForeground = false
        running = false
        engineController.cancelJobs()
        lightSubscription.cancel()
        // Cancelling here would also cancel the retry a refused start queued.
        if (!foregroundStartBlocked) scheduleAlarms.cancelAlarm()
        // The app and the widget turn the filter off by writing enabled=false
        // and then stopping this service, which cancels the preferences
        // observer before it mirrors the change. The locked-boot copy then
        // still said on, and the next reboot brought the tint back on the
        // lock screen. Not on Main: DataStore runs a transform in its
        // caller's context, so a mirror write the observer already queued
        // there would wait behind a blocked Main, and this one behind it.
        // The process outlives a stopped service, so the write lands.
        if (isUserUnlocked()) {
            ServiceStopScope.launch {
                runCatching {
                    withTimeoutOrNull(5_000L) {
                        if (!prefs.flow.first().enabled) directBootMirror.markDisabled()
                    }
                }.onFailure { Log.w(tag, "direct-boot disable on stop failed: ${it.message}") }
            }
        }
        // Synchronously clear the engine — the lifecycleScope is about to be cancelled,
        // so a normal `launch { engine?.clear() }` would race with cancellation. We
        // block on a short timeout so we never hang shutdown if su is misbehaving.
        //
        // We deliberately keep the default runBlocking dispatcher (BlockingEventLoop
        // on the calling Main thread) rather than handing off to Dispatchers.Default:
        //
        // - Root engines do their own `withContext(Dispatchers.IO)` switch, which
        //   works fine because Dispatchers.IO has its own worker pool and the
        //   BlockingEventLoop on Main keeps draining its queue while parked.
        // - Overlay clear runs on the Main looper. Its internal `onMain`
        //   check detects that we're already on the Main thread and runs inline
        //   rather than scheduling through Dispatchers.Main (which would deadlock
        //   waiting on a parked Looper).
        runBlocking {
            withContext(NonCancellable) {
                withTimeoutOrNull(2_000L) {
                    engineController.clearActiveEngineForShutdown()
                }
            }
        }
        runBlocking {
            withContext(NonCancellable) {
                withTimeoutOrNull(2_000L) {
                    engineController.clearRootTransformsForShutdown()
                }
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 4242
        private const val CONFLICT_NOTIFICATION_ID = 4243

        /**
         * Whether an instance in this process holds its foreground slot. A
         * service runs in its app's process, so false also covers "not
         * running at all" after the process was killed.
         */
        @Volatile var inForeground: Boolean = false
            private set

        /**
         * Whether an instance in this process is up and owns the driver,
         * foreground or not. [inForeground] misses one Android left running
         * in the background, which still has a driver on the screen (C364).
         */
        @Volatile var running: Boolean = false
            private set

        /**
         * Refused foreground starts since the last one that went through.
         * Bounds the retries so a start that keeps being refused cannot keep
         * waking the phone.
         */
        private val foregroundRefusalsInARow = AtomicInteger(0)

        internal fun resetForegroundStateForTest() {
            inForeground = false
            running = false
            foregroundRefusalsInARow.set(0)
        }

        internal fun markRunningForTest() {
            running = true
        }

        // Documented intent actions. Tied to roadmap candidates C13 (off),
        // C16 (cycle), and C70 (Tasker/automation). See docs/automation.md
        // for the full ADB command reference. Changing these strings is a
        // breaking change for anyone scripting against them — bump
        // `Preferences.CURRENT_SCHEMA_VERSION` and document the move if
        // you must rename one.
        const val ACTION_TURN_OFF = "com.openlumen.action.TURN_OFF"
        const val ACTION_TURN_ON = "com.openlumen.action.TURN_ON"
        const val ACTION_TOGGLE = "com.openlumen.action.TOGGLE"
        const val ACTION_REEVALUATE = "com.openlumen.action.REEVALUATE"
        const val ACTION_RECONCILE_EXACT_ALARM = "com.openlumen.action.RECONCILE_EXACT_ALARM"
        const val ACTION_CYCLE_PRESET = "com.openlumen.action.CYCLE_PRESET"
        const val ACTION_SET_PRESET = "com.openlumen.action.SET_PRESET"
        const val ACTION_RESTORE_PREVIOUS = "com.openlumen.action.RESTORE_PREVIOUS"
        const val ACTION_SET_INTENSITY = "com.openlumen.action.SET_INTENSITY"
        /** Stand the filter down for [EXTRA_MINUTES]: the notification's pause. */
        const val ACTION_PAUSE = "com.openlumen.action.PAUSE"
        /** End a pause now. */
        const val ACTION_RESUME = "com.openlumen.action.RESUME"
        const val ACTION_SET_DIM = "com.openlumen.action.SET_DIM"
        const val ACTION_SET_BLACK_POINT = "com.openlumen.action.SET_BLACK_POINT"
        const val ACTION_SET_WHITE_POINT = "com.openlumen.action.SET_WHITE_POINT"
        const val ACTION_DIRECT_BOOT_RESTORE = "com.openlumen.action.DIRECT_BOOT_RESTORE"

        /**
         * The app is back in front and "display over other apps" may have
         * changed (C364). Not one of the documented actions above: only
         * MainActivity sends it, and it is a no-op when nothing moved.
         */
        internal const val ACTION_CHECK_OVERLAY = "com.openlumen.action.CHECK_OVERLAY"

        const val EXTRA_PRESET_KEY = "com.openlumen.extra.PRESET_KEY"
        const val EXTRA_VALUE = "com.openlumen.extra.VALUE"
        const val EXTRA_MINUTES = "com.openlumen.extra.MINUTES"
        const val PAUSE_SHORT_MINUTES = 15
        const val PAUSE_LONG_MINUTES = 30
        private const val MAX_PAUSE_MINUTES = 24 * 60

        /**
         * Marks a turn-off that came from the app's own notification rather
         * than the emergency hatch (C340).
         *
         * `ACTION_TURN_OFF` serves both, and treating every use of it as an
         * emergency meant the notification's Turn off button ran the blunt
         * secure-settings reset, which switches off a Night Light, Extra Dim
         * or colour correction the user set themselves. That is the most
         * ordinary way there is to disable the filter.
         *
         * Absent means emergency, so the documented ADB command and anything
         * arriving through [AutomationReceiver] keep the blunt behaviour they
         * need. The receiver copies only the two documented extras into the
         * intent it forwards, and the service is not exported, so nothing
         * outside the app can set this.
         */
        const val EXTRA_ORDINARY_TURN_OFF = "com.openlumen.extra.ORDINARY_TURN_OFF"

        /** The Turn off intent the foreground notification fires. */
        internal fun ordinaryTurnOffIntent(context: Context): Intent =
            Intent(context, LumenService::class.java)
                .setAction(ACTION_TURN_OFF)
                .putExtra(EXTRA_ORDINARY_TURN_OFF, true)

        /**
         * Whether a `TURN_OFF` should also run the blunt reset over rows this
         * process may no longer own.
         */
        internal fun isEmergencyTurnOff(intent: Intent?): Boolean =
            intent?.getBooleanExtra(EXTRA_ORDINARY_TURN_OFF, false) != true

        const val EVENT_FILTER_STATE_CHANGED = "com.openlumen.event.FILTER_STATE_CHANGED"
        const val EXTRA_ENABLED = "com.openlumen.extra.ENABLED"
        const val EXTRA_ACTIVE_PRESET_KEY = "com.openlumen.extra.ACTIVE_PRESET_KEY"
        const val EXTRA_INTENSITY = "com.openlumen.extra.INTENSITY"
        const val EXTRA_DIM = "com.openlumen.extra.DIM"

        /**
         * The signature permission [EVENT_FILTER_STATE_CHANGED] is scoped to.
         * The manifest declares it as `${applicationId}.permission.AUTOMATION`,
         * so the release keeps `com.openlumen.permission.AUTOMATION` and the
         * debug build gets a name of its own instead of colliding with an
         * installed release (INSTALL_FAILED_DUPLICATE_PERMISSION).
         */
        internal fun automationPermission(context: Context): String =
            "${context.packageName}.permission.AUTOMATION"

    }
}

/**
 * Work onDestroy hands off so it is not cut short by the service's own scope
 * being cancelled and does not block Main while it waits on a store.
 */
private val ServiceStopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * The notification's pause. While the filter is on it offers
 * [LumenService.PAUSE_SHORT_MINUTES] or [LumenService.PAUSE_LONG_MINUTES]
 * minutes, the break people ask for when a photo, a video or a colour has to
 * be seen as it is: the switch would leave it to them to remember to come
 * back. During a pause the header counts down and Resume ends it early.
 * Cycling presets stays on the launcher shortcut and the automation surface.
 */
internal fun NotificationCompat.Builder.addPauseControls(
    context: Context,
    pausedUntilMs: Long?,
    canPause: Boolean
): NotificationCompat.Builder {
    fun action(requestCode: Int, label: Int, intent: Intent) = addAction(
        0,
        context.getString(label),
        PendingIntent.getService(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    )
    fun pause(minutes: Int) = Intent(context, LumenService::class.java)
        .setAction(LumenService.ACTION_PAUSE)
        .putExtra(LumenService.EXTRA_MINUTES, minutes)

    setShowWhen(pausedUntilMs != null)
    if (pausedUntilMs != null) {
        setWhen(pausedUntilMs)
        setUsesChronometer(true)
        setChronometerCountDown(true)
        action(
            7, R.string.notif_action_resume,
            Intent(context, LumenService::class.java).setAction(LumenService.ACTION_RESUME)
        )
    } else if (canPause) {
        action(5, R.string.notif_action_pause_15, pause(LumenService.PAUSE_SHORT_MINUTES))
        action(6, R.string.notif_action_pause_30, pause(LumenService.PAUSE_LONG_MINUTES))
    }
    return this
}
