@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.composer

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.Formats
import dev.hansholz.beamover.R
import dev.hansholz.beamover.files.PickedFile
import dev.hansholz.beamover.ui.Folding
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.RollingText
import dev.hansholz.beamover.ui.SegmentRow
import dev.hansholz.beamover.ui.Segments
import dev.hansholz.beamover.ui.rememberAnimatedRows
import dev.hansholz.beamover.ui.rememberWhile
import dev.hansholz.beamover.ui.theme.ShapeIcon
import dev.hansholz.beamover.ui.theme.screen

/** A list of files is one item of the screen's lazy one, so each of its rows is built. */
internal const val FILE_ROWS = 50
private const val MAX_UNFOLDING = 12

@Composable
internal fun FileList(all: List<PickedFile>, textFirst: Boolean, onRemove: (PickedFile) -> Unit) {
    val context = LocalContext.current
    var limit by remember { mutableIntStateOf(FILE_ROWS) }
    val files = remember(all, limit) { all.take(limit) }
    val hidden = all.size - files.size
    val rows = rememberAnimatedRows(files, MAX_UNFOLDING) { it.uri }
    Column {
        Folding(rows.isEmpty) { EvenPart(ofText = false, textFirst) { NoFilesNote() } }
        rows.Segments(after = if (hidden > 0) 1 else 0) { file, shapes -> FileRow(file, shapes) { onRemove(file) } }
        val shownHidden = rememberWhile(hidden > 0, hidden)
        SegmentRow(hidden > 0, files.size, files.size + 1) { shapes -> MoreFilesRow(shownHidden, shapes) { limit += FILE_ROWS } }
        val total = rememberWhile(all.isNotEmpty(), all.sumOf { it.size.coerceAtLeast(0) })
        Folding(!rows.isEmpty) {
            RollingText(
                stringResource(R.string.files_total, Formats.bytes(context, total)),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp + ListItemDefaults.SegmentedGap),
            )
        }
    }
}

@Composable
internal fun NoFilesNote() = Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
) {
    ShapeIcon(R.drawable.ic_sym_description, shape = MaterialShapes.Cookie9Sided, size = 72.dp)
    Text(
        stringResource(R.string.files_none),
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun FileRow(file: PickedFile, shapes: ListItemShapes, onRemove: () -> Unit) {
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    SegmentedListItem(
        shapes = shapes,
        verticalAlignment = Alignment.CenterVertically,
        supportingContent = { Text(if (file.size < 0) "…" else Formats.bytes(context, file.size)) },
        leadingContent = { Icon(painterResource(iconFor(file.mime)), null) },
        trailingContent = {
            IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.ContextClick); onRemove() }, shapes = IconButtonDefaults.shapes()) {
                Icon(painterResource(R.drawable.ic_sym_close), stringResource(R.string.action_remove))
            }
        },
        colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.screen),
    ) { Text(file.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) }
}

@Composable
internal fun MoreFilesRow(hidden: Int, shapes: ListItemShapes, onClick: () -> Unit) = SegmentedListItem(
    onClick = onClick,
    shapes = shapes,
    colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.screen),
) { Text(pluralStringResource(R.plurals.files_more, hidden, hidden)) }

@DrawableRes
internal fun iconFor(mime: String?): Int = when {
    mime == null -> R.drawable.ic_sym_description
    mime.startsWith("image/") -> R.drawable.ic_sym_image
    mime.startsWith("video/") -> R.drawable.ic_sym_movie
    mime.startsWith("audio/") -> R.drawable.ic_sym_audio_file
    else -> R.drawable.ic_sym_description
}
