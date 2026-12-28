package dev.hansholz.beamover

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class BeamOverSettings(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _backgroundReceive = MutableStateFlow(prefs.getBoolean(BACKGROUND_RECEIVE, true))

    val backgroundReceive: StateFlow<Boolean> = _backgroundReceive

    private val _autoCopy = MutableStateFlow(prefs.getBoolean(AUTO_COPY, false))

    val autoCopy: StateFlow<Boolean> = _autoCopy

    private val _dustEffect = MutableStateFlow(prefs.getBoolean(DUST_EFFECT, true))

    val dustEffect: StateFlow<Boolean> = _dustEffect

    private val _hapticFeedback = MutableStateFlow(prefs.getBoolean(HAPTIC_FEEDBACK, true))

    val hapticFeedback: StateFlow<Boolean> = _hapticFeedback

    private val _textFirst = MutableStateFlow(prefs.getBoolean(TEXT_FIRST, false))

    val textFirst: StateFlow<Boolean> = _textFirst

    fun setTextFirst(on: Boolean) {
        prefs.edit { putBoolean(TEXT_FIRST, on) }
        _textFirst.value = on
    }

    fun setHapticFeedback(on: Boolean) {
        prefs.edit { putBoolean(HAPTIC_FEEDBACK, on) }
        _hapticFeedback.value = on
    }

    fun setDustEffect(on: Boolean) {
        prefs.edit { putBoolean(DUST_EFFECT, on) }
        _dustEffect.value = on
    }

    fun setAutoCopy(on: Boolean) {
        prefs.edit { putBoolean(AUTO_COPY, on) }
        _autoCopy.value = on
    }

    fun setBackgroundReceive(on: Boolean) {
        prefs.edit { putBoolean(BACKGROUND_RECEIVE, on) }
        _backgroundReceive.value = on
        if (on) BeamOverService.start(context)
    }

    companion object {
        internal const val PREFS = "beamover-settings"
        private const val BACKGROUND_RECEIVE = "backgroundReceive"
        private const val AUTO_COPY = "autoCopy"
        private const val DUST_EFFECT = "dustEffect"
        private const val HAPTIC_FEEDBACK = "hapticFeedback"
        private const val TEXT_FIRST = "textFirst"
        private const val ASKED_NOTIFICATIONS = "askedNotifications"

        /** Read when an effect starts; SharedPreferences keeps the values in memory. */
        fun dustEffectEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(DUST_EFFECT, true)

        fun backgroundReceiveEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(BACKGROUND_RECEIVE, true)

        /** True the first time only. */
        fun mayAskForNotifications(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean(ASKED_NOTIFICATIONS, false)) return false
            prefs.edit { putBoolean(ASKED_NOTIFICATIONS, true) }
            return true
        }

        fun autoCopyEnabled(context: Context): Boolean =
            runCatching { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getBoolean(AUTO_COPY, false) }.getOrNull() ?: false
    }
}
