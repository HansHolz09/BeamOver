@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.composer

import androidx.annotation.DrawableRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.mohamedrejeb.richeditor.model.RichTextState
import dev.hansholz.beamover.R
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.theme.screen

internal val FormatButtonHeight = 48.dp
internal val FormatRowHeight = FormatButtonHeight + 12.dp

@Composable
internal fun FormatButtons(
    editor: RichTextState,
    onPaste: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    container: Color = MaterialTheme.colorScheme.screen,
) {
    val style = editor.currentSpanStyle
    val scroll = rememberScrollState()
    val haptics = LocalHaptics.current
    val colors = insetToggleColors(container)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).scrollFade(scroll).horizontalScroll(scroll),
            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        ) {
            FormatToggle(0, colors, R.drawable.ic_sym_format_bold, stringResource(R.string.format_bold), style.fontWeight == FontWeight.Bold) {
                editor.toggleSpanStyle(SpanStyle(fontWeight = FontWeight.Bold))
            }
            FormatToggle(1, colors, R.drawable.ic_sym_format_italic, stringResource(R.string.format_italic), style.fontStyle == FontStyle.Italic) {
                editor.toggleSpanStyle(SpanStyle(fontStyle = FontStyle.Italic))
            }
            FormatToggle(2, colors, R.drawable.ic_sym_format_underlined, stringResource(R.string.format_underline), style.textDecoration?.contains(TextDecoration.Underline) == true) {
                editor.toggleSpanStyle(SpanStyle(textDecoration = TextDecoration.Underline))
            }
            FormatToggle(3, colors, R.drawable.ic_sym_format_strikethrough, stringResource(R.string.format_strikethrough), style.textDecoration?.contains(TextDecoration.LineThrough) == true) {
                editor.toggleSpanStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
            }
            FormatToggle(4, colors, R.drawable.ic_sym_format_list_bulleted, stringResource(R.string.format_bulleted_list), editor.isUnorderedList) { editor.toggleUnorderedList() }
            FormatToggle(5, colors, R.drawable.ic_sym_format_list_numbered, stringResource(R.string.format_numbered_list), editor.isOrderedList) { editor.toggleOrderedList() }
        }
        Spacer(Modifier.width(4.dp))
        IconButton(onClick = onPaste, shapes = IconButtonDefaults.shapes()) { Icon(painterResource(R.drawable.ic_sym_content_paste), stringResource(R.string.action_paste)) }
        IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.ContextClick); onClear() }, shapes = IconButtonDefaults.shapes()) { Icon(painterResource(R.drawable.ic_sym_format_clear), stringResource(R.string.action_clear)) }
    }
}

/** An alpha mask, so it works on any background. */
private fun Modifier.scrollFade(state: ScrollState, length: Dp = 20.dp) = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val fade = length.toPx()
        val ltr = layoutDirection == LayoutDirection.Ltr
        val fadeLeft = if (ltr) state.canScrollBackward else state.canScrollForward
        val fadeRight = if (ltr) state.canScrollForward else state.canScrollBackward
        if (fadeLeft) drawRect(
            Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), endX = fade),
            size = Size(fade, size.height),
            blendMode = BlendMode.DstIn,
        )
        if (fadeRight) drawRect(
            Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - fade, endX = size.width),
            topLeft = Offset(size.width - fade, 0f),
            size = Size(fade, size.height),
            blendMode = BlendMode.DstIn,
        )
    }
private const val FORMATS = 6

@Composable
private fun FormatToggle(index: Int, colors: ToggleButtonColors, @DrawableRes icon: Int, label: String, checked: Boolean, onToggle: () -> Unit) {
    val haptics = LocalHaptics.current
    ToggleButton(
        checked = checked,
        onCheckedChange = { haptics.toggled(it); onToggle() },
        shapes = connectedShapes(index, FORMATS),
        colors = colors,
        contentPadding = PaddingValues(0.dp),
        // Narrow, so all six fit a common phone; as tall as a touch target should be.
        modifier = Modifier.size(width = 40.dp, height = FormatButtonHeight),
    ) { Icon(painterResource(icon), label, Modifier.size(22.dp)) }
}
