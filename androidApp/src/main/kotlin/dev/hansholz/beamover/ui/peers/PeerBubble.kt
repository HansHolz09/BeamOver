@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.peers

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import dev.hansholz.beamover.Formats
import dev.hansholz.beamover.R
import dev.hansholz.beamover.core.DeviceKind
import dev.hansholz.beamover.core.Initials
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.transfer.TransferState
import dev.hansholz.beamover.ui.CheckCode
import dev.hansholz.beamover.ui.ContextMenu
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.MenuEntry
import dev.hansholz.beamover.ui.OutgoingSend
import dev.hansholz.beamover.ui.RollingText
import dev.hansholz.beamover.ui.SteadyState
import dev.hansholz.beamover.ui.onRightClick
import dev.hansholz.beamover.ui.received.shown
import dev.hansholz.beamover.ui.rememberLiveProgress
import dev.hansholz.beamover.ui.speedText
import dev.hansholz.beamover.ui.theme.card
import dev.hansholz.beamover.ui.theme.morphBackground
import dev.hansholz.beamover.ui.theme.screen
import kotlinx.coroutines.delay

private enum class Ring { NONE, BUSY, PROGRESS, DONE, FAILED }

private fun ringFor(state: TransferState?): Ring = when {
    state == null -> Ring.NONE
    state.phase == Phase.DONE -> Ring.DONE
    state.phase == Phase.FAILED -> Ring.FAILED
    state.progress != null -> Ring.PROGRESS
    else -> Ring.BUSY
}

private val AvatarBox = 80.dp

/** Not observable, so writing it never recomposes. */
private class LastValue<T : Any> { var value: T? = null }

internal enum class PeerBadge(@DrawableRes val icon: Int, @StringRes val label: Int) {
    ANDROID(R.drawable.ic_sym_android, R.string.badge_android),
    IPHONE(R.drawable.ic_sym_phone_iphone, R.string.badge_iphone),
    LAPTOP(R.drawable.ic_sym_laptop, R.string.badge_computer),
    TABLET(R.drawable.ic_sym_tablet, R.string.badge_tablet),
    /** The LocalSend logo (Apache-2.0, see the settings). */
    LOCALSEND(R.drawable.ic_localsend_logo, R.string.badge_localsend);

    companion object {
        fun of(platform: Platform?, kind: DeviceKind? = null): PeerBadge? = when {
            kind == DeviceKind.COMPUTER -> LAPTOP
            kind == DeviceKind.TABLET -> TABLET
            platform == Platform.ANDROID -> ANDROID
            platform == Platform.IOS -> IPHONE
            else -> null
        }
    }
}

@Composable
internal fun PeerBubble(
    name: String,
    key: String,
    badge: PeerBadge?,
    latest: () -> TransferState?,
    send: OutgoingSend?,
    onClick: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    /** Something is held over it that it would send. */
    dropping: Boolean = false,
) {
    val locale = LocalConfiguration.current.locales[0]
    val palette = avatarPalettes[(name.hashCode() and 0x7fffffff) % avatarPalettes.size]
    // Another digit of the hash than the palette's, so shape and color vary independently.
    val shape = avatarShapes[(name.hashCode() and 0x7fffffff) / avatarPalettes.size % avatarShapes.size]
    val state by remember(latest) { derivedStateOf(SteadyState) { latest() } }
    val ring = ringFor(state)
    val haptics = LocalHaptics.current
    val cancel = { haptics.dismissed(key); onCancel() }
    val running = state?.isFinished == false
    val live = rememberLiveProgress(
        key = send?.id ?: key,
        progress = { latest()?.progress },
        moving = state?.progress != null,
        done = state?.phase == Phase.DONE,
        totalBytes = send?.totalBytes ?: 0L,
    )
    val scale by animateFloatAsState(
        targetValue = if (dropping) 1.12f else if (ring == Ring.BUSY || ring == Ring.PROGRESS) 0.86f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "squeeze",
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val round by animateFloatAsState(
        targetValue = if (pressed || dropping || ring == Ring.BUSY || ring == Ring.PROGRESS) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "shape",
    )
    val halo by animateFloatAsState(if (dropping) 1f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "halo")
    val haloColor = MaterialTheme.colorScheme.primary
    val morph = remember(shape) { Morph(shape, MaterialShapes.Circle) }
    val nameStyle = MaterialTheme.typography.labelLarge
    val statusStyle = MaterialTheme.typography.labelSmall
    // Opens when a transfer starts and closes a few seconds after the status is gone, so a quick next send doesn't make
    // the row go up and down.
    val nameBlock = with(LocalDensity.current) { nameStyle.lineHeight.toDp() * 2 }
    val statusBlock = with(LocalDensity.current) { statusStyle.lineHeight.toDp() * 2 } + 2.dp
    var holdsStatusRoom by remember { mutableStateOf(state != null) }
    LaunchedEffect(state != null) {
        if (state != null) holdsStatusRoom = true
        else if (holdsStatusRoom) {
            delay(3_000)
            holdsStatusRoom = false
        }
    }
    // Wider with a large font, so a name like "MacBook Air" breaks between its words, not inside one.
    val width = 92.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)
    var menu by remember { mutableStateOf<Offset?>(null) }
    // One button for screen readers. Only the rounded ripple is a layer of its own, under the content.
    Box(
        modifier.width(width).onRightClick { menu = it }.combinedClickable(
            interactionSource = interaction, indication = null,
            // Its own vibration is off: the cancel already answers with one.
            onClick = onClick, onLongClick = if (running) cancel else null, hapticFeedbackEnabled = false,
            // Screen readers announce only what does something: a busy device takes no second send.
            onClickLabel = if (running) null else stringResource(R.string.a11y_send_to, name),
            onLongClickLabel = if (running) stringResource(R.string.action_cancel) else null,
        ),
    ) {
    ContextMenu(menu, { menu = null }) {
        listOf(
            if (running) MenuEntry(R.string.action_cancel, R.drawable.ic_sym_close, onClick = cancel)
            else MenuEntry(R.string.action_send, R.drawable.ic_sym_near_me, onClick = onClick),
        )
    }
    Box(Modifier.matchParentSize().clip(MaterialTheme.shapes.extraLarge).indication(interaction, LocalIndication.current))
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    ) {
        Box(
            Modifier.size(AvatarBox).drawBehind {
                if (halo > 0f) drawCircle(haloColor, radius = 34.dp.toPx() * 1.12f + 5.dp.toPx() * halo, alpha = halo.coerceIn(0f, 1f), style = Stroke(3.dp.toPx()))
            },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(68.dp)
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .morphBackground(morph, Brush.linearGradient(palette)) { round },
                contentAlignment = Alignment.Center,
            ) {
                Text(Initials.of(name), color = inkFor(palette), style = MaterialTheme.typography.titleLargeEmphasized, modifier = Modifier.clearAndSetSemantics {})
            }
            AnimatedContent(
                targetState = ring,
                transitionSpec = {
                    val rings = setOf(Ring.BUSY, Ring.PROGRESS)
                    if (initialState in rings && targetState in rings) fadeIn(tween(220)) togetherWith fadeOut(tween(220))
                    else (fadeIn(tween(220)) + scaleIn(tween(260), initialScale = 0.85f)) togetherWith
                        (fadeOut(tween(260)) + scaleOut(tween(260), targetScale = 1.08f))
                },
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
                label = "ring",
            ) { shown ->
                Box(Modifier.fillMaxSize()) {
                    when (shown) {
                        Ring.NONE -> Unit
                        Ring.BUSY -> CircularWavyProgressIndicator(Modifier.fillMaxSize())
                        Ring.PROGRESS -> CircularWavyProgressIndicator(progress = { live.fraction }, modifier = Modifier.fillMaxSize())
                        Ring.DONE -> PopBadge(R.drawable.ic_sym_check, MaterialTheme.colorScheme.primary)
                        Ring.FAILED -> PopBadge(R.drawable.ic_sym_error, MaterialTheme.colorScheme.error)
                    }
                }
            }
            badge?.let {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.card,
                    modifier = Modifier.align(Alignment.BottomEnd).size(26.dp),
                ) {
                    // The LocalSend mark is cropped to its shape, so it gets a little more room than the symbols.
                    Icon(painterResource(it.icon), contentDescription = stringResource(it.label), modifier = Modifier.padding(if (it == PeerBadge.LOCALSEND) 5.5.dp else 5.dp))
                }
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = running,
                enter = fadeIn(tween(180)) + scaleIn(spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium), initialScale = 0.4f),
                exit = fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 0.6f),
                modifier = Modifier.align(Alignment.TopStart),
            ) {
                CancelBadge(cancel)
            }
        }
        Spacer(Modifier.height(6.dp))
        Column(
            Modifier.fillMaxWidth()
                .animateContentSize(spring(stiffness = Spring.StiffnessMediumLow))
                .heightIn(min = if (holdsStatusRoom) nameBlock + statusBlock else nameBlock),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                name, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                style = nameStyle.copy(fontWeight = FontWeight.SemiBold, lineBreak = LineBreak.Heading, hyphens = Hyphens.Auto),
            )
            // While the status fades away (state == null), keep showing the last one instead of rolling to "".
            val lastState = remember { LastValue<TransferState>() }
            AnimatedVisibility(state != null, enter = fadeIn(tween(200)), exit = fadeOut(tween(300))) {
                val shown = (state ?: lastState.value) ?: return@AnimatedVisibility
                val color = if (shown.phase == Phase.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                shown.check?.let {
                    // Both lines stay within the room of the status; only a failure needs a second line for its reason.
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CheckCode(it, style = statusStyle, color = MaterialTheme.colorScheme.onSurface)
                        val text by remember(latest, live) {
                            derivedStateOf {
                                val now = latest() ?: lastState.value ?: shown
                                if (ringFor(now) == Ring.PROGRESS) now.note ?: Formats.percent(locale, live.percent / 100f) else now.detail
                            }
                        }
                        RollingText(text, style = statusStyle, color = color, maxLines = if (shown.phase == Phase.FAILED) 2 else 1, textAlign = TextAlign.Center)
                    }
                    return@AnimatedVisibility
                }
                if (ringFor(shown) == Ring.PROGRESS) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(shown.note ?: Formats.percent(locale, live.percent / 100f), style = statusStyle, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                        val rate = listOfNotNull(speedText(live), live.secondsLeft?.let { Formats.duration(locale, it) }).joinToString(" · ")
                        // Two lines only with a large font: speed and time left then do not fit in one.
                        RollingText(rate, style = statusStyle, color = color, maxLines = 2, textAlign = TextAlign.Center)
                    }
                } else {
                    val detail by remember(latest) { derivedStateOf { latest()?.detail } }
                    RollingText(detail ?: shown.detail, style = statusStyle, color = color, maxLines = 2, textAlign = TextAlign.Center)
                }
            }
            if (state != null) lastState.value = state
        }
    }
    }
}

@Composable
private fun CancelBadge(onCancel: () -> Unit) {
    val label = stringResource(R.string.action_cancel)
    Surface(
        onClick = onCancel,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.size(26.dp).semantics { contentDescription = label },
    ) {
        Icon(painterResource(R.drawable.ic_sym_close), null, modifier = Modifier.padding(5.dp))
    }
}

@Composable
private fun PopBadge(@DrawableRes icon: Int, color: Color) {
    val pop = remember { Animatable(0f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)) }
    Box(Modifier.size(AvatarBox)) {
        Surface(
            shape = MaterialShapes.Cookie9Sided.toShape(),
            color = color,
            modifier = Modifier.align(Alignment.TopEnd).size(28.dp).graphicsLayer { scaleX = pop.value; scaleY = pop.value },
        ) {
            Icon(painterResource(icon), null, tint = contentColorFor(color), modifier = Modifier.padding(5.dp))
        }
    }
}

@Composable
internal fun Searching() {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Radar(Modifier.size(88.dp))
        Column {
            Text(stringResource(R.string.searching_title), style = MaterialTheme.typography.titleMediumEmphasized)
            Text(
                stringResource(R.string.searching_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
