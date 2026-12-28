package dev.hansholz.beamover.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.only
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.hansholz.beamover.BeamOverEngine
import dev.hansholz.beamover.BeamOverService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Starts, stops and repeats the search for devices as permissions and radios come and go. */
@Composable
internal fun DiscoveryEffects(engine: BeamOverEngine, readiness: Readiness, isForeground: Boolean) {
    val context = LocalContext.current
    LaunchedEffect(readiness.canDiscover, isForeground) {
        if (readiness.canDiscover && isForeground) engine.ble.start()
        else if (!readiness.bluetoothOn && engine.ble.running.value) engine.ble.stop()
    }
    // MainActivity.onStart runs before the permission dialog answers, and the dialog does not stop the activity: without
    // this the first launch stays unreachable in the background.
    LaunchedEffect(readiness.granted) {
        if (!readiness.granted) return@LaunchedEffect
        if (isForeground && engine.settings.backgroundReceive.value) BeamOverService.start(context)
        engine.lan.retryFailed()
    }
    // Android 17: what searched the network before the user allowed it was refused. Look again right away.
    var networkBarred by remember { mutableStateOf(!readiness.localNetworkAllowed) }
    LaunchedEffect(readiness.localNetworkAllowed) {
        if (networkBarred && readiness.localNetworkAllowed) {
            engine.lan.retryFailed()
            engine.localSend.retryDiscovery()
        }
        networkBarred = !readiness.localNetworkAllowed
    }
    if (scansNeedLocation) {
        // A scan started while Location was off stays blind: restart it once Location is back, but only while visible, or
        // it would override the scan pause.
        var blind by remember { mutableStateOf(!readiness.locationOn) }
        LaunchedEffect(readiness.locationOn, readiness.canDiscover, isForeground) {
            if (!readiness.locationOn) blind = true
            else if (blind && readiness.canDiscover && isForeground) {
                engine.ble.restartScan()
                blind = false
            }
        }
    }
}
