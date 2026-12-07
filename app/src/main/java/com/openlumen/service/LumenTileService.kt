package com.openlumen.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.openlumen.R
import com.openlumen.engine.Presets
import com.openlumen.presetDisplayName
import com.openlumen.prefs.Preferences
import com.openlumen.prefs.PreferencesStore
import com.openlumen.prefs.toggledFilterEnabled
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Quick Settings tile — one-tap toggle from the system shade.
 *
 * Lifecycle: a new TileService is created per listening session. We use a fresh
 * CoroutineScope tied to onCreate→onDestroy so async work doesn't leak across
 * sessions. The toggle uses prefs.update {} (atomic with respect to the stored value)
 * rather than a read-then-write, so rapid double-taps never observe inconsistent state.
 *
 * Subtitle (API 29+) shows the active preset name when the filter is on so the
 * tile communicates *what* is engaged, not just whether something is engaged.
 * Tied to roadmap candidate C18. Long-press routes to MainActivity via the
 * manifest's `PREFERENCES_ACTIVITY` meta-data (C17).
 */
@AndroidEntryPoint
class LumenTileService : TileService() {

    private val tag = "OpenLumen/Tile"

    @Inject lateinit var prefs: PreferencesStore

    private var scope: CoroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onCreate() {
        super.onCreate()
        // If `onDestroy` didn't run (rare but documented on some OEMs that
        // skip the call when ripping a tile binding), cancel the prior scope
        // before swapping so its in-flight work doesn't leak past this
        // binding.
        (scope.coroutineContext[Job])?.cancel()
        scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        scope.launch {
            try {
                val completed = withTimeoutOrNull(ACTION_TIMEOUT_MS) {
                    var toggledTo = false
                    prefs.update { current ->
                        toggledTo = !current.enabled
                        current.toggledFilterEnabled()
                    }
                    if (toggledTo) {
                        val result = LumenServiceStarter.start(
                            this@LumenTileService,
                            logTag = tag,
                            exemption = LumenServiceStarter.Exemption.USER_INTERACTION,
                            source = "tile"
                        )
                        if (!result.started) {
                            if (result.foregroundStartNotAllowed) {
                                // Keep the requested state while MainActivity
                                // guides the user through overlay permission
                                // and retries the visible start.
                                openAppAfterBlockedStart()
                            } else {
                                prefs.update { it.copy(enabled = false) }
                            }
                        }
                    }
                    true
                } == true
                if (!completed) {
                    Log.w(tag, "Tile action timed out; retaining the previous tile state")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                Log.e(tag, "tile onClick failed: ${t.message}", t)
            } finally {
                refreshTile()
            }
        }
    }

    private fun refreshTile() {
        scope.launch {
            try {
                val snapshot: Preferences = withTimeout(PREF_READ_TIMEOUT_MS) { prefs.flow.first() }
                qsTile?.apply {
                    val enabled = snapshot.enabled
                    state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                    // Tile.subtitle landed in API 29. On older API it's silently
                    // ignored, so the version gate is for *intent*, not safety.
                    if (Build.VERSION.SDK_INT >= 29) {
                        subtitle = subtitleFor(snapshot)
                    }
                    updateTile()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                // Calling updateTile() outside an active onStartListening
                // window throws on some OEM forks; swallow rather than
                // crashing the service process. Keep the previous tile state
                // so a timeout/failure remains retryable on the next refresh.
                Log.w(tag, "qsTile refresh failed: ${t.message}")
            }
        }
    }

    private fun subtitleFor(p: Preferences?): CharSequence {
        if (p == null || !p.enabled) {
            return getString(R.string.tile_subtitle_off)
        }
        // The schedule's day and bedtime presets take the name while they show.
        val key = shownPresetKey(p)
        val presetName = presetDisplayName(
            context = this,
            key = key,
            fallback = Presets.byKey(key)?.displayName ?: key,
            override = p.presetNameOverrides[key]
        )
        return getString(R.string.tile_subtitle_on, presetName)
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openAppAfterBlockedStart() {
        val intent = LumenServiceStarter.blockedStartIntent(this, "tile")
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    REQUEST_BLOCKED_START,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }.onFailure {
            Log.w(tag, "Could not open app after blocked tile start: ${it.message}", it)
        }
    }

    override fun onDestroy() {
        (scope.coroutineContext[Job])?.cancel()
        super.onDestroy()
    }

    private companion object {
        const val ACTION_TIMEOUT_MS = 8_000L
        const val PREF_READ_TIMEOUT_MS = 3_000L
        const val REQUEST_BLOCKED_START = 2101
    }
}
