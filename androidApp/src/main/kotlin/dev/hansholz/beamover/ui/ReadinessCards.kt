@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui

import android.os.Build
import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.ui.theme.ShapeIcon
import dev.hansholz.beamover.ui.theme.card
import dev.hansholz.beamover.ui.theme.screen
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay

/** Short gaps (a system reconnect) never reach the screen. */
private const val WIFI_DEBOUNCE_MS = 3_500L
/** Turning Wi-Fi back on after hosting or joining a hotspot can take close to ten seconds. */
private const val WIFI_GRACE_MS = 12_000L

/**
 * Hosting a hotspot turns Wi-Fi off on many phones, so while [transferring] and for [WIFI_GRACE_MS] afterwards it is
 * BeamOver's own doing.
 */
@Composable
internal fun rememberWifiMissing(wifiOn: Boolean, transferring: Boolean): Boolean {
    var missing by remember { mutableStateOf(false) }
    // Uptime when the last transfer ended; recorded as the "transferring" effect leaves.
    var transferEnded by remember { mutableStateOf<Long?>(null) }
    DisposableEffect(transferring) {
        onDispose { if (transferring) transferEnded = SystemClock.elapsedRealtime() }
    }
    LaunchedEffect(wifiOn, transferring) {
        missing = false
        if (wifiOn || transferring) return@LaunchedEffect
        val sinceTransfer = transferEnded?.let { SystemClock.elapsedRealtime() - it } ?: Long.MAX_VALUE
        delay(maxOf(WIFI_DEBOUNCE_MS, WIFI_GRACE_MS - sinceTransfer).milliseconds)
        // Any change of Wi-Fi or transfers restarts this effect, so both still hold here.
        missing = true
    }
    return missing
}

@Composable
internal fun ReadinessCards(readiness: Readiness, wifiMissing: Boolean, modifier: Modifier = Modifier) {
    Column(modifier) {
        val nearby = Build.VERSION.SDK_INT >= 31
        val denied = readiness.permanentlyDenied
        Notice(
            visible = !readiness.granted,
            icon = R.drawable.ic_sym_near_me,
            title = stringResource(if (nearby) R.string.ready_nearby_title else R.string.ready_location_title),
            text = stringResource(
                when {
                    nearby -> if (denied) R.string.ready_nearby_text_denied else R.string.ready_nearby_text
                    else -> if (denied) R.string.ready_location_text_denied else R.string.ready_location_text
                },
            ),
            action = stringResource(if (denied) R.string.action_open_settings else R.string.action_allow),
            onAction = readiness::requestPermissions,
        )
        // One card at a time: the first one's button asks for location as well.
        Notice(
            visible = readiness.granted && !readiness.locationGranted,
            icon = R.drawable.ic_sym_location_off,
            title = stringResource(R.string.ready_location_title),
            text = stringResource(if (readiness.locationDenied) R.string.ready_location_text_files_denied else R.string.ready_location_text_files),
            action = stringResource(if (readiness.locationDenied) R.string.action_open_settings else R.string.action_allow),
            onAction = readiness::requestLocation,
        )
        Notice(
            visible = !readiness.bluetoothOn,
            icon = R.drawable.ic_sym_bluetooth_disabled,
            title = stringResource(R.string.ready_bluetooth_title),
            text = stringResource(R.string.ready_bluetooth_text),
            action = stringResource(R.string.action_turn_on),
            onAction = { readiness.enableBluetooth() },
        )
        Notice(
            visible = !readiness.locationOn,
            icon = R.drawable.ic_sym_location_off,
            title = stringResource(R.string.ready_location_off_title),
            text = stringResource(if (scansNeedLocation) R.string.ready_location_off_text_scan else R.string.ready_location_off_text),
            action = stringResource(R.string.action_turn_on),
            onAction = readiness::openLocation,
        )
        Notice(
            visible = wifiMissing,
            icon = R.drawable.ic_sym_wifi_off,
            title = stringResource(R.string.ready_wifi_title),
            text = stringResource(if (readiness.bluetoothOn) R.string.ready_wifi_text else R.string.ready_wifi_text_no_bluetooth),
            action = stringResource(R.string.action_wifi),
            onAction = readiness::openWifi,
        )
    }
}

@Composable
private fun Notice(visible: Boolean, @DrawableRes icon: Int, title: String, text: String, action: String, onAction: () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        // No bounce: an overshooting height would push the whole screen below it down and back up.
        enter = fadeIn(tween(220, delayMillis = 90)) + expandVertically(spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntSize.VisibilityThreshold), expandFrom = Alignment.Top),
        exit = fadeOut(tween(120)) + shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntSize.VisibilityThreshold), shrinkTowards = Alignment.Top),
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        ) {
            Row(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 12.dp)) {
                ShapeIcon(icon, shape = MaterialShapes.Cookie6Sided, container = MaterialTheme.colorScheme.secondary, ink = MaterialTheme.colorScheme.onSecondary)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMediumEmphasized)
                    Text(text, style = MaterialTheme.typography.bodyMedium)
                    // Filled, not tonal: a tonal button would vanish on the secondaryContainer card.
                    Button(onClick = onAction, shapes = ButtonDefaults.shapes(), modifier = Modifier.align(Alignment.End).padding(top = 8.dp)) { Text(action) }
                }
            }
        }
    }
}
