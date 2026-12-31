package com.openlumen.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import com.openlumen.prefs.DirectBootStateStore
import com.openlumen.prefs.PreferencesStore
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import javax.inject.Inject

/**
 * On BOOT_COMPLETED, if the user had the filter enabled at last shutdown, re-spin
 * the foreground service. Root-driver builds get their tint back immediately; rootless
 * users still need to grant overlay permission once (handled at first run).
 *
 * `LOCKED_BOOT_COMPLETED` is [LockedBootReceiver]'s, not this one's. The DataStore
 * this reads lives in user-protected storage and cannot be opened before the first
 * unlock, so reading it there would block on `prefs.flow.first()` until the system
 * killed the PendingResult. [DirectBootMirror] keeps a copy of the few fields the
 * locked path needs in device-protected storage instead (C28).
 *
 * MY_PACKAGE_REPLACED takes the same path. Installing an update kills the
 * process and the service with it, and the system does not bring a sticky
 * service back after a replace. An overlay filter simply vanished, and the
 * colour transform a root driver left in SurfaceFlinger (or the secure
 * settings one) stayed on screen with nothing left to switch it at the next
 * schedule boundary, until a reboot or a manual toggle. The broadcast is on
 * the platform's foreground-service exempt list, so the start is allowed from
 * the background. The update is not a panic signal, so the crash-log check is
 * skipped for it.
 *
 * An update can also land between a restart and the first unlock, when the
 * preferences are still encrypted. They must not be read then, not even to
 * look: the file seems missing, so the DataStore answers with the defaults and
 * goes on answering with them in this process until something is saved. The
 * filter would read as off, and still would when BOOT_COMPLETED reaches the
 * same process after the unlock. So the locked case restores from the
 * device-protected mirror, as a locked boot does.
 *
 * Boot-panic reset (C85):
 *
 * If the crash log was written within [PANIC_WINDOW_MS] before this boot, we treat the
 * shutdown as unclean — the user likely rebooted to escape a black/stuck-tint state.
 * In that case, force `enabled = false` and skip starting the service. The crash log
 * itself stays in place so About → View crash log still shows what happened.
 */
@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {

    private val tag = "OpenLumen/BootRecv"

    @Inject lateinit var prefs: PreferencesStore
    @Inject lateinit var directBootState: DirectBootStateStore

    override fun onReceive(context: Context, intent: Intent) {
        val afterUpdate = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && !afterUpdate) return

        // Null outside a real broadcast dispatch, which is how the tests call it.
        val pending: PendingResult? = goAsync()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        scope.launch {
            try {
                if (!isUserUnlocked(context)) {
                    DirectBootRestore.start(
                        context,
                        directBootState,
                        tag,
                        exemption = exemptionFor(afterUpdate),
                        source = if (afterUpdate) "package-replaced-locked" else "boot-locked"
                    )
                    return@launch
                }

                if (!afterUpdate && recentCrashSuggestsPanic(context)) {
                    Log.w(tag, "Recent crash log detected; forcing enabled=false")
                    runCatching {
                        prefs.update { it.copy(enabled = false) }
                    }.onFailure { Log.w(tag, "Could not stamp panic-off state: ${it.message}") }
                    return@launch
                }

                val enabled = withTimeoutOrNull(8_000L) { prefs.flow.first().enabled } ?: false
                if (!enabled) {
                    Log.d(tag, "Filter disabled at last shutdown; not starting service")
                    return@launch
                }
                val svc = Intent(context, LumenService::class.java)
                val result = LumenServiceStarter.start(
                    context,
                    svc,
                    tag,
                    exemption = exemptionFor(afterUpdate),
                    source = if (afterUpdate) "package-replaced" else "boot"
                )
                if (result.started) {
                    Log.d(tag, "LumenService start scheduled")
                }
            } catch (t: Throwable) {
                Log.e(tag, "BootReceiver crashed: ${t.message}", t)
            } finally {
                pending?.finish()
            }
        }
    }

    private fun exemptionFor(afterUpdate: Boolean): LumenServiceStarter.Exemption =
        if (afterUpdate) {
            LumenServiceStarter.Exemption.SYSTEM_BROADCAST
        } else {
            LumenServiceStarter.Exemption.BOOT
        }

    private fun isUserUnlocked(context: Context): Boolean =
        (context.getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked != false

    /**
     * Heuristic: did the crash log get touched within [PANIC_WINDOW_MS] of
     * `now`? If so, the previous shutdown was likely the user rebooting to
     * escape a bad display state, so we suppress auto-restore.
     *
     * False positives (a non-display crash within the window) cause the user
     * to lose auto-restore for this one boot — a small inconvenience trade
     * for not amplifying a serious display problem.
     */
    private fun recentCrashSuggestsPanic(context: Context): Boolean {
        val log = File(context.filesDir, "crash.log")
        if (!log.exists()) return false
        val ageMs = System.currentTimeMillis() - log.lastModified()
        return ageMs in 0..PANIC_WINDOW_MS
    }

    private companion object {
        /**
         * 5 minutes. Long enough to cover "crash, hold power for 10s, boot
         * sequence" on most devices; short enough that a real crash from
         * an earlier session doesn't permanently disable boot restore.
         */
        const val PANIC_WINDOW_MS = 5L * 60 * 1000
    }
}
