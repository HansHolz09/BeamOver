@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.settings

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.hansholz.beamover.Formats
import dev.hansholz.beamover.R
import dev.hansholz.beamover.core.AutoAccept
import dev.hansholz.beamover.core.DeviceRule
import dev.hansholz.beamover.core.KnownDevices
import dev.hansholz.beamover.core.ReceiveRules
import dev.hansholz.beamover.core.UnknownDevices
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.rememberWhile

class ReceivingSettings(
    val rules: ReceiveRules,
    val known: KnownDevices,
    /** Devices this one has sent to, which the list of [known] ones need not contain. */
    val hasContacts: Boolean,
    val onRules: ((ReceiveRules) -> ReceiveRules) -> Unit,
    val onDeviceRule: (key: String, rule: DeviceRule) -> Unit,
    val onForgetDevice: (key: String) -> Unit,
    val onForgetAll: () -> Unit,
)

@Composable
internal fun ReceivingSection(receiving: ReceivingSettings, onDevices: () -> Unit) {
    val rules = receiving.rules
    val now = rememberNow(rules.everyoneUntilMillis)
    val temporary = rules.everyoneForNow(now)
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    SettingsSection(
        stringResource(R.string.settings_receiving),
        SettingsItem { shapes ->
            ChoiceRow(
                shapes,
                icon = R.drawable.ic_sym_verified_user,
                headline = stringResource(R.string.receive_auto_accept),
                options = listOf(
                    stringResource(R.string.receive_auto_nobody),
                    stringResource(R.string.receive_auto_trusted),
                    stringResource(R.string.receive_auto_everyone),
                ),
                selected = rules.autoAccept.ordinal,
                onSelect = { i -> receiving.onRules { it.withAutoAccept(AutoAccept.entries[i]) } },
            )
        },
        // A lasting "Everyone" needs no ten minutes.
        SettingsItem(visible = rules.autoAccept != AutoAccept.EVERYONE) { shapes ->
            val until = rememberWhile(temporary, rules.everyoneUntilMillis)
            AnimatedContent(
                temporary,
                transitionSpec = {
                    // The new row covers the old one: were both half transparent, the page would show through.
                    ContentTransform(
                        fadeIn(tween(200)), fadeOut(snap(delayMillis = 200)), targetContentZIndex = 1f,
                        SizeTransform(clip = false) { _, _ -> spring(stiffness = Spring.StiffnessMediumLow) },
                    )
                },
                label = "everyone for now",
            ) { active ->
                if (!active) ActionRow(
                    shapes,
                    icon = R.drawable.ic_sym_timer,
                    headline = stringResource(R.string.receive_everyone_for_now),
                    supporting = stringResource(R.string.receive_everyone_for_now_summary),
                    onClick = { haptics.toggled(true); receiving.onRules { it.withEveryoneForNow(System.currentTimeMillis()) } },
                ) else SegmentedListItem(
                    shapes = shapes,
                    colors = rowColors(),
                    verticalAlignment = Alignment.CenterVertically,
                    leadingContent = { RowIcon(R.drawable.ic_sym_timer, container = MaterialTheme.colorScheme.primary, ink = MaterialTheme.colorScheme.onPrimary) },
                    supportingContent = {
                        Text(stringResource(R.string.receive_everyone_until, clockTime(context, until), countdown(until, now)))
                    },
                    trailingContent = {
                        FilledTonalButton(
                            onClick = { haptics.toggled(false); receiving.onRules { it.copy(everyoneUntilMillis = 0) } },
                            shapes = ButtonDefaults.shapes(),
                        ) { Text(stringResource(R.string.action_stop)) }
                    },
                ) { Text(stringResource(R.string.receive_everyone_active)) }
            }
        },
        SettingsItem(visible = rules.autoAccept != AutoAccept.EVERYONE) { shapes ->
            ChoiceRow(
                shapes,
                icon = R.drawable.ic_sym_person_search,
                headline = stringResource(R.string.receive_unknown_devices),
                options = listOf(stringResource(R.string.receive_unknown_ask), stringResource(R.string.receive_unknown_decline)),
                selected = rules.unknownDevices.ordinal,
                onSelect = { i -> receiving.onRules { it.copy(unknownDevices = UnknownDevices.entries[i]) } },
            )
        },
        // The limit also holds during "Everyone for 10 minutes", so it must be visible then.
        SettingsItem(visible = rules.effective(now) != AutoAccept.NOBODY) { shapes ->
            val limits = listOf(0L) + ReceiveRules.SIZE_LIMITS
            ChoiceRow(
                shapes,
                icon = R.drawable.ic_sym_database,
                headline = stringResource(R.string.receive_ask_large),
                options = limits.map { if (it == 0L) stringResource(R.string.receive_ask_large_off) else Formats.roundBytes(context, it) },
                selected = limits.indexOf(rules.askAboveBytes).coerceAtLeast(0),
                onSelect = { i -> receiving.onRules { it.copy(askAboveBytes = limits[i]) } },
            )
        },
        SettingsItem { shapes ->
            val count = receiving.known.all.size
            ActionRow(
                shapes,
                icon = R.drawable.ic_sym_devices,
                headline = stringResource(R.string.receive_devices),
                supporting = if (count == 0) stringResource(R.string.receive_devices_none) else pluralStringResource(R.plurals.receive_devices_count, count, count),
                onClick = onDevices,
                trailing = { Icon(painterResource(R.drawable.ic_sym_chevron_right), null) },
            )
        },
        footer = receiveSummary(rules, now, context),
    )
}

@Composable
private fun receiveSummary(rules: ReceiveRules, now: Long, context: Context): String {
    val effective = rules.effective(now)
    val decline = rules.unknownDevices == UnknownDevices.DECLINE && effective != AutoAccept.EVERYONE
    val files = stringResource(
        when (effective) {
            AutoAccept.EVERYONE -> R.string.receive_summary_everyone
            AutoAccept.TRUSTED -> if (decline) R.string.receive_summary_trusted_decline else R.string.receive_summary_trusted
            AutoAccept.NOBODY -> if (decline) R.string.receive_summary_nobody_decline else R.string.receive_summary_nobody
        },
    )
    val limit = if (effective != AutoAccept.NOBODY && rules.askAboveBytes > 0) stringResource(R.string.receive_summary_limit, Formats.roundBytes(context, rules.askAboveBytes)) else null
    // With everyone accepted, the first sentence already speaks of texts.
    val texts = if (effective == AutoAccept.EVERYONE) null else stringResource(if (decline) R.string.receive_summary_unknown_declined else R.string.receive_summary_texts)
    return listOfNotNull(files, limit, texts).joinToString(" ")
}

@Composable
private fun ChoiceRow(
    shapes: androidx.compose.material3.ListItemShapes,
    @DrawableRes icon: Int,
    headline: String,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    val haptics = LocalHaptics.current
    SegmentSurface(shapes) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp)) {
            SegmentHeadline(icon, headline)
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                options.forEachIndexed { i, label ->
                    ToggleButton(
                        checked = i == selected,
                        onCheckedChange = { if (i != selected) { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); onSelect(i) } },
                        shapes = when (i) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        modifier = Modifier.weight(1f).semantics { role = Role.RadioButton },
                    ) {
                        // Long words in some languages shrink a little instead of breaking.
                        Text(
                            label, maxLines = 1, textAlign = TextAlign.Center,
                            autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = LocalTextStyle.current.fontSize),
                        )
                    }
                }
            }
        }
    }
}
