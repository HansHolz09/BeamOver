// The primitives of newer Android versions are mere numbers in the patterns; nothing plays or asks about them without a
// version check.
@file:SuppressLint("InlinedApi")

package dev.hansholz.beamover.ui

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibrationEffect.Composition
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.hansholz.beamover.BeamOverEngine
import dev.hansholz.beamover.diagnostics.Diagnostics
import dev.hansholz.beamover.diagnostics.UiPreview
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.transfer.TransferState
import dev.hansholz.beamover.ui.theme.card
import dev.hansholz.beamover.ui.theme.screen
import kotlin.math.PI
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** The haptic language is described in docs/TECHNICAL.md, "Haptic feedback". */

internal data class Beat(val primitive: Int, val scale: Float, val delayMs: Int = 0)

/**
 * The least important first: of two at about the same time the later one in this list wins. [alert]: comes unasked, so it
 * follows the settings for notifications instead of those for touch.
 */
internal enum class Signal(val alert: Boolean, vararg val beats: Beat) {
    DUST(false, *Array(10) { i -> Beat(Composition.PRIMITIVE_LOW_TICK, 0.28f - 0.025f * i, if (i == 0) 0 else 30 + 12 * i) }),
    CONNECTED(false, Beat(Composition.PRIMITIVE_TICK, 0.5f)),
    SENT(false, Beat(Composition.PRIMITIVE_TICK, 0.4f), Beat(Composition.PRIMITIVE_CLICK, 0.6f, 80)),
    TEXT(true, Beat(Composition.PRIMITIVE_TICK, 0.4f), Beat(Composition.PRIMITIVE_CLICK, 0.6f, 80)),
    LANDED(false, Beat(Composition.PRIMITIVE_TICK, 0.35f), Beat(Composition.PRIMITIVE_TICK, 0.6f, 70), Beat(Composition.PRIMITIVE_CLICK, 0.9f, 90)),
    FAILED(false, Beat(Composition.PRIMITIVE_CLICK, 0.8f), Beat(Composition.PRIMITIVE_TICK, 0.45f, 100)),
    QUESTION(true, Beat(Composition.PRIMITIVE_CLICK, 0.7f), Beat(Composition.PRIMITIVE_CLICK, 0.7f, 130));

    val lengthMs: Int get() = beats.sumOf { it.delayMs + 15 }
}

internal data class VibratorFacts(
    val hasVibrator: Boolean,
    val amplitudeControl: Boolean,
    /** Always false on Android 10, which has no primitives. */
    val primitives: Boolean,
    val clickMs: Int? = null,
    val tickMs: Int? = null,
    val resonanceHz: Float? = null,
    val qFactor: Float? = null,
    val envelopes: Boolean = false,
) {
    /**
     * A cheap motor turns every light tick into a buzz, so in doubt the answer is no. Android 10 is out: amplitude
     * control alone is also claimed for spinning weights. Envelope effects (Android 16) need frequency control, which no
     * simple motor has. A click takes 10 to 30 ms on a good motor; 0 for a "supported" one is none. A pulse rings for
     * about Q / (pi * f).
     */
    fun goodEnough(): Boolean {
        if (!hasVibrator || !amplitudeControl || !primitives) return false
        if (envelopes) return true
        if (clickMs != null && clickMs !in 1..60) return false
        if (tickMs != null && tickMs !in 1..40) return false
        val hz = resonanceHz?.takeIf { it.isFinite() && it > 0 } ?: return true
        if (hz !in 50f..350f) return false
        val q = qFactor?.takeIf { it.isFinite() && it > 0 } ?: return true
        return q / (PI * hz) <= 0.1
    }

    companion object {
        @SuppressLint("WrongConstant") // lint cannot follow the constants through the array
        fun of(vibrator: Vibrator?): VibratorFacts {
            if (vibrator == null || !vibrator.hasVibrator()) return VibratorFacts(hasVibrator = false, amplitudeControl = false, primitives = false)
            val used = Signal.entries.flatMap { s -> s.beats.map { available(it.primitive) } }.distinct().toIntArray()
            val durations = if (Build.VERSION.SDK_INT >= 31) vibrator.getPrimitiveDurations(Composition.PRIMITIVE_CLICK, Composition.PRIMITIVE_TICK) else null
            return VibratorFacts(
                hasVibrator = true,
                amplitudeControl = vibrator.hasAmplitudeControl(),
                primitives = Build.VERSION.SDK_INT >= 30 && vibrator.areAllPrimitivesSupported(*used),
                clickMs = durations?.get(0),
                tickMs = durations?.get(1),
                resonanceHz = if (Build.VERSION.SDK_INT >= 34) vibrator.resonantFrequency else null,
                qFactor = if (Build.VERSION.SDK_INT >= 34) vibrator.qFactor else null,
                envelopes = Build.VERSION.SDK_INT >= 36 && vibrator.areEnvelopeEffectsSupported(),
            )
        }
    }
}

/** The low tick came with Android 12. */
private fun available(primitive: Int) =
    if (primitive == Composition.PRIMITIVE_LOW_TICK && Build.VERSION.SDK_INT < 31) Composition.PRIMITIVE_TICK else primitive

/**
 * Times in ms. Only a more important signal may cut in; the same one comes at most once a second, and never more than
 * [MAX_IN_WINDOW] in ten seconds.
 */
internal class Coalescer {
    private var current = Signal.DUST
    private var quietUntil = Long.MIN_VALUE
    private val last = HashMap<Signal, Long>()
    private val recent = ArrayDeque<Long>()

    fun admit(signal: Signal, now: Long): Boolean {
        if (now < quietUntil && signal <= current) return false
        last[signal]?.let { if (now - it < SAME_MS) return false }
        while (recent.isNotEmpty() && now - recent.first() >= WINDOW_MS) recent.removeFirst()
        if (recent.size >= MAX_IN_WINDOW) return false
        // Deleting a lot must not use up the room for an offer: dust keeps to the limit, but doesn't count.
        if (signal != Signal.DUST) recent += now
        felt(signal, now)
        return true
    }

    /** The answer to a touch already said as much as [signal] would. */
    fun felt(signal: Signal, now: Long) {
        current = signal
        last[signal] = now
        quietUntil = now + signal.lengthMs + GAP_MS
    }

    companion object {
        const val GAP_MS = 250L
        const val SAME_MS = 1_000L
        const val WINDOW_MS = 10_000L
        const val MAX_IN_WINDOW = 6
    }
}

/** What was there at the first look is not news. */
internal class TransferBeats(private val incoming: Boolean) {
    private class Seen(var phase: Phase? = null, var flowing: Boolean = false, var dismissed: Boolean = false)

    private var started = false
    private val seen = HashMap<String, Seen>()

    fun update(states: Map<String, TransferState>): Signal? {
        val signals = states.mapNotNull { (key, state) -> next(seen.getOrPut(key) { Seen() }, state) }
        seen.keys.retainAll(states.keys)
        return signals.maxOrNull().takeIf { started }.also { started = true }
    }

    private fun next(seen: Seen, state: TransferState): Signal? {
        val before = seen.phase
        val begins = before == null || (before.isEnd && !state.isFinished)
        if (begins) { seen.flowing = false; seen.dismissed = false }
        seen.phase = state.phase
        val flows = state.phase == Phase.TRANSFERRING && state.progress != null && !seen.flowing
        if (flows) seen.flowing = true
        return when {
            state.isFinished -> when {
                before?.isEnd == true -> null
                // Only files report progress; a text has none.
                state.phase == Phase.DONE -> if (incoming || seen.flowing) Signal.LANDED else Signal.SENT
                else -> Signal.FAILED.takeUnless { seen.dismissed }
            }
            incoming && state.phase == Phase.ASK -> Signal.QUESTION.takeIf { before != Phase.ASK }
            // Without a question the card itself is the news. After one, the tap on Accept has been answered already.
            incoming -> Signal.CONNECTED.takeIf { begins }
            else -> Signal.CONNECTED.takeIf { flows }
        }
    }

    /** The user stops [key] themselves, so its end is no news. False if there is nothing to stop. */
    fun dismiss(key: String): Boolean {
        val running = seen[key]?.takeIf { it.phase?.isEnd == false && !it.dismissed } ?: return false
        running.dismissed = true
        return true
    }

    private val Phase.isEnd get() = this == Phase.DONE || this == Phase.FAILED
}

/**
 * Takes the place of Compose's [HapticFeedback], so its own vibrations (long presses, text handles) follow the setting,
 * too. Main thread only.
 */
internal class Haptics(
    private val context: Context,
    private val enabled: StateFlow<Boolean>,
    private val lifecycle: Lifecycle,
    private val touch: HapticFeedback,
) : HapticFeedback {
    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else context.getSystemService(Vibrator::class.java)
    private val goodEnough by lazy {
        VibratorFacts.of(vibrator).let { facts -> facts.goodEnough().also { Log.i(TAG, "${if (it) "on" else "none on this device"}: $facts") } }
    }
    private val coalescer = Coalescer()
    private val sends = TransferBeats(incoming = false)
    private val receives = TransferBeats(incoming = true)

    val available: Boolean get() = Diagnostics.haptics ?: goodEnough

    private val on: Boolean get() = enabled.value && available

    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
        if (!on) return
        when (hapticFeedbackType) {
            HapticFeedbackType.Confirm -> coalescer.felt(Signal.CONNECTED, SystemClock.uptimeMillis())
            HapticFeedbackType.Reject -> coalescer.felt(Signal.FAILED, SystemClock.uptimeMillis())
        }
        if (Diagnostics.haptics != null) Log.d(TAG, "touch $hapticFeedbackType")
        touch.performHapticFeedback(hapticFeedbackType)
    }

    fun toggled(on: Boolean) = performHapticFeedback(if (on) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)

    fun dismissed(key: String) {
        if (sends.dismiss(key) || receives.dismiss(key)) performHapticFeedback(HapticFeedbackType.Reject)
    }

    /**
     * Watches the engine itself, not the state on screen: that stands still while BeamOver is not visible, and would
     * bring what happened meanwhile as news.
     */
    suspend fun follow(engine: BeamOverEngine) = coroutineScope {
        val localSend = engine.localSend
        launch { engine.textArrived.collect { play(Signal.TEXT) } }
        launch { localSend.pinRequest.drop(1).collect { if (it != null) play(Signal.QUESTION) } }
        launch {
            combine(engine.outgoing, localSend.outgoing, UiPreview.outgoing) { a, b, c -> a + b + c }
                .collect { sends.update(it)?.let(::play) }
        }
        launch {
            combine(engine.incoming, localSend.incoming, UiPreview.incoming) { a, b, c -> (a + b + c).filterNot { it.isQuiet && it.state.phase == Phase.ASK }.associate { it.sessionId to it.state } }
                .collect { receives.update(it)?.let(::play) }
        }
    }

    fun play(signal: Signal) {
        if (Build.VERSION.SDK_INT < 30 || !on || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (!coalescer.admit(signal, SystemClock.uptimeMillis())) return
        if (Diagnostics.haptics != null) Log.d(TAG, "play $signal")
        vibrate(compose(signal), signal.alert)
    }

    @RequiresApi(30)
    private fun compose(signal: Signal): VibrationEffect = VibrationEffect.startComposition()
        .also { c -> signal.beats.forEach { c.addPrimitive(available(it.primitive), it.scale, it.delayMs) } }
        .compose()

    /** With the usage the system needs to apply its own settings, battery saver and Do Not Disturb. */
    private fun vibrate(effect: VibrationEffect, alert: Boolean) {
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator?.vibrate(effect, VibrationAttributes.createForUsage(if (alert) VibrationAttributes.USAGE_NOTIFICATION else VibrationAttributes.USAGE_TOUCH))
            return
        }
        // Up to Android 12L an app has to look at the touch feedback setting itself.
        @Suppress("DEPRECATION")
        if (!alert && Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0) return
        val usage = if (alert) AudioAttributes.USAGE_NOTIFICATION else AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
        @Suppress("DEPRECATION")
        vibrator?.vibrate(effect, AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
    }

    private companion object { const val TAG = "BeamOverHaptics" }
}

internal val LocalHaptics = staticCompositionLocalOf<Haptics> { error("ProvideHaptics is missing") }

@Composable
internal fun ProvideHaptics(enabled: StateFlow<Boolean>, content: @Composable () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val touch = LocalHapticFeedback.current
    val haptics = remember(lifecycle, touch) { Haptics(context, enabled, lifecycle, touch) }
    CompositionLocalProvider(LocalHaptics provides haptics, LocalHapticFeedback provides haptics, content = content)
}

/** Each sheet or dialog is a window that brings its own [LocalHapticFeedback], past the setting. */
@Composable
internal fun HapticsInWindow(content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalHapticFeedback provides LocalHaptics.current, content = content)
