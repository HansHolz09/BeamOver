@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.ui.Folding
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.SegmentRow
import dev.hansholz.beamover.ui.received.shown
import dev.hansholz.beamover.ui.rememberWhile
import dev.hansholz.beamover.ui.theme.card

@Composable
internal fun SheetTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.headlineMediumEmphasized,
        modifier = modifier.padding(horizontal = 24.dp).semantics { heading() },
    )
}

/** The title of a page inside the settings. */
@Composable
internal fun PageTitle(text: String, onBack: () -> Unit) {
    Row(Modifier.padding(start = 12.dp, end = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalIconButton(
            onClick = onBack,
            shapes = IconButtonDefaults.shapes(),
            colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = MaterialTheme.colorScheme.card),
        ) { Icon(painterResource(R.drawable.ic_sym_arrow_back), stringResource(R.string.action_back)) }
        Spacer(Modifier.width(12.dp))
        Text(
            text,
            style = MaterialTheme.typography.headlineMediumEmphasized.copy(hyphens = Hyphens.Auto),
            modifier = Modifier.semantics { heading() },
        )
    }
}

internal class SettingsItem(val visible: Boolean = true, val content: @Composable (ListItemShapes) -> Unit)

@Composable
internal fun SettingsSection(title: String, vararg items: SettingsItem, footer: String? = null) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmallEmphasized,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 20.dp, bottom = 8.dp).semantics { heading() },
    )
    SettingsGroup(*items, footer = footer)
}

@Composable
internal fun SettingsGroup(vararg items: SettingsItem, modifier: Modifier = Modifier, footer: String? = null) {
    val shown = items.filter { it.visible }
    Column(modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
        items.forEach { item -> SegmentRow(item.visible, shown.indexOf(item), shown.size, item.content) }
    }
    val text = rememberWhile(footer != null, footer)
    Folding(footer != null) { SettingsFooter(text.orEmpty()) }
}

@Composable
internal fun SettingsFooter(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.animateContentSize(spring(stiffness = Spring.StiffnessMediumLow)).padding(start = 32.dp, end = 32.dp, top = 8.dp),
    )
}

@Composable
internal fun SwitchRow(
    shapes: ListItemShapes,
    @DrawableRes icon: Int,
    headline: String,
    supporting: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    iconPadding: Dp = 0.dp,
) {
    val haptics = LocalHaptics.current
    SegmentedListItem(
        checked = checked,
        // The change first: turning the haptics on is felt, turning them off is not.
        onCheckedChange = { onCheckedChange(it); haptics.toggled(it) },
        shapes = shapes.copy(selectedShape = shapes.shape),
        colors = rowColors(),
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = { RowIcon(icon, iconPadding) },
        supportingContent = { Text(supporting) },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = null, thumbContent = {
                if (checked) Icon(painterResource(R.drawable.ic_sym_check), null, Modifier.size(SwitchDefaults.IconSize))
            })
        },
        modifier = Modifier.semantics { role = Role.Switch },
    ) { Text(headline) }
}

@Composable
internal fun ActionRow(
    shapes: ListItemShapes,
    @DrawableRes icon: Int,
    headline: String,
    supporting: String?,
    onClick: () -> Unit,
    iconContainer: Color = MaterialTheme.colorScheme.secondaryContainer,
    iconInk: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    iconPadding: Dp = 0.dp,
    trailing: (@Composable () -> Unit)? = null,
) {
    SegmentedListItem(
        onClick = onClick,
        shapes = shapes,
        colors = rowColors(),
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = { RowIcon(icon, iconPadding, container = iconContainer, ink = iconInk) },
        supportingContent = supporting?.let { { Text(it) } },
        trailingContent = trailing,
        modifier = Modifier.semantics { role = Role.Button },
    ) { Text(headline) }
}

@Composable
internal fun RowIcon(
    @DrawableRes icon: Int,
    padding: Dp = 0.dp,
    container: Color = MaterialTheme.colorScheme.secondaryContainer,
    ink: Color = MaterialTheme.colorScheme.onSecondaryContainer,
) {
    val fill by animateColorAsState(container, label = "container")
    val tint by animateColorAsState(ink, label = "ink")
    Box(Modifier.size(40.dp).background(fill, CircleShape), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, tint = tint, modifier = Modifier.size(22.dp).padding(padding))
    }
}

@Composable
internal fun rowColors(): ListItemColors {
    val scheme = MaterialTheme.colorScheme
    return ListItemDefaults.segmentedColors(
        containerColor = scheme.card, contentColor = scheme.onSurface, supportingContentColor = scheme.onSurfaceVariant,
        selectedContainerColor = scheme.card, selectedContentColor = scheme.onSurface, selectedSupportingContentColor = scheme.onSurfaceVariant,
    )
}

@Composable
internal fun SegmentSurface(shapes: ListItemShapes, content: @Composable () -> Unit) =
    Surface(shape = shapes.shape, color = MaterialTheme.colorScheme.card, contentColor = MaterialTheme.colorScheme.onSurface, content = content)

@Composable
internal fun SegmentHeadline(@DrawableRes icon: Int, headline: String, supporting: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RowIcon(icon)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(headline, style = MaterialTheme.typography.bodyLarge)
            supporting?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
internal fun CenteredNote(text: String, modifier: Modifier = Modifier) = Text(
    text,
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign = TextAlign.Center,
    modifier = modifier.fillMaxWidth(),
)
