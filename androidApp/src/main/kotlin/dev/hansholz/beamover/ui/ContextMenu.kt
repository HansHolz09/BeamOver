@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.round

internal class MenuEntry(
    @param:StringRes val label: Int,
    @param:DrawableRes val icon: Int,
    val isDanger: Boolean = false,
    val onClick: () -> Unit,
)

/** The right mouse button's menu, [at] the pointer; null while closed. Put it into a Box with [onRightClick]. */
@Composable
internal fun ContextMenu(at: Offset?, onDismiss: () -> Unit, entries: () -> List<MenuEntry>) {
    val place = rememberWhile(at != null, at) ?: Offset.Zero
    Box(Modifier.offset { place.round() }) { DropdownMenuPopup(expanded = at != null, onDismissRequest = onDismiss) {
        val shown = entries()
        DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
            shown.forEachIndexed { at, entry ->
                DropdownMenuItem(
                    onClick = { onDismiss(); entry.onClick() },
                    text = { Text(stringResource(entry.label)) },
                    shape = MenuDefaults.itemShape(at, shown.size).shape,
                    leadingIcon = { Icon(painterResource(entry.icon), null, Modifier.size(MenuDefaults.LeadingIconSize)) },
                    colors = if (!entry.isDanger) MenuDefaults.itemColors()
                    else MenuDefaults.itemColors(textColor = MaterialTheme.colorScheme.error, leadingIconColor = MaterialTheme.colorScheme.error),
                )
            }
        }
    } }
}

@Composable
internal fun Modifier.onRightClick(action: (Offset) -> Unit): Modifier {
    val latest by rememberUpdatedState(action)
    return pointerInput(Unit) {
        awaitEachGesture {
            // Ahead of the clickable parts inside, which would take it for a click.
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                event.changes.forEach { it.consume() }
                latest(event.changes.first().position)
            }
        }
    }
}
