@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.Notice
import dev.hansholz.beamover.Notices
import dev.hansholz.beamover.R
import dev.hansholz.beamover.ui.Folding

/** The works in this app, then the texts of their licenses, each unfolding with a tap. Legal texts stay in English. */
@Composable
internal fun LicensesPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val notices = remember { Notices.load(context) }
    PageTitle(stringResource(R.string.settings_licenses), onBack)
    for (group in listOf(notices.works, notices.licenses)) {
        Spacer(Modifier.height(16.dp))
        SettingsGroup(*group.map { notice -> SettingsItem { shapes -> NoticeRow(shapes, notice) } }.toTypedArray())
    }
}

@Composable
private fun NoticeRow(shapes: ListItemShapes, notice: Notice) {
    var open by rememberSaveable(notice.title) { mutableStateOf(false) }
    SegmentSurface(shapes) {
        Column {
            SegmentedListItem(
                onClick = { open = !open },
                shapes = shapes,
                colors = rowColors(),
                supportingContent = notice.license?.let { { Text(it) } },
                // Read out as "expanded" and "collapsed".
                modifier = Modifier.semantics {
                    if (open) collapse { open = false; true } else expand { open = true; true }
                },
            ) { Text(notice.title) }
            Folding(open) {
                SelectionContainer {
                    Text(
                        notice.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    )
                }
            }
        }
    }
}
