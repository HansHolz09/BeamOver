@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.composer

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonShapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.mohamedrejeb.richeditor.model.RichTextState
import com.mohamedrejeb.richeditor.ui.material3.RichTextEditor
import com.mohamedrejeb.richeditor.ui.material3.RichTextEditorDefaults
import dev.hansholz.beamover.R
import dev.hansholz.beamover.files.PickedFile
import dev.hansholz.beamover.ui.ButtonRow
import dev.hansholz.beamover.ui.IconLabel
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.RowButton
import dev.hansholz.beamover.ui.drop.DropHint
import dev.hansholz.beamover.ui.theme.card
import dev.hansholz.beamover.ui.theme.screen

@Composable
internal fun Composer(
    /** 0 = text, 1 = files, in whatever order the tabs are. */
    mode: Int,
    onMode: (Int) -> Unit,
    textFirst: Boolean,
    editor: RichTextState,
    dock: FormatDock,
    files: List<PickedFile>,
    onRemove: (PickedFile) -> Unit,
    onPickMedia: () -> Unit,
    onPickDocuments: () -> Unit,
    onPaste: () -> Unit,
    onClear: () -> Unit,
    /** Something is held over the window that would land here. */
    dropping: Boolean,
    modifier: Modifier = Modifier,
) = Box(modifier) {
    Card(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLargeIncreased,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.card),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ModeSwitch(
                mode = mode,
                tabs = listOf(
                    ModeTab(0, R.drawable.ic_sym_text_fields, stringResource(R.string.tab_text)),
                    ModeTab(
                        1, R.drawable.ic_sym_description,
                        if (files.isEmpty()) stringResource(R.string.tab_files) else stringResource(R.string.tab_files_count, files.size),
                    ),
                ).let { if (textFirst) it else it.reversed() },
                onMode = onMode,
            )
            AnimatedContent(
                targetState = mode,
                transitionSpec = {
                    val direction = if ((targetState > initialState) == textFirst) 1 else -1
                    val slide = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntOffset.VisibilityThreshold)
                    (slideInHorizontally(slide) { direction * it / 5 } + fadeIn(tween(220, delayMillis = 70)))
                        .togetherWith(slideOutHorizontally(slide) { -direction * it / 5 } + fadeOut(tween(110)))
                        .using(SizeTransform(clip = false) { _, _ -> spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntSize.VisibilityThreshold) })
                },
                label = "mode",
            ) { page ->
                Column(verticalArrangement = Arrangement.spacedBy(PageGap)) {
                    if (page == 0) TextPage(editor, dock, textFirst, onPaste, onClear)
                    else FilesPage(files, textFirst, onRemove, onPickMedia, onPickDocuments)
                }
            }
            Text(
                stringResource(R.string.composer_hint),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                textAlign = TextAlign.Center,
            )
        }
    }
    DropHint(dropping, Modifier.matchParentSize())
}

private class ModeTab(val mode: Int, val icon: Int, val label: String)

@Composable
private fun ModeSwitch(mode: Int, tabs: List<ModeTab>, onMode: (Int) -> Unit) {
    val haptics = LocalHaptics.current
    Row(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        tabs.forEachIndexed { index, tab ->
            ToggleButton(
                checked = tab.mode == mode,
                onCheckedChange = { if (tab.mode != mode) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); onMode(tab.mode) },
                shapes = connectedShapes(index, tabs.size),
                colors = insetToggleColors(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f).heightIn(min = 52.dp).semantics { role = Role.Tab; selected = tab.mode == mode },
            ) {
                // Long words (e.g. in Russian) shrink a little before they would be cut off.
                ProvideTextStyle(MaterialTheme.typography.titleMediumEmphasized) { IconLabel(tab.icon, tab.label) }
            }
        }
    }
}

@Composable
internal fun connectedShapes(index: Int, count: Int): ToggleButtonShapes = when (index) {
    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
    count - 1 -> ButtonGroupDefaults.connectedTrailingButtonShapes()
    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
}

@Composable
internal fun insetToggleColors(container: Color = MaterialTheme.colorScheme.screen) = ToggleButtonDefaults.colors(
    containerColor = container,
    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun TextPage(editor: RichTextState, dock: FormatDock, textFirst: Boolean, onPaste: () -> Unit, onClear: () -> Unit) = Column {
    // The gap below belongs to the row, so it folds up with it.
    Box(dock.rowModifier) { if (dock.rowShown) FormatButtons(editor, onPaste, onClear, Modifier.padding(bottom = FormatRowHeight - FormatButtonHeight)) }
    CompositionLocalProvider(LocalClipboard provides rememberEditorClipboard(editor)) {
        EvenPart(ofText = true, textFirst) {
            RichTextEditor(
                state = editor,
                modifier = dock.editorModifier,
                onTextLayout = dock::onTextLayout,
                contentPadding = PaddingValues(EditorPadding),
                placeholder = { EditorPlaceholder() },
                shape = MaterialTheme.shapes.largeIncreased,
                colors = RichTextEditorDefaults.richTextEditorColors(
                    containerColor = MaterialTheme.colorScheme.screen,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
            )
        }
    }
}

@Composable
internal fun EditorPlaceholder(modifier: Modifier = Modifier) =
    Text(stringResource(R.string.editor_placeholder), modifier, style = MaterialTheme.typography.bodyLarge)

@Composable
private fun FilesPage(files: List<PickedFile>, textFirst: Boolean, onRemove: (PickedFile) -> Unit, onPickMedia: () -> Unit, onPickDocuments: () -> Unit) {
    FileList(files, textFirst, onRemove)
    PickButtons(onPickMedia, onPickDocuments)
}

@Composable
internal fun PickButtons(onPickMedia: () -> Unit, onPickDocuments: () -> Unit) {
    val tonal = ButtonDefaults.filledTonalButtonColors()
    ButtonRow(
        RowButton(stringResource(R.string.action_photos), onPickMedia, R.drawable.ic_sym_photo_library, tonal),
        RowButton(stringResource(R.string.action_files), onPickDocuments, R.drawable.ic_sym_folder_open, tonal),
    )
}

internal val EditorPadding = 16.dp
