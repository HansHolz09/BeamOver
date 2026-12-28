@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.settings

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import dev.hansholz.beamover.R
import dev.hansholz.beamover.tile.ReceiveTileService
import dev.hansholz.beamover.ui.Folding
import dev.hansholz.beamover.ui.HapticsInWindow
import dev.hansholz.beamover.ui.peers.MAX_PIN_LENGTH
import dev.hansholz.beamover.ui.received.shown
import dev.hansholz.beamover.ui.theme.Appearance
import dev.hansholz.beamover.ui.theme.card
import dev.hansholz.beamover.ui.theme.screen

internal enum class SettingsPage { MAIN, DEVICES, LICENSES }

@Composable
fun SettingsSheet(
    customName: String?,
    systemName: String,
    onName: (String?) -> Unit,
    receiving: ReceivingSettings,
    dynamicColor: Boolean,
    onDynamicColor: (Boolean) -> Unit,
    localSendEnabled: Boolean,
    onLocalSendEnabled: (Boolean) -> Unit,
    localSendAppInstalled: Boolean,
    backgroundReceive: Boolean,
    onBackgroundReceive: (Boolean) -> Unit,
    notificationsOn: Boolean,
    onNotifications: () -> Unit,
    autoCopy: Boolean,
    onAutoCopy: (Boolean) -> Unit,
    textFirst: Boolean,
    onTextFirst: (Boolean) -> Unit,
    dustEffect: Boolean,
    dustEffectAvailable: Boolean,
    onDustEffect: (Boolean) -> Unit,
    hapticFeedback: Boolean,
    hapticFeedbackAvailable: Boolean,
    onHapticFeedback: (Boolean) -> Unit,
    localSendPin: String?,
    onLocalSendPin: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    // A rotation must not drop a half-typed name, which is only saved on Done or close.
    var name by rememberSaveable { mutableStateOf(customName ?: systemName) }
    // Blank or the system name itself means "follow the system name".
    fun saveName() = onName(name.trim().takeIf { it.isNotEmpty() && it != systemName })
    var pin by rememberSaveable { mutableStateOf(localSendPin.orEmpty()) }
    fun savePin() = onLocalSendPin(pin.trim().takeIf { it.isNotEmpty() })
    var page by rememberSaveable { mutableStateOf(SettingsPage.MAIN) }
    // Outside the pages, so back from one of them leads to the entry that opened it.
    val mainScroll = rememberScrollState()

    ModalBottomSheet(
        onDismissRequest = { saveName(); savePin(); onDismiss() },
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = MaterialTheme.colorScheme.screen,
        // Edge to edge: the rows scroll behind the navigation bar, only the keyboard shortens the list.
        contentWindowInsets = { BottomSheetDefaults.modalWindowInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top) },
    ) { HapticsInWindow {
        // Back on one of the other pages leads to the settings, not out of the sheet.
        BackHandler(enabled = page != SettingsPage.MAIN) { page = SettingsPage.MAIN }
        AnimatedContent(
            targetState = page,
            transitionSpec = {
                val forward = targetState.ordinal > initialState.ordinal
                (slideInHorizontally { if (forward) it / 4 else -it / 4 } + fadeIn())
                    .togetherWith(slideOutHorizontally { if (forward) -it / 4 else it / 4 } + fadeOut())
                    .using(SizeTransform(clip = false))
            },
            label = "settings page",
        ) { shown ->
            Column(Modifier.imePadding().verticalScroll(if (shown == SettingsPage.MAIN) mainScroll else rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
                when (shown) {
                    SettingsPage.DEVICES -> DevicesPage(receiving, onBack = { page = SettingsPage.MAIN })
                    SettingsPage.LICENSES -> LicensesPage(onBack = { page = SettingsPage.MAIN })
                    SettingsPage.MAIN -> {
                        SheetTitle(stringResource(R.string.settings_title))

                        SettingsSection(stringResource(R.string.settings_this_device), SettingsItem { shapes ->
                            val focus = LocalFocusManager.current
                            Surface(shape = shapes.shape, color = MaterialTheme.colorScheme.card) { Column(Modifier.padding(16.dp)) {
                                OutlinedTextField(
                                    value = name,
                                    onValueChange = { name = it.take(40) },
                                    singleLine = true,
                                    shape = MaterialTheme.shapes.large,
                                    label = { Text(stringResource(R.string.settings_device_name)) },
                                    supportingText = { Text(stringResource(R.string.settings_device_name_hint)) },
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = { saveName(); focus.clearFocus() }),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Folding(name.trim() != systemName) {
                                    TextButton(
                                        onClick = { name = systemName; onName(null); focus.clearFocus() },
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.padding(top = 4.dp),
                                    ) { Text(stringResource(R.string.settings_use_system_name, systemName)) }
                                }
                            } }
                        })

                        ReceivingSection(receiving, onDevices = { page = SettingsPage.DEVICES })
                        SettingsGroup(
                            SettingsItem { shapes ->
                                SwitchRow(
                                    shapes,
                                    icon = R.drawable.ic_sym_download,
                                    headline = stringResource(R.string.settings_background_receive),
                                    supporting = stringResource(R.string.settings_background_receive_summary),
                                    checked = backgroundReceive, onCheckedChange = onBackgroundReceive,
                                )
                            },
                            SettingsItem(visible = backgroundReceive && !notificationsOn) { shapes ->
                                ActionRow(
                                    shapes,
                                    icon = R.drawable.ic_sym_error,
                                    headline = stringResource(R.string.settings_notifications_off),
                                    supporting = stringResource(R.string.settings_notifications_off_summary),
                                    onClick = onNotifications,
                                    trailing = { Icon(painterResource(R.drawable.ic_sym_chevron_right), null) },
                                )
                            },
                            SettingsItem { shapes ->
                                SwitchRow(
                                    shapes,
                                    icon = R.drawable.ic_sym_content_copy,
                                    headline = stringResource(R.string.settings_auto_copy),
                                    supporting = stringResource(R.string.settings_auto_copy_summary),
                                    checked = autoCopy, onCheckedChange = onAutoCopy,
                                )
                            },
                            modifier = Modifier.padding(top = 16.dp),
                        )

                        SettingsSection(
                            stringResource(R.string.brand_localsend),
                            SettingsItem { shapes ->
                                SwitchRow(
                                    shapes,
                                    icon = R.drawable.ic_localsend_logo,
                                    // The mark is cropped to its shape; 2 dp of room matches the 20 dp artwork of a
                                    // symbol.
                                    iconPadding = 2.dp,
                                    headline = stringResource(R.string.settings_localsend_compatible),
                                    supporting = stringResource(R.string.settings_localsend_summary),
                                    checked = localSendEnabled, onCheckedChange = onLocalSendEnabled,
                                )
                            },
                            SettingsItem(visible = localSendEnabled) { shapes ->
                                val focus = LocalFocusManager.current
                                Surface(shape = shapes.shape, color = MaterialTheme.colorScheme.card) {
                                    OutlinedTextField(
                                        value = pin,
                                        onValueChange = { pin = it.take(MAX_PIN_LENGTH) },
                                        singleLine = true,
                                        shape = MaterialTheme.shapes.large,
                                        label = { Text(stringResource(R.string.settings_localsend_pin)) },
                                        supportingText = { Text(stringResource(R.string.settings_localsend_pin_hint)) },
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                        keyboardActions = KeyboardActions(onDone = { savePin(); focus.clearFocus() }),
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    )
                                }
                            },
                            footer = if (localSendEnabled && localSendAppInstalled) stringResource(R.string.settings_localsend_app_installed) else null,
                        )

                        SettingsSection(
                            stringResource(R.string.settings_appearance_feedback),
                            SettingsItem(visible = Appearance.supportsDynamicColor) { shapes ->
                                SwitchRow(
                                    shapes,
                                    icon = R.drawable.ic_sym_palette,
                                    headline = stringResource(R.string.settings_dynamic_color),
                                    supporting = stringResource(R.string.settings_dynamic_color_summary),
                                    checked = dynamicColor, onCheckedChange = onDynamicColor,
                                )
                            },
                            SettingsItem { shapes ->
                                SwitchRow(
                                    shapes,
                                    icon = R.drawable.ic_sym_text_fields,
                                    headline = stringResource(R.string.settings_text_first),
                                    supporting = stringResource(R.string.settings_text_first_summary),
                                    checked = textFirst, onCheckedChange = onTextFirst,
                                )
                            },
                            SettingsItem(visible = dustEffectAvailable) { shapes ->
                                SwitchRow(
                                    shapes,
                                    icon = R.drawable.ic_sym_auto_awesome,
                                    headline = stringResource(R.string.settings_dust_effect),
                                    supporting = stringResource(R.string.settings_dust_effect_summary),
                                    checked = dustEffect, onCheckedChange = onDustEffect,
                                )
                            },
                            SettingsItem(visible = hapticFeedbackAvailable) { shapes ->
                                SwitchRow(
                                    shapes,
                                    icon = R.drawable.ic_sym_vibration,
                                    headline = stringResource(R.string.settings_haptic_feedback),
                                    supporting = stringResource(R.string.settings_haptic_feedback_summary),
                                    checked = hapticFeedback, onCheckedChange = onHapticFeedback,
                                )
                            },
                        )

                        if (Build.VERSION.SDK_INT >= 33) SettingsSection(
                            stringResource(R.string.settings_quick_access),
                            SettingsItem { shapes ->
                                val context = LocalContext.current
                                var result by remember { mutableStateOf<String?>(null) }
                                ActionRow(
                                    shapes,
                                    icon = R.drawable.ic_sym_widgets,
                                    headline = stringResource(R.string.settings_tile_add),
                                    supporting = result ?: stringResource(R.string.settings_tile_summary),
                                    onClick = { ReceiveTileService.requestAdd(context) { message -> result = message } },
                                )
                            },
                        )

                        AboutSection(onLicenses = { page = SettingsPage.LICENSES })
                    }
                }
            }
        }
    } }
}

@Composable
private fun AboutSection(onLicenses: () -> Unit) {
    val context = LocalContext.current
    val version = remember {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.versionName?.let { "$it (${PackageInfoCompat.getLongVersionCode(info)})" }
        }.getOrNull()
    }
    SettingsSection(
        stringResource(R.string.settings_about),
        SettingsItem { shapes ->
            SegmentedListItem(
                shapes = shapes,
                colors = rowColors(),
                verticalAlignment = Alignment.CenterVertically,
                leadingContent = { RowIcon(R.drawable.ic_sym_near_me) },
                supportingContent = version?.let { { Text(stringResource(R.string.settings_version, it)) } },
            ) { Text(stringResource(R.string.app_name)) }
        },
        SettingsItem { shapes ->
            SegmentedListItem(
                shapes = shapes,
                colors = rowColors(),
                verticalAlignment = Alignment.CenterVertically,
                leadingContent = { RowIcon(R.drawable.ic_sym_verified_user) },
            ) { Text(stringResource(R.string.settings_encrypted)) }
        },
        SettingsItem { shapes ->
            ActionRow(
                shapes,
                icon = R.drawable.ic_sym_description,
                headline = stringResource(R.string.settings_licenses),
                supporting = null,
                onClick = onLicenses,
                trailing = { Icon(painterResource(R.drawable.ic_sym_chevron_right), null) },
            )
        },
    )
}
