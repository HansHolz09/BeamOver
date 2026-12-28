@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.received

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.hansholz.beamover.Formats
import dev.hansholz.beamover.R
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.files.ReceivedFile
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.ui.ContextMenu
import dev.hansholz.beamover.ui.HistoryCardCorner
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.MenuEntry
import dev.hansholz.beamover.ui.composer.FILE_ROWS
import dev.hansholz.beamover.ui.composer.MoreFilesRow
import dev.hansholz.beamover.ui.composer.iconFor
import dev.hansholz.beamover.ui.drop.neverDragged
import dev.hansholz.beamover.ui.drop.receivedDragSource
import dev.hansholz.beamover.ui.onRightClick
import dev.hansholz.beamover.ui.theme.ShapeIcon
import dev.hansholz.beamover.ui.theme.card
import dev.hansholz.beamover.ui.theme.screen
import java.util.Calendar
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun ReceivedCard(item: ReceivedItem, today: Long, onOpen: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit, tell: Tell, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHaptics.current
    var menu by remember { mutableStateOf<Offset?>(null) }
    val shape = RoundedCornerShape(HistoryCardCorner)
    val colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.card)
    val content: @Composable ColumnScope.() -> Unit = {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ShapeIcon(
                    if (item.isText) R.drawable.ic_sym_text_snippet else R.drawable.ic_sym_download,
                    shape = if (item.isText) MaterialShapes.Cookie4Sided else MaterialShapes.Cookie9Sided,
                    size = 40.dp,
                    container = MaterialTheme.colorScheme.secondaryContainer,
                    ink = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(item.from, style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        remember(item.time, today) { receivedAt(context, item.time) },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.ContextClick); onDelete() }, shapes = IconButtonDefaults.shapes(), modifier = Modifier.neverDragged()) {
                    Icon(painterResource(R.drawable.ic_sym_delete), stringResource(R.string.action_delete), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (item.isText) {
                Box(Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) { TextBody(item, maxLines = 6) }
                Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    // The buttons get what the edit icon leaves; a long "without formatting" label shrinks first.
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { copy(context, item, formatted = true, tell) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.neverDragged()) {
                            Icon(painterResource(R.drawable.ic_sym_content_copy), null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.action_copy), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (item.html != null) OutlinedButton(onClick = { copy(context, item, formatted = false, tell) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.weight(1f, fill = false).neverDragged()) {
                            Text(
                                stringResource(R.string.action_copy_plain), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                                autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = LocalTextStyle.current.fontSize),
                            )
                        }
                    }
                    FilledTonalIconButton(onClick = onEdit, shapes = IconButtonDefaults.shapes(), modifier = Modifier.neverDragged()) { Icon(painterResource(R.drawable.ic_sym_edit), stringResource(R.string.action_edit)) }
                }
            } else {
                var limit by rememberSaveable { mutableIntStateOf(FILE_ROWS) }
                val hidden = (item.files.size - limit).coerceAtLeast(0)
                val count = if (hidden > 0) limit + 1 else item.files.size
                Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    item.files.take(limit).forEachIndexed { i, file -> ReceivedFileRow(file, i, count, tell) }
                    if (hidden > 0) MoreFilesRow(hidden, ListItemDefaults.segmentedShapes(count - 1, count)) { limit += FILE_ROWS }
                }
            }
        }
    }
    Box(modifier.receivedDragSource(item).onRightClick { menu = it }) {
        if (item.isText) Card(onClick = onOpen, modifier = Modifier.fillMaxWidth(), shape = shape, colors = colors, content = content)
        else Card(Modifier.fillMaxWidth(), shape = shape, colors = colors, content = content)
        ContextMenu(menu, { menu = null }) {
            val file = item.files.singleOrNull()
            listOfNotNull(
                if (item.isText) MenuEntry(R.string.action_copy, R.drawable.ic_sym_content_copy) { copy(context, item, formatted = true, tell) } else null,
                if (item.html != null) MenuEntry(R.string.action_copy_plain, R.drawable.ic_sym_format_clear) { copy(context, item, formatted = false, tell) } else null,
                if (item.isText) MenuEntry(R.string.action_edit, R.drawable.ic_sym_edit, onClick = onEdit) else null,
                file?.let { MenuEntry(R.string.action_open, iconFor(it.mime)) { scope.launch { open(context, it, tell) } } },
                file?.let { MenuEntry(R.string.action_share, R.drawable.ic_sym_share) { scope.launch { shareFile(context, it, tell) } } },
                MenuEntry(R.string.action_delete, R.drawable.ic_sym_delete, isDanger = true) { haptics.performHapticFeedback(HapticFeedbackType.ContextClick); onDelete() },
            )
        }
    }
}

@Composable
private fun ReceivedFileRow(file: ReceivedFile, index: Int, count: Int, tell: Tell) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    SegmentedListItem(
        onClick = { scope.launch { open(context, file, tell) } },
        shapes = ListItemDefaults.segmentedShapes(index, count),
        verticalAlignment = Alignment.CenterVertically,
        supportingContent = { Text(Formats.bytes(context, file.size)) },
        leadingContent = { Icon(painterResource(iconFor(file.mime)), null) },
        trailingContent = {
            IconButton(onClick = { scope.launch { shareFile(context, file, tell) } }, shapes = IconButtonDefaults.shapes(), modifier = Modifier.neverDragged()) {
                Icon(painterResource(R.drawable.ic_sym_share), stringResource(R.string.action_share))
            }
        },
        colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.screen),
    ) { Text(Format.safeFileName(file.name, file.name), maxLines = 1, overflow = TextOverflow.MiddleEllipsis) }
}

private fun startOfToday(): Long = Calendar.getInstance().apply {
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** Also on resume: a delay does not run while the device sleeps, and BeamOver's process can live for days. */
@Composable
internal fun rememberToday(): Long {
    val context = LocalContext.current
    var today by remember { mutableLongStateOf(startOfToday()) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { today = startOfToday() }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context.applicationContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.applicationContext.unregisterReceiver(receiver) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { today = startOfToday() }
    LaunchedEffect(today) {
        val next = Calendar.getInstance().apply { timeInMillis = today; add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis
        delay((next - System.currentTimeMillis()).coerceAtLeast(0) + 1_000)
        today = startOfToday()
    }
    return today
}

private fun receivedAt(context: Context, time: Long): String =
    if (DateUtils.isToday(time)) DateFormat.getTimeFormat(context).format(time)
    else DateUtils.getRelativeDateTimeString(context, time, DateUtils.DAY_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, DateUtils.FORMAT_ABBREV_MONTH).toString()
