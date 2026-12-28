@file:OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class, ExperimentalCoroutinesApi::class)

package dev.hansholz.beamover.ui.composer

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mohamedrejeb.richeditor.model.RichTextState
import kotlinx.coroutines.ExperimentalCoroutinesApi

@Composable
internal fun KeyboardFormatBar(dock: FormatDock, editor: RichTextState, columnEnd: Dp, onPaste: () -> Unit, onClear: () -> Unit) {
    if (!dock.barShown) return
    // Next to a cutout at the side, the keyboard keeps clear of it too.
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)), contentAlignment = Alignment.BottomCenter) {
        Surface(
            dock.barModifier.fillMaxWidth().height(dock.barHeight),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
        ) {
            // The small padding lets all buttons fit a window of 360 dp.
            Box(Modifier.padding(start = 8.dp, end = columnEnd), contentAlignment = Alignment.Center) {
                FormatButtons(editor, onPaste, onClear, container = MaterialTheme.colorScheme.surfaceContainerLowest)
            }
        }
    }
}
