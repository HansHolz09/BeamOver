@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.settings

import android.content.Context
import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.core.ReceiveRules
import dev.hansholz.beamover.ui.LocalHaptics
import java.util.Date
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay

/** The last tick lands after the end, so the countdowns leave by themselves. */
@Composable
internal fun rememberNow(untilMillis: Long): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(untilMillis) {
        now = System.currentTimeMillis()
        while (now < untilMillis) {
            delay((1_000 - now % 1_000).milliseconds)
            now = System.currentTimeMillis()
        }
    }
    return now
}

internal fun countdown(untilMillis: Long, nowMillis: Long): String {
    val seconds = ((untilMillis - nowMillis + 999) / 1_000).coerceAtLeast(0)
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

internal fun clockTime(context: Context, millis: Long): String = DateFormat.getTimeFormat(context).format(Date(millis))

@Composable
internal fun EveryoneIndicator(untilMillis: Long, onStop: () -> Unit, onSettings: () -> Unit, modifier: Modifier = Modifier) {
    val now = rememberNow(untilMillis)
    val visible = untilMillis - now in 1..ReceiveRules.EVERYONE_MILLIS
    val haptics = LocalHaptics.current
    var menu by remember { mutableStateOf(false) }
    AnimatedVisibility(visible, modifier, enter = fadeIn() + expandHorizontally(), exit = fadeOut() + shrinkHorizontally()) {
        val left = countdown(untilMillis, now)
        val description = stringResource(R.string.a11y_everyone_left, left)
        Box {
            Button(
                onClick = { menu = true },
                shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.semantics { contentDescription = description },
            ) {
                Icon(painterResource(R.drawable.ic_sym_timer), null, Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(6.dp))
                // Tabular digits: the width does not jump while it counts down.
                Text(left, style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"), maxLines = 1)
            }
            DropdownMenuPopup(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
                    MenuDefaults.DropdownMenuGroupLabel { Text(stringResource(R.string.receive_everyone_active)) }
                    DropdownMenuItem(
                        onClick = { menu = false; haptics.toggled(false); onStop() },
                        text = { Text(stringResource(R.string.action_stop_now)) },
                        shape = MenuDefaults.itemShape(0, 2).shape,
                        leadingIcon = { Icon(painterResource(R.drawable.ic_sym_timer_off), null, Modifier.size(MenuDefaults.LeadingIconSize)) },
                    )
                    DropdownMenuItem(
                        onClick = { menu = false; onSettings() },
                        text = { Text(stringResource(R.string.action_receiving_settings)) },
                        shape = MenuDefaults.itemShape(1, 2).shape,
                        leadingIcon = { Icon(painterResource(R.drawable.ic_sym_settings), null, Modifier.size(MenuDefaults.LeadingIconSize)) },
                    )
                }
            }
        }
    }
}
