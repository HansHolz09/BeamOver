package dev.hansholz.beamover.localsend

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class LocalSendSettings(context: Context) {
    private val prefs = context.getSharedPreferences("localsend", Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, true))
    val enabled: StateFlow<Boolean> = _enabled

    private val _pin = MutableStateFlow(prefs.getString(KEY_PIN, null)?.takeIf { it.isNotEmpty() })
    val pin: StateFlow<String?> = _pin

    fun setEnabled(value: Boolean) {
        prefs.edit { putBoolean(KEY_ENABLED, value) }
        _enabled.value = value
    }

    fun setPin(value: String?) {
        val pin = value?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit { putString(KEY_PIN, pin) }
        _pin.value = pin
    }

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_PIN = "pin"
    }
}
