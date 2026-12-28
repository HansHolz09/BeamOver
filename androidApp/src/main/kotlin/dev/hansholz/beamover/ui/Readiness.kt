@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.hansholz.beamover.BeamOverService
import dev.hansholz.beamover.BeamOverSettings
import dev.hansholz.beamover.net.Net
import dev.hansholz.beamover.ui.received.open
import dev.hansholz.beamover.ui.received.shown
import dev.hansholz.beamover.ui.theme.card

/** Android 10/11 deliver no BLE scan results while the system Location setting is off. */
internal val scansNeedLocation = Build.VERSION.SDK_INT <= 30
/** Up to Android 12L the local-only hotspot and Wi-Fi Direct also need Location turned on. */
private val hotspotNeedsLocation = Build.VERSION.SDK_INT <= 32

private fun requiredPermissions(): List<String> = buildList {
    if (Build.VERSION.SDK_INT >= 31) {
        add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT); add(Manifest.permission.BLUETOOTH_ADVERTISE)
    }
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    if (Build.VERSION.SDK_INT <= 30) add(Manifest.permission.ACCESS_FINE_LOCATION)
    if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
}

/** On Android 12 and 12L Bluetooth finds devices without location; only files over Wi-Fi need it. */
private val locationIsForFiles = Build.VERSION.SDK_INT in 31..32
/** Android 12 ignores a request for precise location that leaves out the approximate one. */
private val locationPermissions: List<String> =
    if (Build.VERSION.SDK_INT <= 32) listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION) else emptyList()
private fun Context.has(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

@Stable
internal class Readiness(
    private val app: Context,
    private val activity: Activity?,
    private val askPermissions: ManagedActivityResultLauncher<Array<String>, Map<String, Boolean>>,
    private val askBluetooth: ManagedActivityResultLauncher<Intent, ActivityResult>,
    private val askNotifications: ManagedActivityResultLauncher<String, Boolean>,
) {
    val permissions = requiredPermissions()
    var granted by mutableStateOf(permissions.all(app::has)); private set
    /** "Don't ask again": only App info helps. */
    var permanentlyDenied by mutableStateOf(false); private set
    var locationGranted by mutableStateOf(true); private set
    var locationDenied by mutableStateOf(false); private set
    var localNetworkAllowed by mutableStateOf(true); private set
    var notificationsOn by mutableStateOf(true); private set
    var bluetoothOn by mutableStateOf(false); private set
    /** Being connected does not matter: files travel over a hotspot, which BeamOver opens or joins itself. */
    var wifiOn by mutableStateOf(true); private set
    var locationOn by mutableStateOf(true); private set

    val canDiscover get() = granted && bluetoothOn

    init { refresh() }

    fun refresh() {
        granted = permissions.all(app::has)
        if (granted) permanentlyDenied = false
        locationGranted = !locationIsForFiles || app.has(Manifest.permission.ACCESS_FINE_LOCATION)
        if (locationGranted) locationDenied = false
        localNetworkAllowed = Build.VERSION.SDK_INT < 37 || app.has(Manifest.permission.ACCESS_LOCAL_NETWORK)
        notificationsOn = NotificationManagerCompat.from(app).areNotificationsEnabled()
        bluetoothOn = app.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        wifiOn = app.getSystemService(WifiManager::class.java)?.isWifiEnabled != false
        locationOn = !hotspotNeedsLocation || Net.isLocationEnabled(app)
    }

    fun onPermissionsResult(result: Map<String, Boolean>) {
        refresh()
        // Right after a request, "no rationale" for a denied permission means the dialog was suppressed.
        fun barred(permission: String) = result[permission] == false && activity?.shouldShowRequestPermissionRationale(permission) == false
        // Each card by its own permissions, and only if they were asked for this time.
        if (permissions.any(result::containsKey)) permanentlyDenied = !granted && permissions.any(::barred)
        if (Manifest.permission.ACCESS_FINE_LOCATION in result) locationDenied = !locationGranted && barred(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun requestPermissions() {
        if (permanentlyDenied) openAppInfo()
        else runCatching { askPermissions.launch((permissions + locationPermissions).distinct().toTypedArray()) }
    }

    fun requestLocation() {
        if (locationDenied) openAppInfo()
        else runCatching { askPermissions.launch(locationPermissions.toTypedArray()) }
    }

    fun offerNotifications() {
        if (Build.VERSION.SDK_INT < 33 || app.has(Manifest.permission.POST_NOTIFICATIONS)) return
        if (BeamOverSettings.backgroundReceiveEnabled(app) && BeamOverSettings.mayAskForNotifications(app)) runCatching { askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    fun openNotifications() { open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)) }

    private fun openAppInfo() = open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", app.packageName, null)))

    /**
     * Bluetooth settings if we may not ask (no CONNECT permission yet). Returns whether the dialog, which reports back,
     * was the one.
     */
    fun enableBluetooth(): Boolean {
        val mayAsk = Build.VERSION.SDK_INT < 31 || app.has(Manifest.permission.BLUETOOTH_CONNECT)
        val asked = mayAsk && runCatching { askBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }.isSuccess
        if (!asked) open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        return asked
    }

    fun openWifi() {
        if (!open(Intent(Settings.Panel.ACTION_WIFI))) open(Intent(Settings.ACTION_WIFI_SETTINGS))
    }

    fun openLocation() { open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }

    private fun open(intent: Intent): Boolean {
        val context = activity ?: app.also { intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return runCatching { context.startActivity(intent) }.isSuccess
    }
}

@Composable
internal fun rememberReadiness(): Readiness {
    val context = LocalContext.current
    val activity = LocalActivity.current
    // The launchers need the state and the state needs the launchers; results only arrive after composition.
    lateinit var state: Readiness
    var permissionDialog by rememberSaveable { mutableStateOf(false) }
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        state.onPermissionsResult(it)
        permissionDialog = false
    }
    var bluetoothDialog by rememberSaveable { mutableStateOf(false) }
    val askBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { state.refresh(); bluetoothDialog = false }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        state.refresh()
        // The running service's own notification was not shown before the grant.
        if (granted && BeamOverSettings.backgroundReceiveEnabled(context)) BeamOverService.start(context)
    }
    state = remember { Readiness(context.applicationContext, activity, askPermissions, askBluetooth, askNotifications) }

    DisposableEffect(state) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = state.refresh()
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(context.applicationContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.applicationContext.unregisterReceiver(receiver) }
    }
    // Permissions have no broadcast: they can change in Settings while we are in the background.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { state.refresh() }

    // Once per launch: if declined, the card stays instead.
    var askedPermissions by rememberSaveable { mutableStateOf(false) }
    var askedBluetooth by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state) {
        if (!(state.granted && state.locationGranted) && !askedPermissions) {
            askedPermissions = true
            permissionDialog = true
            state.requestPermissions()
        }
    }
    // Decided once: Bluetooth turned off later on purpose only gets the card. Not while permissions are still asked for:
    // up to Android 12L, location may be missing although `granted`.
    LaunchedEffect(state.granted, permissionDialog, bluetoothDialog) {
        if (!state.granted || permissionDialog || bluetoothDialog) return@LaunchedEffect
        if (!askedBluetooth) {
            askedBluetooth = true
            if (!state.bluetoothOn && state.enableBluetooth()) {
                bluetoothDialog = true
                return@LaunchedEffect
            }
        }
        state.offerNotifications()
    }
    return state
}
