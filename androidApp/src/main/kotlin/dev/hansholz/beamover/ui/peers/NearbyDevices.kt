package dev.hansholz.beamover.ui.peers

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import dev.hansholz.beamover.BeamOverEngine
import dev.hansholz.beamover.R
import dev.hansholz.beamover.ble.NearbyPeer
import dev.hansholz.beamover.diagnostics.UiPreview
import dev.hansholz.beamover.localsend.LocalSendHub
import dev.hansholz.beamover.localsend.LocalSendPeer
import dev.hansholz.beamover.transfer.TransferState
import dev.hansholz.beamover.ui.OutgoingSend
import dev.hansholz.beamover.ui.SectionTitle
import dev.hansholz.beamover.ui.drop.DropState
import dev.hansholz.beamover.ui.drop.Recipient
import dev.hansholz.beamover.ui.drop.dropZone
import dev.hansholz.beamover.ui.dust.DustState
import dev.hansholz.beamover.ui.dust.dustTarget
import dev.hansholz.beamover.ui.rememberWhile
import dev.hansholz.beamover.ui.theme.screen

/** [outgoing] and [localSendOutgoing] are functions so that only the bubbles follow the progress. */
@Composable
internal fun ColumnScope.NearbyDevices(
    visible: Boolean,
    wide: Boolean,
    engine: BeamOverEngine,
    peers: List<NearbyPeer>,
    localSendPeers: List<LocalSendPeer>,
    outgoing: (key: String) -> TransferState?,
    localSendOutgoing: (key: String) -> TransferState?,
    sends: Map<String, OutgoingSend>,
    dust: DustState,
    drops: DropState,
    onSend: (Recipient) -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + expandVertically(spring(stiffness = Spring.StiffnessMediumLow)),
        exit = fadeOut() + shrinkVertically(),
    ) {
        Column {
            Box(Modifier.heightIn(min = if (wide) 48.dp else 0.dp), contentAlignment = Alignment.CenterStart) {
                SectionTitle(stringResource(R.string.section_nearby))
            }
            val anyone = peers.isNotEmpty() || localSendPeers.isNotEmpty()
            // The last bubbles fade out in their places; an empty row would cut them off at once.
            val (shownPeers, shownLocalSend) = rememberWhile(anyone, peers to localSendPeers)
            AnimatedContent(
                targetState = !anyone,
                transitionSpec = {
                    (fadeIn(tween(240, delayMillis = 60)) + scaleIn(initialScale = 0.94f))
                        .togetherWith(fadeOut(tween(150)))
                        .using(SizeTransform(clip = false))
                },
                label = "peers",
            ) { empty ->
                if (empty) Searching()
                else LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    // To the edges of the column, so a bubble scrolls out of the screen instead of being cut at the margin.
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    state = drops.devices,
                    modifier = Modifier.bleed(16.dp).then(drops.devicesModifier),
                ) {
                    items(shownPeers, key = { it.key }) { peer ->
                        val recipient = Recipient(
                            peer.key, { outgoing(peer.key)?.isFinished == false },
                            { plain, html -> engine.sendText(peer, plain, html) }, { engine.sendFiles(peer, it) },
                        )
                        PeerBubble(
                            peer.name, peer.key, PeerBadge.of(peer.platform, peer.kind), { outgoing(peer.key) }, sends[peer.key] ?: UiPreview.send(peer.key),
                            onClick = { onSend(recipient) },
                            onCancel = { engine.cancel(peer.key) },
                            dropping = drops.isOver(peer.key),
                            modifier = Modifier.animateItem().dropZone(drops, recipient).dustTarget(dust, "peer-${peer.key}", MaterialTheme.colorScheme.primary),
                        )
                    }
                    items(shownLocalSend, key = { LocalSendHub.key(it) }) { peer ->
                        val key = LocalSendHub.key(peer)
                        val recipient = Recipient(
                            key, { localSendOutgoing(key)?.isFinished == false },
                            // LocalSend messages are plain text.
                            { plain, _ -> engine.localSend.sendText(peer, plain) }, { engine.localSend.sendFiles(peer, it) },
                        )
                        PeerBubble(
                            peer.displayName, key, PeerBadge.LOCALSEND, { localSendOutgoing(key) }, sends[key],
                            onClick = { onSend(recipient) },
                            onCancel = { engine.localSend.cancel(key) },
                            dropping = drops.isOver(key),
                            modifier = Modifier.animateItem().dropZone(drops, recipient).dustTarget(dust, "peer-$key", MaterialTheme.colorScheme.primary),
                        )
                    }
                }
            }
            NamesakeNote(peers, outgoing)
        }
    }
}

/** The bubbles have no room for it. */
@Composable
private fun NamesakeNote(peers: List<NearbyPeer>, outgoing: (key: String) -> TransferState?) {
    val visible by remember(peers, outgoing) { derivedStateOf { peers.any { outgoing(it.key)?.check?.isNamesake == true } } }
    AnimatedVisibility(visible) {
        Text(
            stringResource(R.string.check_code_namesake),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun Modifier.bleed(margin: Dp) = layout { measurable, constraints ->
    val extra = margin.roundToPx()
    val placeable = measurable.measure(constraints.offset(horizontal = 2 * extra))
    layout(placeable.width - 2 * extra, placeable.height) { placeable.place(-extra, 0) }
}
