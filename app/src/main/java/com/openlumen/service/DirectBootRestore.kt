package com.openlumen.service

import android.content.Context
import android.content.Intent
import android.util.Log
import com.openlumen.prefs.DirectBootStateStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Start the service from the device-protected mirror, which is all there is to
 * read before the first unlock. Shared by the two broadcasts that can arrive
 * by then: the locked boot itself, and an update installed after it.
 */
internal object DirectBootRestore {

    suspend fun start(
        context: Context,
        directBootState: DirectBootStateStore,
        tag: String,
        exemption: LumenServiceStarter.Exemption,
        source: String
    ) {
        val state = withTimeoutOrNull(8_000L) { directBootState.flow.first() }
        // Off now but due on later (a reboot in the afternoon, no day
        // filter) still starts the service: it arms the evening step.
        if (state?.tintsAtSomePoint != true) {
            Log.d(tag, "No active direct-boot tint to restore")
            return
        }
        val svc = Intent(context, LumenService::class.java)
            .setAction(LumenService.ACTION_DIRECT_BOOT_RESTORE)
        val result = LumenServiceStarter.start(context, svc, tag, exemption = exemption, source = source)
        if (result.started) {
            Log.d(tag, "Direct-boot restore service start scheduled")
        }
    }
}
