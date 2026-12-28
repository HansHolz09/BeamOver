package dev.hansholz.beamover.diagnostics

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.edit
import dev.hansholz.beamover.BuildConfig
import dev.hansholz.beamover.MainActivity
import dev.hansholz.beamover.core.Route
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Test switches, documented in docs/TECHNICAL.md ("Diagnostics"). MainActivity is exported, so in a release build any app
 * could set them: `TEST_HOOKS` disables them there.
 */
object Diagnostics {
    private const val PREFS = "debug"
    private const val FORCE_HOTSPOT = "forceHotspot"
    private const val P2P_BAND = "p2pBand"
    private const val NO_BLE = "noBle"
    private const val FORCE_HOTSPOT_AT = "forceHotspotAt"
    private const val FORCE_HOTSPOT_MS = 12 * 60 * 60_000L

    @Volatile var forceRoute: Route? = null
        private set

    fun readLaunchExtras(context: Context, intent: Intent?) {
        if (!BuildConfig.TEST_HOOKS || intent == null) return
        readUiExtras(intent)
        UiPreview.read(context, intent)
        intent.getStringExtra("forceRoute")?.let { name -> forceRoute = Route.entries.firstOrNull { it.name == name } }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (intent.hasExtra(P2P_BAND)) prefs.edit { putInt(P2P_BAND, intent.getIntExtra(P2P_BAND, 1)) }
        if (intent.hasExtra(NO_BLE)) prefs.edit { putBoolean(NO_BLE, intent.getBooleanExtra(NO_BLE, false)) }
        if (intent.hasExtra(FORCE_HOTSPOT)) {
            prefs.edit {
                putBoolean(FORCE_HOTSPOT, intent.getBooleanExtra(FORCE_HOTSPOT, false))
                putLong(FORCE_HOTSPOT_AT, System.currentTimeMillis())
            }
        }
    }

    /** Expires after [FORCE_HOTSPOT_MS]: a forgotten switch would keep the device off the LAN route. */
    fun forceHotspot(context: Context): Boolean {
        if (!BuildConfig.TEST_HOOKS) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(FORCE_HOTSPOT, false)) return false
        if (System.currentTimeMillis() - prefs.getLong(FORCE_HOTSPOT_AT, 0) < FORCE_HOTSPOT_MS) {
            Log.w("BeamOver", "forceHotspot is on: the LAN route is skipped")
            return true
        }
        prefs.edit { putBoolean(FORCE_HOTSPOT, false) }
        return false
    }

    fun noBle(context: Context): Boolean {
        if (!BuildConfig.TEST_HOOKS) return false
        val off = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(NO_BLE, false)
        if (off && !noBleLogged) { noBleLogged = true; Log.w("BeamOver", "noBle is on: BeamOver's Bluetooth stays off, only the LAN finds devices") }
        return off
    }

    @Volatile private var noBleLogged = false

    /** 0 automatic, 1 2.4 GHz, 2 5 GHz, else a channel in MHz. */
    fun p2pBand(context: Context): Int =
        if (!BuildConfig.TEST_HOOKS) 0 else context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(P2P_BAND, 0)

    @Volatile var haptics: Boolean? = null
        private set

    @Volatile var dustTier: String? = null
        private set

    val forceSingleColumn = MutableStateFlow(false)

    private fun readUiExtras(intent: Intent) {
        intent.getStringExtra("haptics")?.let { haptics = when (it) { "on" -> true; "off" -> false; else -> null } }
        intent.removeExtra("haptics")
        intent.getStringExtra("dustTier")?.let { dustTier = it.takeUnless { tier -> tier == "auto" } }
        intent.removeExtra("dustTier")
        if (intent.hasExtra("forceSingleColumn")) forceSingleColumn.value = intent.getBooleanExtra("forceSingleColumn", false)
        intent.removeExtra("forceSingleColumn")
    }
}
