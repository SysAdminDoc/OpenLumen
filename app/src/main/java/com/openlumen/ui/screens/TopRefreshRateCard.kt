package com.openlumen.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openlumen.R
import com.openlumen.external.ExternalIntentResult
import com.openlumen.ui.components.LumenOutlinedButton
import com.openlumen.ui.components.LumenSwitch
import com.openlumen.ui.components.openOverlaySettings
import com.openlumen.viewmodel.OpenLumenScreenModel

/**
 * "Keep the fastest refresh rate" (#19). The switch only shows once the
 * display has been read. A screen with one rate gets a switch that cannot
 * move and says why. Without "display over other apps" the card offers the
 * same settings shortcut as the overlay permission card, since the hold asks
 * for the rate through an overlay window and a switch there would do nothing.
 */
@Composable
internal fun TopRefreshRateCard(vm: OpenLumenScreenModel, keep: Boolean) {
    val ctx = LocalContext.current
    val ui by vm.refreshRate.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    // The permission is granted in Settings, and a resolution change there
    // can change the rates, so both are read again on every return.
    DisposableEffect(lifecycleOwner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) vm.readRefreshRate()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    if (!ui.known) return
    var settingsError by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.driver_top_refresh_title)

    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when {
                !ui.canHold -> {
                    TopRefreshSwitchRow(title = title, checked = false, enabled = false, onChange = {})
                    CardNote(stringResource(R.string.driver_top_refresh_single, ui.topHz))
                }
                !ui.overlayGranted -> {
                    Text(title, style = MaterialTheme.typography.bodyMedium)
                    CardNote(stringResource(R.string.driver_top_refresh_body, ui.topHz))
                    CardNote(stringResource(R.string.driver_top_refresh_needs_overlay))
                    if (settingsError) {
                        Text(
                            stringResource(R.string.external_intent_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        )
                    }
                    LumenOutlinedButton(
                        onClick = { settingsError = openOverlaySettings(ctx) != ExternalIntentResult.Launched },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.perm_overlay_grant))
                    }
                }
                else -> {
                    TopRefreshSwitchRow(
                        title = title,
                        checked = keep,
                        enabled = true,
                        onChange = { vm.setKeepTopRefreshRate(it) }
                    )
                    CardNote(stringResource(R.string.driver_top_refresh_body, ui.topHz))
                }
            }
        }
    }
}

/**
 * The whole row is the switch, so TalkBack reads the label and state as one
 * stop. A switch that cannot move dims as a whole row, like an unavailable
 * driver does.
 */
@Composable
private fun TopRefreshSwitchRow(title: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.38f)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onChange
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        LumenSwitch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun CardNote(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}
