package com.openlumen.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.app.ActivityCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.openlumen.diagnostics.DiagnosticsLog
import com.openlumen.R
import com.openlumen.diagnostics.MatrixPreview
import com.openlumen.engine.EngineKind
import com.openlumen.engine.Kelvin
import com.openlumen.engine.Presets
import com.openlumen.presetLabel
import com.openlumen.ui.components.PreferencesPlaceholder
import com.openlumen.ui.components.LumenOutlinedButton
import com.openlumen.ui.components.LumenSwitch
import com.openlumen.service.BlockedForegroundStartRecovery
import com.openlumen.service.BlockedStartNotice
import com.openlumen.ui.components.BlockedStartNoticeCard
import com.openlumen.ui.components.BlockedStartUi
import com.openlumen.ui.components.ExactAlarmPromptCard
import com.openlumen.ui.components.OverlayPermissionCard
import com.openlumen.ui.components.PausedCard
import com.openlumen.ui.components.SystemColorConflictCard
import com.openlumen.ui.components.expectedEngineKind
import com.openlumen.ui.components.nightLightClampFor
import com.openlumen.engine.DriverProbe
import com.openlumen.engine.EngineCapability
import com.openlumen.ui.components.LevelsControls
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.ScheduleModeDto
import com.openlumen.prefs.effectiveMatrix
import com.openlumen.service.ShownPresetSource
import com.openlumen.service.shownPreset
import com.openlumen.service.bedtimeTarget
import com.openlumen.service.dayFilterTarget
import com.openlumen.service.driverTargets
import com.openlumen.ui.components.labeledSliderSemantics
import com.openlumen.ui.components.lumenSliderColors
import com.openlumen.ui.theme.lumenChannelColors
import com.openlumen.viewmodel.OpenLumenScreenModel
import com.openlumen.viewmodel.OpenLumenViewModel
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * C114: fine-adjust step for the Dim slider's inline +/- pair. 0.5%
 * lets PWM-sensitive users land at half-percent increments in the
 * low-dim region where pulse-width-modulation flicker is most visible.
 */
private const val DIM_FINE_STEP: Float = 0.005f

/** A preset's display name, with the user's rename when there is one. */
@Composable
private fun labelFor(prefs: Preferences, key: String): String = presetLabel(
    key = key,
    fallback = Presets.byKey(key)?.displayName ?: key,
    override = prefs.presetNameOverrides[key]
)

/**
 * The wall clock, re-read at each minute mark while [ticking]. Schedule
 * boundaries fall on whole minutes, so the header's day or bedtime label
 * changes on time without a faster timer.
 */
@Composable
private fun rememberMinuteClock(ticking: Boolean): ZonedDateTime {
    var now by remember { mutableStateOf(ZonedDateTime.now()) }
    LaunchedEffect(ticking) {
        now = ZonedDateTime.now()
        while (ticking) {
            val nextMinute = now.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1)
            delay(Duration.between(ZonedDateTime.now(), nextMinute).toMillis().coerceAtLeast(0L) + 50L)
            now = ZonedDateTime.now()
        }
    }
    return now
}

@Composable
fun HomeScreen(
    vm: OpenLumenScreenModel = hiltViewModel<OpenLumenViewModel>(),
    enableSystemActions: Boolean = true,
    blockedStart: BlockedStartUi? = null
) {
    val prefs by vm.state.collectAsStateWithLifecycle()
    // Nothing to draw yet. Without this the first frame after a cold start
    // showed `Preferences()`: the master switch read Off and every slider sat
    // at its default before the screen jumped to the user's values (C329).
    val preferencesLoaded by vm.preferencesLoaded.collectAsStateWithLifecycle()
    if (!preferencesLoaded) {
        PreferencesPlaceholder()
        return
    }

    val activePresetLabel = labelFor(prefs, prefs.activePresetKey)
    // #32: a fixed or solar schedule can show its day or bedtime preset in
    // place of the user's own, so the header names whichever one is on screen.
    val scheduleSwapsPresets = prefs.enabled &&
        (prefs.schedule.mode == ScheduleModeDto.FixedTime || prefs.schedule.mode == ScheduleModeDto.Solar)
    val scheduleClock = rememberMinuteClock(ticking = scheduleSwapsPresets)
    val shown = if (scheduleSwapsPresets) shownPreset(prefs, scheduleClock) else null
    val headerPresetLabel = when (shown?.source) {
        ShownPresetSource.DAY ->
            stringResource(R.string.home_preset_shown_day, labelFor(prefs, shown.key))
        ShownPresetSource.BEDTIME ->
            stringResource(R.string.home_preset_shown_bedtime, labelFor(prefs, shown.key))
        ShownPresetSource.OWN, null -> activePresetLabel
    }

    val context = LocalContext.current
    val notifPromptPrefs = remember {
        context.getSharedPreferences("openlumen-prompts", Context.MODE_PRIVATE)
    }
    var notificationPermissionUiState by rememberSaveable { mutableIntStateOf(0) }
    var notificationSettingsLaunchFailed by rememberSaveable { mutableStateOf(false) }
    val activity = context.findActivity()
    val refreshNotificationPermissionState = {
        val granted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val asked = notifPromptPrefs.getBoolean("notification_permission_asked", false)
        val denied = notifPromptPrefs.getBoolean("notification_permission_denied", false)
        val rationale = Build.VERSION.SDK_INT >= 33 && activity?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(
                it,
                Manifest.permission.POST_NOTIFICATIONS
            )
        } == true
        notificationPermissionUiState = resolveNotificationPermissionUiState(
            api33OrNewer = Build.VERSION.SDK_INT >= 33,
            granted = granted,
            asked = asked,
            denied = denied,
            shouldShowRationale = rationale
        ).ordinal
        if (granted) notificationSettingsLaunchFailed = false
    }
    if (enableSystemActions) {
        // The state was read once per composition entry, so after "Open
        // notification settings", granting, and coming back, the card stayed
        // until something else recreated the screen. Same lifecycle observer
        // OverlayPermissionCard already uses.
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME) {
                    refreshNotificationPermissionState()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        LaunchedEffect(Unit) { refreshNotificationPermissionState() }
    }

    // A refused service start rolls the toggle back, and until now said
    // nothing: the message went to the flow only the About tab collects, so it
    // surfaced later and out of context. Home is the screen the user is
    // looking at when the switch snaps back.
    val serviceStartError by vm.serviceStartError.collectAsStateWithLifecycle()
    LaunchedEffect(serviceStartError) {
        val message = serviceStartError ?: return@LaunchedEffect
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        vm.consumeServiceStartError()
    }
    val notifLauncher = if (enableSystemActions) rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val rationale = Build.VERSION.SDK_INT >= 33 && activity?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(
                it,
                Manifest.permission.POST_NOTIFICATIONS
            )
        } == true
        notifPromptPrefs.edit {
            putBoolean("notification_permission_asked", true)
            putBoolean("notification_permission_denied", !granted)
        }
        notificationPermissionUiState = resolveNotificationPermissionUiState(
            api33OrNewer = Build.VERSION.SDK_INT >= 33,
            granted = granted,
            asked = true,
            denied = !granted,
            shouldShowRationale = rationale
        ).ordinal
        if (!granted) {
            DiagnosticsLog.log(
                context, DiagnosticsLog.Level.INFO, DiagnosticsLog.Category.SERVICE,
                "notification permission denied; recovery=${if (rationale) "retry" else "settings"}"
            )
        }
    } else {
        null
    }
    val requestNotifIfNeeded: () -> Unit = remember(enableSystemActions, notifLauncher) {
        {
            if (enableSystemActions && notifLauncher != null && Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED &&
                !notifPromptPrefs.getBoolean("notification_permission_asked", false)
            ) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    val openNotificationSettings: () -> Unit = openNotificationSettings@{
        if (!enableSystemActions) return@openNotificationSettings
        val settingsIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching {
            if (settingsIntent.resolveActivity(context.packageManager) == null) {
                false
            } else {
                context.startActivity(settingsIntent)
                true
            }
        }.getOrDefault(false)
        notificationSettingsLaunchFailed = !launched
    }

    var intensityDraft by rememberSaveable { mutableFloatStateOf(prefs.presetIntensity) }
    var dimDraft by rememberSaveable { mutableFloatStateOf(prefs.dim) }
    var contrastDraft by rememberSaveable { mutableFloatStateOf(prefs.contrast) }
    var customR by rememberSaveable { mutableFloatStateOf(prefs.customMatrix.r) }
    var customG by rememberSaveable { mutableFloatStateOf(prefs.customMatrix.g) }
    var customB by rememberSaveable { mutableFloatStateOf(prefs.customMatrix.b) }
    var gammaR by rememberSaveable { mutableFloatStateOf(prefs.customMatrix.gammaR) }
    var gammaG by rememberSaveable { mutableFloatStateOf(prefs.customMatrix.gammaG) }
    var gammaB by rememberSaveable { mutableFloatStateOf(prefs.customMatrix.gammaB) }
    var kelvinSliderK by rememberSaveable { mutableIntStateOf(Kelvin.DEFAULT_K) }
    val kelvinEditable = prefs.activePresetKey == "custom"
    val kelvinSource = Presets.byKey(prefs.activePresetKey)?.matrix
    LaunchedEffect(
        prefs.activePresetKey,
        prefs.customMatrix.r,
        prefs.customMatrix.g,
        prefs.customMatrix.b
    ) {
        kelvinSliderK = kelvinSource?.let {
            Kelvin.fromRgb(it.r, it.g, it.b)
        } ?: Kelvin.fromRgb(
            prefs.customMatrix.r,
            prefs.customMatrix.g,
            prefs.customMatrix.b
        )
    }

    LaunchedEffect(prefs.presetIntensity) { intensityDraft = prefs.presetIntensity }
    LaunchedEffect(prefs.dim) { dimDraft = prefs.dim }
    LaunchedEffect(prefs.contrast) { contrastDraft = prefs.contrast }
    LaunchedEffect(prefs.customMatrix.r) { customR = prefs.customMatrix.r }
    LaunchedEffect(prefs.customMatrix.g) { customG = prefs.customMatrix.g }
    LaunchedEffect(prefs.customMatrix.b) { customB = prefs.customMatrix.b }
    LaunchedEffect(prefs.customMatrix.gammaR) { gammaR = prefs.customMatrix.gammaR }
    LaunchedEffect(prefs.customMatrix.gammaG) { gammaG = prefs.customMatrix.gammaG }
    LaunchedEffect(prefs.customMatrix.gammaB) { gammaB = prefs.customMatrix.gammaB }

    // A refused tile or widget start, until it is retried or the filter is
    // turned off. The notice sits at the top, so a Home that was already open
    // and scrolled down is brought back up to it.
    val shownBlockedStart = blockedStart?.takeIf { it.notice.visible }
    val scrollState = rememberScrollState()
    LaunchedEffect(shownBlockedStart?.notice?.id) {
        if (shownBlockedStart != null) scrollState.animateScrollTo(0)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(topLevelScrollPadding()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (shownBlockedStart != null) {
            BlockedStartNoticeCard(
                notice = shownBlockedStart.notice,
                onRetry = shownBlockedStart.onRetry
            )
        }
        // The overlay-permission card is only relevant if the active engine
        // selection actually needs the rootless overlay path. A root user who
        // pinned SurfaceFlinger or KCAL doesn't need SYSTEM_ALERT_WINDOW and
        // shouldn't see a permission nag. "Auto" is treated as "might use
        // overlay" because the driver probe is the only thing that knows
        // whether a higher-rank engine is actually available, and the
        // probe runs off the UI thread. The blocked-start notice carries the
        // same settings route when it is waiting on that permission.
        val overlayCardRelevant = BlockedForegroundStartRecovery.overlayNeeded(prefs.engine) &&
            shownBlockedStart?.notice?.phase != BlockedStartNotice.Phase.NeedsOverlay
        OverlayPermissionCard(requiredByActiveEngine = overlayCardRelevant)
        // Reads AlarmManager state, which previews and screenshots don't have.
        if (enableSystemActions) {
            ExactAlarmPromptCard(
                filterEnabled = prefs.enabled,
                mode = prefs.schedule.mode,
                onGranted = { vm.reconcileExactAlarmPermission() }
            )
        }

        // Only while the filter is on: with it off, the system's Night Light
        // is not overwriting anything and is what the user asked for.
        val probes by vm.probes.collectAsStateWithLifecycle()
        val expectedEngine = expectedEngineKind(
            prefs.engine,
            prefs.forcePinnedEngine,
            probes,
            driverTargets(prefs)
        )
        if (prefs.enabled && prefs.isPausedAt(System.currentTimeMillis())) {
            PausedCard(pausedUntilMs = prefs.pausedUntilMs, onResume = { vm.endPause() })
        }
        if (prefs.enabled) {
            SystemColorConflictCard(engine = expectedEngine)
            NightLightRangeCard(prefs = prefs, probes = probes, presetLabel = activePresetLabel)
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = MaterialTheme.shapes.large,
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = prefs.enabled,
                    role = Role.Switch,
                    onValueChange = { enabled ->
                        vm.setEnabled(enabled)
                        if (enabled) requestNotifIfNeeded()
                    }
                )
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (prefs.enabled)
                            stringResource(R.string.home_filter_on)
                        else
                            stringResource(R.string.home_filter_off),
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = headerPresetLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                LumenSwitch(
                    checked = prefs.enabled,
                    onCheckedChange = null
                )
            }
        }

        if (enableSystemActions) when (NotificationPermissionUiState.entries[notificationPermissionUiState]) {
            NotificationPermissionUiState.Hidden -> Unit
            NotificationPermissionUiState.Rationale,
            NotificationPermissionUiState.Settings -> Card(
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val rationale = notificationPermissionUiState ==
                        NotificationPermissionUiState.Rationale.ordinal
                    Text(
                        stringResource(R.string.notif_permission_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        stringResource(
                            if (rationale) {
                                R.string.notif_permission_rationale
                            } else {
                                R.string.notif_permission_settings_body
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    LumenOutlinedButton(
                        onClick = if (rationale) {
                            {
                                notifLauncher?.launch(Manifest.permission.POST_NOTIFICATIONS)
                                Unit
                            }
                        } else {
                            openNotificationSettings
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            stringResource(
                                if (rationale) {
                                    R.string.notif_permission_retry
                                } else {
                                    R.string.notif_permission_settings
                                }
                            )
                        )
                    }
                    if (notificationSettingsLaunchFailed) {
                        Text(
                            stringResource(R.string.notif_permission_settings_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        Card(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                val intensityPct = (intensityDraft * 100).toInt()
                val intensityState = stringResource(R.string.home_percent_state, intensityPct)
                // The slider below speaks its own name and value, so its
                // visible label and value stay out of the accessibility tree
                // instead of costing two extra TalkBack stops each.
                Text(stringResource(R.string.home_intensity), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.clearAndSetSemantics {})
                Text(stringResource(R.string.home_percent_value, intensityPct),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clearAndSetSemantics {})
                Slider(
                    value = intensityDraft,
                    onValueChange = { intensityDraft = it.coerceIn(0f, 1f) },
                    onValueChangeFinished = { vm.setIntensity(intensityDraft) },
                    valueRange = 0f..1f,
                    modifier = Modifier.labeledSliderSemantics(
                        name = stringResource(R.string.home_intensity),
                        valueDescription = intensityState
                    ),
                    colors = lumenSliderColors()
                )

                Spacer(Modifier.height(8.dp))
                // C114: dim value displayed with one decimal so the inline
                // fine-adjust pair (sub-1% steps) is legible. PWM-sensitive
                // users specifically want to land at half-percent values in
                // the 0-10% dim region where the panel is at lowest
                // backlight and pulse-width-modulation flicker is most
                // visible. The coarse Slider handles broad strokes; the
                // +/- buttons step in 0.5% increments for fine landing.
                val dimPctF = dimDraft * 100f
                val dimPct = dimPctF.toInt()
                val dimState = stringResource(R.string.home_percent_state, dimPct)
                Text(stringResource(R.string.home_dim), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.clearAndSetSemantics {})
                Text(stringResource(R.string.home_dim_value_precise, dimPctF),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clearAndSetSemantics {})
                Slider(
                    value = dimDraft,
                    onValueChange = { dimDraft = it.coerceIn(0f, 0.95f) },
                    onValueChangeFinished = { vm.setDim(dimDraft) },
                    valueRange = 0f..0.95f,
                    modifier = Modifier.labeledSliderSemantics(
                        name = stringResource(R.string.home_dim),
                        valueDescription = dimState
                    ),
                    colors = lumenSliderColors()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val fineDecLabel = stringResource(R.string.home_dim_fine_decrease)
                    val fineIncLabel = stringResource(R.string.home_dim_fine_increase)
                    // contentDescription (not stateDescription) is the right
                    // semantics property for an action button — TalkBack reads
                    // it as the button's accessible name instead of the
                    // inner "−" / "+" glyph. Disabling at the bounds gives
                    // visible feedback ("you can't go lower") instead of
                    // silently swallowing taps.
                    LumenOutlinedButton(
                        onClick = {
                            dimDraft = (dimDraft - DIM_FINE_STEP).coerceAtLeast(0f)
                            vm.setDim(dimDraft)
                        },
                        enabled = dimDraft > 0f,
                        modifier = Modifier
                            .widthIn(min = 56.dp)
                            .semantics { contentDescription = fineDecLabel }
                    ) {
                        // The glyph would otherwise merge into the button's
                        // name, so TalkBack read "Decrease dim ... minus".
                        Text("−", style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.clearAndSetSemantics {})
                    }
                    Text(
                        stringResource(R.string.home_dim_fine_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    LumenOutlinedButton(
                        onClick = {
                            dimDraft = (dimDraft + DIM_FINE_STEP).coerceAtMost(0.95f)
                            vm.setDim(dimDraft)
                        },
                        enabled = dimDraft < 0.95f,
                        modifier = Modifier
                            .widthIn(min = 56.dp)
                            .semantics { contentDescription = fineIncLabel }
                    ) {
                        Text("+", style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.clearAndSetSemantics {})
                    }
                }

                Spacer(Modifier.height(8.dp))
                val contrastState = stringResource(R.string.home_contrast_state, contrastDraft)
                Text(stringResource(R.string.home_contrast), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.clearAndSetSemantics {})
                Text(stringResource(R.string.home_contrast_value, contrastDraft),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clearAndSetSemantics {})
                Slider(
                    value = contrastDraft,
                    onValueChange = {
                        contrastDraft = it.coerceIn(
                            com.openlumen.prefs.Preferences.CONTRAST_MIN,
                            com.openlumen.prefs.Preferences.CONTRAST_MAX
                        )
                    },
                    onValueChangeFinished = { vm.setContrast(contrastDraft) },
                    valueRange = com.openlumen.prefs.Preferences.CONTRAST_MIN..com.openlumen.prefs.Preferences.CONTRAST_MAX,
                    modifier = Modifier.labeledSliderSemantics(
                        name = stringResource(R.string.home_contrast),
                        valueDescription = contrastState
                    ),
                    colors = lumenSliderColors()
                )

                // Black and white points (#34), the stage after contrast. Only
                // a driver that can add an offset shows them, so the note is
                // driven by what the driver that will run can do, the same
                // question the Presets detail asks.
                Spacer(Modifier.height(8.dp))
                LevelsControls(
                    blackPoint = prefs.blackPoint,
                    whitePoint = prefs.whitePoint,
                    offsetSupported = DriverProbe.activeCapabilities(
                        probes = probes,
                        pinned = prefs.engine.toEngineKind(),
                        forcePinned = prefs.forcePinnedEngine,
                        targets = driverTargets(prefs)
                    )?.let { EngineCapability.OFFSET in it },
                    onLevelsChange = { black, white -> vm.setLevels(black, white) }
                )

                Spacer(Modifier.height(8.dp))
                // Blue-channel suppression indicator (C61). Physical measurement
                // of the output; not a health metric — see
                // `docs/health-evidence.md`.
                // Both lines measure white, which Smart Dark turns black while
                // keeping blue, so they'd misdescribe it (#34).
                if (MatrixPreview.readoutsApply(prefs)) {
                    val blueSuppressionPct = (MatrixPreview.blueSuppression(prefs) * 100f).toInt()
                    Text(
                        stringResource(R.string.home_blue_suppression, blueSuppressionPct),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val luminanceReductionPct =
                        (MatrixPreview.perceivedLuminanceReduction(prefs) * 100f).toInt()
                    Text(
                        stringResource(R.string.home_luminance_reduction, luminanceReductionPct),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(Modifier.height(8.dp))
                // The whole row is the switch, as on the Night card, so
                // TalkBack reads title, subtitle and state as one stop.
                Row(
                    modifier = Modifier.fillMaxWidth().toggleable(
                        value = prefs.amoledBlackClamp,
                        role = Role.Switch,
                        onValueChange = vm::setAmoledBlackClamp
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.home_amoled_clamp_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            stringResource(R.string.home_amoled_clamp_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    LumenSwitch(
                        checked = prefs.amoledBlackClamp,
                        onCheckedChange = null
                    )
                }

                // Grayscale under the tint (#32). The overlay and KCAL can only
                // scale the channels, so say so rather than show a switch that
                // seems to do nothing.
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().toggleable(
                        value = prefs.grayscale,
                        role = Role.Switch,
                        onValueChange = vm::setGrayscale
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.home_grayscale_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            stringResource(R.string.home_grayscale_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (expectedEngine == EngineKind.OVERLAY || expectedEngine == EngineKind.KCAL) {
                            Text(
                                stringResource(R.string.home_grayscale_unsupported),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    LumenSwitch(
                        checked = prefs.grayscale,
                        onCheckedChange = null
                    )
                }
            }
        }

        // Custom RGB picker — three slider rows in fixed R/G/B order.
        val channels = lumenChannelColors()
        Card(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.presets_custom), style = MaterialTheme.typography.titleMedium)

                RgbSlider(
                    label = stringResource(R.string.channel_red_short),
                    accessibleName = stringResource(R.string.home_rgb_red_name),
                    value = customR,
                    track = channels.red,
                    onChange = { customR = it },
                    onChangeFinished = { vm.setCustomRgb(customR, customG, customB) }
                )
                RgbSlider(
                    label = stringResource(R.string.channel_green_short),
                    accessibleName = stringResource(R.string.home_rgb_green_name),
                    value = customG,
                    track = channels.green,
                    onChange = { customG = it },
                    onChangeFinished = { vm.setCustomRgb(customR, customG, customB) }
                )
                RgbSlider(
                    label = stringResource(R.string.channel_blue_short),
                    accessibleName = stringResource(R.string.home_rgb_blue_name),
                    value = customB,
                    track = channels.blue,
                    onChange = { customB = it },
                    onChangeFinished = { vm.setCustomRgb(customR, customG, customB) }
                )

                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.home_preview), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.size(8.dp))
                    // No name on the swatch: the "Preview" text beside it is
                    // already read, and naming both made TalkBack say it twice.
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .background(
                                color = Color(
                                    red = customR.coerceIn(0f, 1f),
                                    green = customG.coerceIn(0f, 1f),
                                    blue = customB.coerceIn(0f, 1f),
                                    alpha = 1f
                                ),
                                shape = RoundedCornerShape(6.dp)
                            )
                    )
                }
            }
        }

        // Kelvin color-temperature picker (C65). The canonical persisted value
        // remains the RGB triplet; this slider derives its display value from
        // the current scalar RGB and is editable only for the custom profile.
        Card(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                val kelvinState = stringResource(R.string.home_kelvin_state, kelvinSliderK)
                Text(stringResource(R.string.home_kelvin_title), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.clearAndSetSemantics {})
                Text(
                    stringResource(R.string.home_kelvin_value, kelvinSliderK),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clearAndSetSemantics {}
                )
                Slider(
                    value = kelvinSliderK.toFloat(),
                    onValueChange = { v ->
                        val newK = v.roundToInt().coerceIn(Kelvin.MIN_K, Kelvin.MAX_K)
                        kelvinSliderK = newK
                    },
                    onValueChangeFinished = { vm.setCustomKelvin(kelvinSliderK) },
                    valueRange = Kelvin.MIN_K.toFloat()..Kelvin.MAX_K.toFloat(),
                    enabled = kelvinEditable,
                    modifier = Modifier.labeledSliderSemantics(
                        name = stringResource(R.string.home_kelvin_title),
                        valueDescription = kelvinState
                    ),
                    colors = lumenSliderColors()
                )
                Text(
                    stringResource(
                        if (kelvinEditable) {
                            R.string.home_kelvin_hint
                        } else {
                            R.string.home_kelvin_preset_hint
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Advanced: per-channel gamma sliders.
        Card(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.home_gamma_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.home_gamma_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                GammaSlider(
                    label = stringResource(R.string.gamma_red_short),
                    accessibleName = stringResource(R.string.home_gamma_red_name),
                    value = gammaR,
                    track = channels.red,
                    onChange = { gammaR = it },
                    onChangeFinished = { vm.setGamma(gammaR, gammaG, gammaB) }
                )
                GammaSlider(
                    label = stringResource(R.string.gamma_green_short),
                    accessibleName = stringResource(R.string.home_gamma_green_name),
                    value = gammaG,
                    track = channels.green,
                    onChange = { gammaG = it },
                    onChangeFinished = { vm.setGamma(gammaR, gammaG, gammaB) }
                )
                GammaSlider(
                    label = stringResource(R.string.gamma_blue_short),
                    accessibleName = stringResource(R.string.home_gamma_blue_name),
                    value = gammaB,
                    track = channels.blue,
                    onChange = { gammaB = it },
                    onChangeFinished = { vm.setGamma(gammaR, gammaG, gammaB) }
                )
            }
        }
    }
}

private fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * C364. When the System Night Light driver runs anyway (pinned, or Auto with
 * no overlay permission to fall back on), the system clamps every temperature
 * to its own range. This names the warmth it will actually show for the preset,
 * the bedtime preset and the day filter; with nothing clamped it draws nothing.
 */
@Composable
private fun NightLightRangeCard(
    prefs: Preferences,
    probes: List<DriverProbe.Probe>,
    presetLabel: String
) {
    val preset = nightLightClampFor(prefs, probes, prefs.effectiveMatrix())
    val bedtime = bedtimeTarget(prefs)?.let { nightLightClampFor(prefs, probes, it) }
    val day = dayFilterTarget(prefs)?.let { nightLightClampFor(prefs, probes, it) }
    if (preset == null && bedtime == null && day == null) return
    val bedtimeLabel = labelFor(prefs, prefs.schedule.bedtimePresetKey.orEmpty())
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            preset?.let {
                Text(
                    stringResource(
                        R.string.night_light_range_preset,
                        it.range.first,
                        it.range.last,
                        presetLabel,
                        it.shownKelvin
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            bedtime?.let {
                Text(
                    stringResource(
                        R.string.night_light_range_preset,
                        it.range.first,
                        it.range.last,
                        bedtimeLabel,
                        it.shownKelvin
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            day?.let {
                Text(
                    stringResource(
                        R.string.night_light_range_day,
                        it.range.first,
                        it.range.last,
                        it.shownKelvin
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

@Composable
private fun GammaSlider(
    label: String,
    accessibleName: String,
    value: Float,
    track: Color,
    onChange: (Float) -> Unit,
    onChangeFinished: () -> Unit
) {
    // The slider carries the full name ("Red gamma"), so the state is the bare
    // value and the one-letter label beside it stays out of TalkBack's path.
    val gammaState = stringResource(R.string.home_gamma_value, value)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .background(color = track, shape = RoundedCornerShape(4.dp))
        )
        Spacer(Modifier.size(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
            modifier = Modifier.clearAndSetSemantics {})
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = onChangeFinished,
            valueRange = 0.5f..2.5f,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp)
                .labeledSliderSemantics(
                    name = accessibleName,
                    valueDescription = gammaState
                ),
            colors = lumenSliderColors(track)
        )
        Text(
            gammaState,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.widthIn(min = 44.dp).clearAndSetSemantics {},
            textAlign = TextAlign.End,
            maxLines = 1
        )
    }
}

@Composable
private fun RgbSlider(
    label: String,
    accessibleName: String,
    value: Float,
    track: Color,
    onChange: (Float) -> Unit,
    onChangeFinished: () -> Unit
) {
    val percent = (value * 100).toInt()
    val rgbState = stringResource(R.string.home_percent_state, percent)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .background(color = track, shape = RoundedCornerShape(4.dp))
        )
        Spacer(Modifier.size(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
            modifier = Modifier.clearAndSetSemantics {})
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = onChangeFinished,
            valueRange = 0f..1f,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp)
                .labeledSliderSemantics(
                    name = accessibleName,
                    valueDescription = rgbState
                ),
            colors = lumenSliderColors(track)
        )
        Text(
            stringResource(R.string.home_rgb_value, percent),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.widthIn(min = 32.dp).clearAndSetSemantics {},
            textAlign = TextAlign.End,
            maxLines = 1
        )
    }
}
