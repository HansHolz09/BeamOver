@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalFoundationApi::class)

package dev.hansholz.beamover.ui.received

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.ui.SectionTitle
import dev.hansholz.beamover.ui.theme.ShapeIcon

@Composable
internal fun HistoryEmpty(wide: Boolean, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(top = if (wide) 64.dp else 16.dp, bottom = 8.dp).padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ShapeIcon(
            R.drawable.ic_sym_inbox,
            shape = MaterialShapes.Clover4Leaf,
            size = if (wide) 88.dp else 72.dp,
            container = MaterialTheme.colorScheme.secondaryContainer,
            ink = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        Spacer(Modifier.height(16.dp))
        if (wide) SectionTitle(stringResource(R.string.section_received))
        Text(
            stringResource(R.string.history_empty), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
    }
}
