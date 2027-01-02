@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.received

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.Formats
import dev.hansholz.beamover.R
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.identity.Answer
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.ui.ButtonRow
import dev.hansholz.beamover.ui.CheckCode
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.RollingText
import dev.hansholz.beamover.ui.RowButton
import dev.hansholz.beamover.ui.SteadyCards
import dev.hansholz.beamover.ui.TransferStats
import dev.hansholz.beamover.ui.rememberLiveProgress
import dev.hansholz.beamover.ui.rememberWhile
import dev.hansholz.beamover.ui.theme.ShapeTile
import dev.hansholz.beamover.ui.theme.card

private enum class Tile { ARROW, LOADING, DONE, FAILED }

/** [progress] is read apart: [transfer] does not follow it ([SteadyCards]). */
@Composable
internal fun IncomingCard(transfer: IncomingTransfer, progress: () -> Float?, acceptTrusts: Boolean, onAnswer: (Answer) -> Unit, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val count = transfer.files.size
    // Without invisible characters: a right-to-left override would make "x\u202Efdp.apk" look like a PDF.
    val what = if (count == 1) Format.safeFileName(transfer.files[0].name, stringResource(R.string.file_fallback_name)) else pluralStringResource(R.plurals.files_count, count, count)
    val total = transfer.files.sumOf { it.size }
    val size = Formats.bytes(LocalContext.current, total)
    val phase = transfer.state.phase
    val asking = phase == Phase.ASK
    val live = rememberLiveProgress(transfer.sessionId, progress, moving = transfer.state.progress != null, done = phase == Phase.DONE, totalBytes = total)
    val container by animateColorAsState(
        if (phase == Phase.FAILED) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
        label = "container",
    )
    val content by animateColorAsState(
        if (phase == Phase.FAILED) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
        label = "content",
    )
    val density = LocalDensity.current
    val haptics = LocalHaptics.current
    // The tallest the progress row has been (px); it only grows, see the row below.
    var rowHeight by remember(transfer.sessionId) { mutableIntStateOf(0) }
    Card(modifier, shape = MaterialTheme.shapes.extraLargeIncreased, colors = CardDefaults.cardColors(containerColor = container, contentColor = content)) {
        Column(
            Modifier.padding(20.dp).fillMaxWidth().animateContentSize(spring(stiffness = Spring.StiffnessMediumLow)),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val tile = when {
                    phase == Phase.DONE -> Tile.DONE
                    phase == Phase.FAILED -> Tile.FAILED
                    asking || transfer.state.progress != null -> Tile.ARROW
                    else -> Tile.LOADING
                }
                ShapeTile(
                    shape = when (tile) {
                        Tile.ARROW -> MaterialShapes.Cookie9Sided
                        Tile.LOADING -> MaterialShapes.Circle
                        Tile.DONE -> MaterialShapes.Sunny
                        Tile.FAILED -> MaterialShapes.Cookie4Sided
                    },
                    color = content,
                    modifier = Modifier.size(52.dp),
                ) { AnimatedContent(
                    targetState = tile,
                    transitionSpec = {
                        (scaleIn(spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium), initialScale = 0.4f) + fadeIn())
                            .togetherWith(scaleOut(targetScale = 0.6f) + fadeOut())
                    },
                    contentAlignment = Alignment.Center,
                    label = "icon",
                ) {
                    when (it) {
                        Tile.LOADING -> LoadingIndicator(Modifier.size(44.dp), color = container)
                        Tile.ARROW -> Icon(painterResource(R.drawable.ic_sym_download), null, Modifier.size(26.dp), tint = container)
                        Tile.DONE -> Icon(painterResource(R.drawable.ic_sym_check), null, Modifier.size(26.dp), tint = container)
                        Tile.FAILED -> Icon(painterResource(R.drawable.ic_sym_error), null, Modifier.size(26.dp), tint = container)
                    }
                } }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (asking) stringResource(R.string.incoming_asking, transfer.from, what, size)
                        else stringResource(R.string.incoming_sending, transfer.from, what),
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                    val detailStyle = MaterialTheme.typography.bodyMedium
                    when {
                        asking -> Text(transfer.state.note ?: transfer.state.detail, style = detailStyle)
                        phase == Phase.TRANSFERRING && transfer.state.progress != null -> {
                            TransferStats(live, style = detailStyle)
                            transfer.state.note?.let { Text(it, style = detailStyle) }
                        }
                        else -> RollingText(if (total == 0L && phase == Phase.FAILED) transfer.state.detail else "$size · ${transfer.state.detail}", style = detailStyle)
                    }
                    transfer.state.check?.let {
                        CheckCode(it, Modifier.padding(top = 4.dp), MaterialTheme.typography.titleSmall)
                        if (asking) Text(
                            stringResource(if (it.isNamesake) R.string.check_code_namesake else R.string.check_code_hint),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            // A question on its way out keeps the answers it had.
            val offer = rememberWhile(asking, transfer)
            AnimatedContent(
                asking,
                // Its height changes at once and the card's own animation follows.
                transitionSpec = { fadeIn(tween(220, delayMillis = 70)) togetherWith fadeOut(tween(110)) using SizeTransform(clip = false) { _, _ -> snap() } },
                label = "answers",
            ) { question ->
                if (question) Row(verticalAlignment = Alignment.CenterVertically) {
                    val quiet = ButtonDefaults.buttonColors(containerColor = content.copy(alpha = 0.12f), contentColor = content)
                    ButtonRow(
                        RowButton(stringResource(R.string.action_decline), { haptics.dismissed(transfer.sessionId); onAnswer(Answer.DECLINE) }, colors = quiet),
                        // Inverted card colors: the strongest contrast any palette offers on this card.
                        RowButton(stringResource(R.string.action_accept), { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onAnswer(Answer.ACCEPT) }, colors = ButtonDefaults.buttonColors(containerColor = content, contentColor = container)),
                        modifier = Modifier.weight(1f),
                    )
                    val once = offer.trustable && acceptTrusts
                    if (once || offer.blockable) {
                        Spacer(Modifier.width(8.dp))
                        MoreAnswers(
                            from = offer.from, once = once, block = offer.blockable, ink = content,
                            onOnce = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onAnswer(Answer.ACCEPT_ONCE) },
                            onBlock = { haptics.dismissed(transfer.sessionId); onAnswer(Answer.BLOCK) },
                        )
                    }
                }
                // The row keeps the height it had with the button (measured: it includes the 48 dp touch target), so the
                // card doesn't shrink before it leaves.
                else Row(
                    Modifier
                        .heightIn(min = maxOf(ButtonDefaults.MinHeight, with(density) { rowHeight.toDp() }))
                        .onSizeChanged { if (it.height > rowHeight) rowHeight = it.height },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val finished = transfer.state.isFinished
                    Crossfade(transfer.state.progress != null || finished, Modifier.weight(1f), label = "bar") { determinate ->
                        // In the card's ink: the default primary-on-track can vanish on primaryContainer.
                        val trackColor = content.copy(alpha = 0.24f)
                        if (determinate) LinearWavyProgressIndicator(progress = { live.fraction }, modifier = Modifier.fillMaxWidth(), color = content, trackColor = trackColor)
                        else LinearWavyProgressIndicator(Modifier.fillMaxWidth(), color = content, trackColor = trackColor)
                    }
                    AnimatedVisibility(
                        visible = !finished,
                        enter = fadeIn() + expandHorizontally(expandFrom = Alignment.Start),
                        exit = fadeOut(tween(200)) + shrinkHorizontally(spring(stiffness = Spring.StiffnessMediumLow), shrinkTowards = Alignment.End),
                    ) {
                        OnCardOutlinedButton(
                            stringResource(R.string.action_cancel), ink = content, onClick = { haptics.dismissed(transfer.sessionId); onCancel() },
                            modifier = Modifier.padding(start = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

/** In the card's own [ink]: the default primary-colored text can nearly disappear on a primaryContainer card. */
@Composable
private fun MoreAnswers(from: String, once: Boolean, block: Boolean, ink: Color, onOnce: () -> Unit, onBlock: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilledTonalIconButton(
            onClick = { open = true },
            shapes = IconButtonDefaults.shapes(),
            colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = ink.copy(alpha = 0.12f), contentColor = ink),
            modifier = Modifier.size(ButtonDefaults.MediumContainerHeight),
        ) { Icon(painterResource(R.drawable.ic_sym_more_vert), stringResource(R.string.a11y_more_answers)) }
        DropdownMenuPopup(expanded = open, onDismissRequest = { open = false }) {
            val count = listOf(once, block).count { it }
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
                if (once) DropdownMenuItem(
                    onClick = { open = false; onOnce() },
                    text = { Text(stringResource(R.string.action_accept_once)) },
                    shape = MenuDefaults.itemShape(0, count).shape,
                    leadingIcon = { Icon(painterResource(R.drawable.ic_sym_check), null, Modifier.size(MenuDefaults.LeadingIconSize)) },
                )
                if (block) DropdownMenuItem(
                    onClick = { open = false; onBlock() },
                    text = { Text(stringResource(R.string.action_block_device, from), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    shape = MenuDefaults.itemShape(count - 1, count).shape,
                    leadingIcon = { Icon(painterResource(R.drawable.ic_sym_block), null, Modifier.size(MenuDefaults.LeadingIconSize)) },
                    colors = MenuDefaults.itemColors(textColor = MaterialTheme.colorScheme.error, leadingIconColor = MaterialTheme.colorScheme.error),
                )
            }
        }
    }
}

@Composable
private fun OnCardOutlinedButton(text: String, ink: Color, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    OutlinedButton(
        onClick = onClick,
        shapes = ButtonDefaults.shapes(),
        enabled = enabled,
        modifier = modifier,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = ink, disabledContentColor = ink),
        border = BorderStroke(1.dp, ink.copy(alpha = 0.6f)),
    ) { Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}
