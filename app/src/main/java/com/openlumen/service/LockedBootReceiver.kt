package com.openlumen.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.openlumen.prefs.DirectBootStateStore
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@AndroidEntryPoint
class LockedBootReceiver : BroadcastReceiver() {

    @Inject lateinit var directBootState: DirectBootStateStore

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return

        val pending = goAsync()
        CoroutineScope(Dispatchers.Default + SupervisorJob()).launch {
            try {
                DirectBootRestore.start(
                    context,
                    directBootState,
                    TAG,
                    exemption = LumenServiceStarter.Exemption.BOOT,
                    source = "locked-boot"
                )
            } catch (t: Throwable) {
                Log.e(TAG, "LockedBootReceiver crashed: ${t.message}", t)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "OpenLumen/LockedBoot"
    }
}
