package dev.hansholz.beamover.ui

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import dev.hansholz.beamover.R
import dev.hansholz.beamover.transfer.CodeCheck

/** The code that both devices show. */
@Composable
internal fun CheckCode(check: CodeCheck, modifier: Modifier = Modifier, style: TextStyle = LocalTextStyle.current, color: Color = Color.Unspecified) {
    val spoken = stringResource(R.string.check_code, check.spelled)
    Text(
        stringResource(R.string.check_code, check.spaced), modifier.semantics { contentDescription = spoken },
        style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}
