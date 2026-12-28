@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.received

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.core.RichRuns
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.ui.ButtonRow
import dev.hansholz.beamover.ui.HapticsInWindow
import dev.hansholz.beamover.ui.RowButton
import dev.hansholz.beamover.ui.theme.card
import dev.hansholz.beamover.ui.theme.screen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TextBody(item: ReceivedItem, maxLines: Int = Int.MAX_VALUE) {
    val plain = item.plain.orEmpty()
    val unformatted = remember(plain, maxLines) { AnnotatedString(plain).shown(maxLines) }
    // Formatting is parsed off the main thread; the plain text shows until it is ready.
    val text by produceState(unformatted, item.id, item.html) {
        value = unformatted // the sheet can switch to a new item in place
        item.html?.let { html -> value = withContext(Dispatchers.Default) { runCatching { styled(html).shown(maxLines) }.getOrDefault(unformatted) } }
    }
    Text(text, maxLines = maxLines, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
}

/** A text of hundreds of thousands of lines gets taller than Compose can lay out, which crashes. */
private const val SHOWN_LINES = 2_000
private const val CARD_LINE_CHARS = 700

/** Text measures everything it is given, however few lines it shows: a long one makes scrolling stutter. */
internal fun AnnotatedString.shown(maxLines: Int): AnnotatedString {
    val card = maxLines < SHOWN_LINES
    val most = if (card) maxLines + 1 else SHOWN_LINES // one more than fits, so that it ends in "…"
    var lines = 0
    var end = text.indexOfFirst { it == '\n' && ++lines == most }.let { if (it < 0) length else it }
    if (card && end > maxLines * CARD_LINE_CHARS) {
        end = maxLines * CARD_LINE_CHARS
        if (text[end].isLowSurrogate()) end--
    }
    return if (end == length) this else subSequence(0, end) + AnnotatedString("\n…")
}

private fun styled(html: String): AnnotatedString = buildAnnotatedString {
    for ((text, bold, italic, underline, strike, link) in RichRuns.parse(html)) {
        val decorations = listOfNotNull(
            TextDecoration.Underline.takeIf { underline || link != null },
            TextDecoration.LineThrough.takeIf { strike },
        )
        val style = SpanStyle(
            fontWeight = if (bold) FontWeight.Bold else null,
            fontStyle = if (italic) FontStyle.Italic else null,
            textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
        )
        val url = link?.takeIf { it.startsWith("http://") || it.startsWith("https://") || it.startsWith("mailto:") }
        if (url != null) withLink(LinkAnnotation.Url(url)) { withStyle(style) { append(text) } }
        else withStyle(style) { append(text) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TextSheet(item: ReceivedItem, onDismiss: () -> Unit, onEdit: () -> Unit, tell: Tell) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    // Without this only a swipe slides it away: taken out of the composition, it is gone at once.
    fun close(then: () -> Unit) { scope.launch { sheet.hide() }.invokeOnCompletion { then() } }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        containerColor = MaterialTheme.colorScheme.screen,
    ) { HapticsInWindow {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.sheet_text_from, item.from), style = MaterialTheme.typography.headlineSmallEmphasized)
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.card,
                // Gives way on a low screen (landscape), so the buttons below stay in reach.
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = 420.dp),
            ) {
                SelectionContainer(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) { TextBody(item) }
            }
            val tonal = ButtonDefaults.filledTonalButtonColors()
            val copyButton = RowButton(stringResource(R.string.action_copy), { copy(context, item, formatted = true, tell); close(onDismiss) }, R.drawable.ic_sym_content_copy, ButtonDefaults.buttonColors())
            if (item.html == null) ButtonRow(copyButton)
            else ButtonRow(copyButton, RowButton(stringResource(R.string.action_copy_plain), { copy(context, item, formatted = false, tell); close(onDismiss) }, colors = tonal))
            TextButton(onClick = { close(onEdit) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Icon(painterResource(R.drawable.ic_sym_edit), null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.action_edit_and_send))
            }
        }
    } }
}
