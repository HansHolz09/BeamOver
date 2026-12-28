package dev.hansholz.beamover.ui.received

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import dev.hansholz.beamover.R
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.ui.HistoryCardCorner
import dev.hansholz.beamover.ui.HomeActions
import dev.hansholz.beamover.ui.SectionTitle
import dev.hansholz.beamover.ui.dust.DustState
import dev.hansholz.beamover.ui.dust.dustSource
import dev.hansholz.beamover.ui.dust.dustTarget

internal fun LazyListScope.historyEntries(
    shown: List<ReceivedItem>,
    wide: Boolean,
    today: Long,
    dust: DustState,
    glide: FiniteAnimationSpec<IntOffset>?,
    onOpen: (ReceivedItem) -> Unit,
    actions: HomeActions,
) {
    if (shown.isEmpty()) item(key = "history-empty") {
        HistoryEmpty(wide, Modifier.animateItem(placementSpec = glide))
    } else {
        item(key = "history-header") {
            Row(Modifier.animateItem(placementSpec = glide), verticalAlignment = Alignment.CenterVertically) {
                SectionTitle(stringResource(R.string.section_received), Modifier.weight(1f))
                FilledTonalButton(onClick = actions::clearHistory, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.action_clear_all)) }
            }
        }
        // With a prefix: a file entry's id is the sender's, and equal keys in one list crash it.
        items(shown, key = { "entry-${it.id}" }) { item ->
            val key = "history-${item.id}"
            ReceivedCard(
                item = item,
                today = today,
                modifier = Modifier.animateItem(placementSpec = glide, fadeOutSpec = dust.fadeOutSpec(key))
                    .dustSource(dust, key)
                    .dustTarget(dust, item.id, MaterialTheme.colorScheme.primary, HistoryCardCorner),
                onOpen = { onOpen(item) },
                onEdit = { actions.editReceived(item) },
                onDelete = { actions.deleteReceived(item) },
                tell = actions::tell,
            )
        }
    }
}
