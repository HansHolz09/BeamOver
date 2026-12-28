package dev.hansholz.beamover.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SnapshotMutationPolicy
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import dev.hansholz.beamover.Formats
import dev.hansholz.beamover.R
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.transfer.TransferState
import dev.hansholz.beamover.ui.received.shown
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/** How often the figures change. Faster they roll restlessly, and rates over shorter times are noisy. */
private const val FIGURES_NS = 1_000_000_000L
/** How far (in seconds of measured rate) the bar may run ahead of the last real value. */
private const val LEAD_S = 0.75f
private const val SMOOTH_S = 0.14f
private const val STALL_NS = 2_000_000_000L

/**
 * Between the irregular updates [fraction] glides on at the measured rate, at most [LEAD_S] ahead, and never moves
 * backwards. What is shown as text ([percent], [bytes], [bytesPerSecond], [secondsLeft]) changes all at once, about
 * every [FIGURES_NS]; only the first figures and the full amount do not wait.
 */
@Stable
internal class LiveProgress(val totalBytes: Long, private val clock: () -> Long = System::nanoTime) {
    /** Read it in draw lambdas where possible: it changes every frame. */
    var fraction by mutableFloatStateOf(0f)
        private set
    var percent by mutableIntStateOf(0)
        private set
    var bytes by mutableLongStateOf(0L)
        private set
    var bytesPerSecond by mutableFloatStateOf(0f)
        private set
    var finished by mutableStateOf(false)
        private set

    private var target = 0f
    private var targetAt: Long? = null
    /** Fraction per second, smoothed. */
    private var rate = 0f
    private var sample = 0f
    private var sampleAt: Long? = null

    private var left by mutableIntStateOf(0)
    val secondsLeft: Int? get() = left.takeIf { it > 0 && !finished && bytesPerSecond > 0f }

    fun report(progress: Float) {
        if (finished) return
        val now = clock()
        val p = progress.coerceIn(0f, 1f)
        val complete = p == 1f && target < 1f
        target = max(target, p)
        targetAt = now
        val since = sampleAt?.let { now - it }
        if (since != null && since >= FIGURES_NS) {
            // Never negative: a transfer that starts over on another route reports less than before.
            val instant = ((p - sample) / (since / 1e9f)).coerceAtLeast(0f)
            // Exponential moving average: steady numbers that still follow real changes.
            rate = if (rate == 0f || bytesPerSecond == 0f) instant else rate * 0.6f + instant * 0.4f
            bytesPerSecond = rate * totalBytes
            left = if (rate > 0f) ((1f - target) / rate).roundToInt().coerceAtLeast(1) else 0
        }
        if (since == null || since >= FIGURES_NS) {
            sample = p
            sampleAt = now
            showAmount()
        } else if (complete) {
            showAmount()
        }
    }

    fun finish() {
        finished = true
        target = 1f
        showAmount()
    }

    /** From the reports, not from [fraction]: that one is still on its way when the transfer ends. */
    private fun showAmount() {
        percent = floor(target * 100 + 0.001f).toInt()
        bytes = if (target == 1f) totalBytes else (target.toDouble() * totalBytes).toLong()
    }

    suspend fun animate() {
        var lastFrame = 0L
        while (!(finished && fraction >= 0.999f)) {
            withFrameNanos { frame ->
                val dt = if (lastFrame == 0L) 0f else (frame - lastFrame) / 1e9f
                lastFrame = frame
                val silent = targetAt?.let { clock() - it } ?: 0L
                // The next sample averages over the pause.
                if (silent > STALL_NS) {
                    bytesPerSecond = 0f
                    showAmount() // no report comes that would bring the last figures up to date
                }
                val goal = if (finished) 1f else (target + (rate * silent / 1e9f).coerceIn(0f, rate * LEAD_S)).coerceAtMost(1f)
                if (goal > fraction) fraction += (goal - fraction) * (1f - exp(-dt / SMOOTH_S))
            }
        }
        fraction = 1f
    }
}

@Composable
internal fun rememberLiveProgress(key: Any, progress: () -> Float?, moving: Boolean, done: Boolean, totalBytes: Long): LiveProgress {
    val live = remember(key) { LiveProgress(totalBytes) }
    val latest by rememberUpdatedState(progress)
    LaunchedEffect(live) { snapshotFlow { latest() }.collect { p -> p?.let { live.report(it) } } }
    LaunchedEffect(live, done) { if (done) live.finish() }
    // Nothing to glide while connecting: the frame loop starts with the first real value.
    if (moving || done) LaunchedEffect(live) { live.animate() }
    return live
}

/**
 * Progress is reported up to 12 times a second. Two states that differ only in it are the same for the composition; who
 * shows it reads it where it is shown.
 */
internal object SteadyState : SnapshotMutationPolicy<TransferState?> {
    override fun equivalent(a: TransferState?, b: TransferState?): Boolean =
        a == b || a?.progress != null && b?.progress != null && a.phase == b.phase && a.note == b.note && a.check == b.check
}

internal object SteadyCards : SnapshotMutationPolicy<List<IncomingTransfer>> {
    override fun equivalent(a: List<IncomingTransfer>, b: List<IncomingTransfer>): Boolean = a.size == b.size &&
        a.indices.all { i -> a[i] === b[i] || SteadyState.equivalent(a[i].state, b[i].state) && a[i].copy(state = b[i].state) == b[i] }
}

@Composable
internal fun TransferStats(
    live: LiveProgress,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val total = remember(live, locale) { Formats.bytes(context, live.totalBytes) }
    val amount = stringResource(R.string.stats_amount, Formats.bytes(context, live.bytes), total)
    val timeLeft = live.secondsLeft?.let { stringResource(R.string.stats_time_left, Formats.duration(locale, it)) }
    val rest = listOfNotNull(speedText(live), timeLeft).joinToString(" · ")
    // With a large font, speed and time left move to a line of their own instead of being cut off.
    Layout(
        content = {
            Text(amount, style = style, color = color)
            Text(" · ", style = style, color = color, maxLines = 1)
            RollingText(rest, style = style, color = color)
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val first = measurables[0].measure(loose)
        if (rest.isEmpty()) return@Layout layout(first.width, first.height) { first.place(0, 0) }
        val separator = measurables[1].measure(loose)
        val second = measurables[2].measure(loose)
        val inOneLine = first.width + separator.width + second.width <= constraints.maxWidth && first.height == separator.height
        if (inOneLine) {
            val height = maxOf(first.height, second.height)
            layout(first.width + separator.width + second.width, height) {
                first.placeRelative(0, 0)
                separator.placeRelative(first.width, 0)
                second.placeRelative(first.width + separator.width, 0)
            }
        } else {
            layout(maxOf(first.width, second.width), first.height + second.height) {
                first.placeRelative(0, 0)
                second.placeRelative(0, first.height)
            }
        }
    }
}

@Composable
internal fun speedText(live: LiveProgress): String? {
    val perSecond = live.bytesPerSecond.takeIf { it > 0f } ?: return null
    return stringResource(R.string.stats_speed, Formats.bytes(LocalContext.current, perSecond.toLong()))
}

@Composable
internal fun RollingText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = 1,
    textAlign: TextAlign? = null,
) {
    AnimatedContent(
        targetState = text,
        transitionSpec = {
            (slideInVertically(tween(220)) { it / 2 } + fadeIn(tween(220))) togetherWith
                (slideOutVertically(tween(180)) { -it / 2 } + fadeOut(tween(140)))
        },
        contentAlignment = if (textAlign == TextAlign.Center) Alignment.TopCenter else Alignment.TopStart,
        modifier = modifier,
        label = "rolling",
    ) { Text(it, style = style, color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis, textAlign = textAlign) }
}
