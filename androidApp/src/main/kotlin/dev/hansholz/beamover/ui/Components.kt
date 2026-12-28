package dev.hansholz.beamover.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.ui.theme.toast

@Composable
internal fun VisibilityChip(name: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        shapes = ButtonDefaults.shapes(),
        colors = ButtonDefaults.filledTonalButtonColors(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Icon(painterResource(R.drawable.ic_sym_bluetooth), null, Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.visible_as, name), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Spacer(Modifier.width(8.dp))
        Icon(painterResource(R.drawable.ic_sym_settings), stringResource(R.string.settings_title), Modifier.size(ButtonDefaults.IconSize))
    }
}

@Composable
internal fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleLargeEmphasized, modifier = modifier.padding(vertical = 4.dp).semantics { heading() })
}

internal class RowButton(
    val label: String,
    val onClick: () -> Unit,
    @param:DrawableRes val icon: Int? = null,
    val colors: ButtonColors,
)

@Composable
internal fun ButtonRow(vararg buttons: RowButton, modifier: Modifier = Modifier) {
    val height = ButtonDefaults.MediumContainerHeight
    ButtonGroup(
        overflowIndicator = {}, // the weights share out the width, so nothing overflows
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        buttons.forEach { button ->
            customItem(
                buttonGroupContent = {
                    val interaction = remember { MutableInteractionSource() }
                    Button(
                        onClick = button.onClick,
                        shapes = ButtonDefaults.shapesFor(height),
                        colors = button.colors,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        interactionSource = interaction,
                        modifier = Modifier.weight(1f).animateWidth(interaction, 16.dp).heightIn(min = height),
                    ) { ProvideTextStyle(ButtonDefaults.textStyleFor(height)) { IconLabel(button.icon, button.label) } }
                },
                menuContent = {},
            )
        }
    }
}

@Composable
internal fun RowScope.IconLabel(@DrawableRes icon: Int?, label: String) {
    if (icon != null) {
        Icon(painterResource(icon), null, Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
    }
    Text(
        label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
        autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = LocalTextStyle.current.fontSize),
        modifier = Modifier.weight(1f, fill = false),
    )
}

/** In the colors of the theme: Material's own are inverse, so light in dark mode. */
@Composable
internal fun Toast(data: SnackbarData) = Snackbar(
    data,
    shape = MaterialTheme.shapes.large,
    containerColor = MaterialTheme.colorScheme.toast,
    contentColor = MaterialTheme.colorScheme.onSurface,
    actionColor = MaterialTheme.colorScheme.primary,
)

internal val HistoryCardCorner = 28.dp
