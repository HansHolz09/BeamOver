package dev.hansholz.beamover.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hansholz.beamover.BeamOverEngine
import dev.hansholz.beamover.core.KnownDevices
import dev.hansholz.beamover.diagnostics.UiPreview
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.Readiness
import dev.hansholz.beamover.ui.dust.DustTiers
import dev.hansholz.beamover.ui.theme.Appearance

/** The [SettingsSheet] with the settings of this app. */
@Composable
internal fun AppSettings(engine: BeamOverEngine, appearance: Appearance, readiness: Readiness, onForgotten: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    val localSend = engine.localSend
    val rules by engine.policy.rules.collectAsStateWithLifecycle()
    val contacts by engine.policy.contacts.collectAsStateWithLifecycle()
    val realKnown by engine.policy.known.collectAsStateWithLifecycle()
    val previewKnown by UiPreview.known.collectAsStateWithLifecycle()
    val dynamicColor by appearance.dynamicColor.collectAsStateWithLifecycle()
    val localSendEnabled by localSend.settings.enabled.collectAsStateWithLifecycle()
    val localSendPin by localSend.settings.pin.collectAsStateWithLifecycle()
    val localSendAppInstalled by localSend.appInstalled.collectAsStateWithLifecycle()
    val backgroundReceive by engine.settings.backgroundReceive.collectAsStateWithLifecycle()
    val autoCopy by engine.settings.autoCopy.collectAsStateWithLifecycle()
    val textFirst by engine.settings.textFirst.collectAsStateWithLifecycle()
    val dustEffect by engine.settings.dustEffect.collectAsStateWithLifecycle()
    val hapticFeedback by engine.settings.hapticFeedback.collectAsStateWithLifecycle()
    // Re-checked each time the sheet opens: animations may have been turned off meanwhile.
    val dustEffectAvailable = remember { DustTiers.canRun(context) }
    SettingsSheet(
        customName = engine.identity.customName,
        systemName = engine.identity.systemName(),
        onName = engine.identity::setCustomName,
        receiving = ReceivingSettings(
            rules = rules,
            known = if (previewKnown.all.isEmpty()) realKnown else KnownDevices(previewKnown.all + realKnown.all),
            hasContacts = contacts.all.isNotEmpty(),
            onRules = engine.policy::updateRules,
            onDeviceRule = { key, rule -> if (!UiPreview.setRule(key, rule)) engine.policy.setRule(key, rule) },
            onForgetDevice = { key -> if (!UiPreview.forgetDevice(key)) engine.policy.forget(key) },
            onForgetAll = {
                UiPreview.known.value = KnownDevices()
                engine.policy.forgetAll()
                onForgotten()
            },
        ),
        dynamicColor = dynamicColor,
        onDynamicColor = appearance::setDynamicColor,
        localSendEnabled = localSendEnabled,
        onLocalSendEnabled = localSend.settings::setEnabled,
        localSendAppInstalled = localSendAppInstalled,
        backgroundReceive = backgroundReceive,
        onBackgroundReceive = engine.settings::setBackgroundReceive,
        notificationsOn = readiness.notificationsOn,
        onNotifications = readiness::openNotifications,
        autoCopy = autoCopy,
        onAutoCopy = engine.settings::setAutoCopy,
        textFirst = textFirst,
        onTextFirst = engine.settings::setTextFirst,
        dustEffect = dustEffect,
        dustEffectAvailable = dustEffectAvailable,
        onDustEffect = engine.settings::setDustEffect,
        hapticFeedback = hapticFeedback,
        hapticFeedbackAvailable = haptics.available,
        onHapticFeedback = engine.settings::setHapticFeedback,
        localSendPin = localSendPin,
        onLocalSendPin = localSend.settings::setPin,
        onDismiss = onDismiss,
    )
}
