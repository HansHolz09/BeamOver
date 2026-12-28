@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.core.DeviceRule
import dev.hansholz.beamover.core.KnownDevice
import dev.hansholz.beamover.ui.Folding
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.Segments
import dev.hansholz.beamover.ui.rememberAnimatedRows
import dev.hansholz.beamover.ui.theme.ShapeIcon
import dev.hansholz.beamover.ui.theme.card

@Composable
private fun deviceName(device: KnownDevice): String = device.name.ifBlank { stringResource(R.string.device_unnamed) }

@Composable
private fun ruleLabel(rule: DeviceRule): String = stringResource(
    when (rule) {
        DeviceRule.ACCEPT -> R.string.device_rule_accept
        DeviceRule.ASK -> R.string.device_rule_ask
        DeviceRule.BLOCK -> R.string.device_rule_block
    },
)

@Composable
internal fun DevicesPage(receiving: ReceivingSettings, onBack: () -> Unit) {
    val haptics = LocalHaptics.current
    val devices = receiving.known.all.sortedByDescending { it.lastMillis }
    PageTitle(stringResource(R.string.receive_devices), onBack)
    Spacer(Modifier.height(16.dp))
    val rows = rememberAnimatedRows(devices) { it.key }
    Folding(rows.isEmpty) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp).padding(top = 24.dp, bottom = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            ShapeIcon(R.drawable.ic_sym_devices, shape = MaterialShapes.Cookie7Sided, size = 88.dp)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.devices_empty), style = MaterialTheme.typography.titleMediumEmphasized, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            CenteredNote(stringResource(R.string.devices_explanation))
        }
    }
    Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
        rows.Segments { device, shapes ->
            DeviceRow(
                shapes, device,
                onRule = { rule -> haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); receiving.onDeviceRule(device.key, rule) },
                onForget = { haptics.performHapticFeedback(HapticFeedbackType.ContextClick); receiving.onForgetDevice(device.key) },
            )
        }
    }
    Folding(!rows.isEmpty) { SettingsFooter(stringResource(R.string.devices_footer)) }
    Folding(!rows.isEmpty || receiving.hasContacts) {
        var confirming by remember { mutableStateOf(false) }
        SettingsGroup(
            SettingsItem { shapes ->
                ActionRow(
                    shapes,
                    icon = R.drawable.ic_sym_delete,
                    iconContainer = MaterialTheme.colorScheme.errorContainer,
                    iconInk = MaterialTheme.colorScheme.onErrorContainer,
                    headline = stringResource(R.string.devices_forget_all),
                    supporting = null,
                    onClick = { confirming = true },
                )
            },
            modifier = Modifier.padding(top = 24.dp),
        )
        if (confirming) AlertDialog(
            onDismissRequest = { confirming = false },
            icon = { Icon(painterResource(R.drawable.ic_sym_delete), null) },
            title = { Text(stringResource(R.string.devices_forget_all_title), textAlign = TextAlign.Center) },
            text = { Text(stringResource(R.string.devices_forget_all_text)) },
            confirmButton = {
                Button(
                    onClick = { confirming = false; haptics.performHapticFeedback(HapticFeedbackType.ContextClick); receiving.onForgetAll() },
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                ) { Text(stringResource(R.string.action_forget)) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

@Composable
private fun DeviceRow(shapes: androidx.compose.material3.ListItemShapes, device: KnownDevice, onRule: (DeviceRule) -> Unit, onForget: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val (container, ink) = when (device.rule) {
        DeviceRule.ACCEPT -> scheme.primaryContainer to scheme.onPrimaryContainer
        DeviceRule.ASK -> scheme.secondaryContainer to scheme.onSecondaryContainer
        DeviceRule.BLOCK -> scheme.errorContainer to scheme.onErrorContainer
    }
    val kind = stringResource(if (device.isLocalSend) R.string.brand_localsend else R.string.app_name)
    val rule = ruleLabel(device.rule)
    Box {
        SegmentedListItem(
            onClick = { menu = true },
            shapes = shapes,
            colors = rowColors(),
            verticalAlignment = Alignment.CenterVertically,
            leadingContent = {
                when {
                    device.rule == DeviceRule.BLOCK -> RowIcon(R.drawable.ic_sym_block, container = container, ink = ink)
                    device.isLocalSend -> RowIcon(R.drawable.ic_localsend_logo, padding = 2.dp, container = container, ink = ink)
                    else -> RowIcon(R.drawable.ic_sym_near_me, container = container, ink = ink)
                }
            },
            supportingContent = { Text(stringResource(R.string.device_summary, kind, rule)) },
            trailingContent = { Icon(painterResource(R.drawable.ic_sym_more_vert), null) },
        ) { Text(deviceName(device), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
            Box(Modifier.size(48.dp)) {
                DropdownMenuPopup(expanded = menu, onDismissRequest = { menu = false }) {
                    val rules = DeviceRule.entries
                    DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 2)) {
                        rules.forEachIndexed { i, option ->
                            SelectableDropdownMenuItem(
                                selected = device.rule == option,
                                onClick = { menu = false; if (option != device.rule) onRule(option) },
                                text = { Text(ruleLabel(option)) },
                                shapes = MenuDefaults.itemShape(i, rules.size),
                                leadingIcon = { MenuIcon(ruleIcon(option)) },
                                selectedLeadingIcon = { MenuIcon(R.drawable.ic_sym_check) },
                            )
                        }
                    }
                    Spacer(Modifier.height(MenuDefaults.GroupSpacing))
                    DropdownMenuGroup(shapes = MenuDefaults.groupShape(1, 2)) {
                        DropdownMenuItem(
                            onClick = { menu = false; onForget() },
                            text = { Text(stringResource(R.string.action_remove)) },
                            shape = MenuDefaults.itemShape(0, 1).shape,
                            leadingIcon = { MenuIcon(R.drawable.ic_sym_delete) },
                            colors = MenuDefaults.itemColors(textColor = scheme.error, leadingIconColor = scheme.error),
                        )
                    }
                }
            }
        }
    }
}

private fun ruleIcon(rule: DeviceRule): Int = when (rule) {
    DeviceRule.ACCEPT -> R.drawable.ic_sym_verified_user
    DeviceRule.ASK -> R.drawable.ic_sym_person_search
    DeviceRule.BLOCK -> R.drawable.ic_sym_block
}

@Composable
private fun MenuIcon(@DrawableRes icon: Int) = Icon(painterResource(icon), null, Modifier.size(MenuDefaults.LeadingIconSize))
