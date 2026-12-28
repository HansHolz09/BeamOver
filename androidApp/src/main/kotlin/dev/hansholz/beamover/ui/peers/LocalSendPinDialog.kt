package dev.hansholz.beamover.ui.peers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.localsend.PinRequest
import dev.hansholz.beamover.ui.HapticsInWindow
import dev.hansholz.beamover.ui.LocalHaptics

@Composable
fun LocalSendPinDialog(request: PinRequest) {
    var pin by rememberSaveable(request) { mutableStateOf("") }
    fun submit() {
        if (pin.isNotBlank()) request.submit(pin.trim())
    }
    val haptics = LocalHaptics.current
    /** The send ends at once; the answer to the tap stands for its failure too. */
    fun dismiss() {
        haptics.performHapticFeedback(HapticFeedbackType.Reject)
        request.dismiss()
    }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(stringResource(R.string.pin_title, request.peerName)) },
        text = { HapticsInWindow {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (request.wrong) R.string.pin_wrong else R.string.pin_explanation))
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.take(MAX_PIN_LENGTH) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large,
                    label = { Text(stringResource(R.string.pin_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } },
        confirmButton = { Button(onClick = ::submit, shapes = ButtonDefaults.shapes(), enabled = pin.isNotBlank()) { Text(stringResource(R.string.action_send)) } },
        dismissButton = { TextButton(onClick = ::dismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** LocalSend accepts any text as PIN; this only keeps the field sane. */
internal const val MAX_PIN_LENGTH = 32
