@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalFoundationApi::class)

package dev.hansholz.beamover.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.VerticalDragHandle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.ui.theme.screen

internal val ColorScheme.historyColumn: Color get() = surfaceContainerHigh

@Composable
internal fun lowWindow() = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } < 480.dp

@Composable
internal fun topBarHeight(): Dp = with(LocalDensity.current) {
    maxOf(if (lowWindow()) 56.dp else 72.dp, MaterialTheme.typography.headlineLargeEmphasized.lineHeight.toDp() + 12.dp)
}

@Composable
internal fun barColors(container: Color) =
    TopAppBarDefaults.topAppBarColors(containerColor = container, scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest)

@Composable
internal fun BeamOverTopBar(scrollBehavior: TopAppBarScrollBehavior, visibility: (@Composable () -> Unit)?, modifier: Modifier = Modifier) = TopAppBar(
    title = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLargeEmphasized, maxLines = 1, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.width(16.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { visibility?.invoke() }
        }
    },
    expandedHeight = topBarHeight(),
    colors = barColors(MaterialTheme.colorScheme.screen),
    scrollBehavior = scrollBehavior,
    contentPadding = PaddingValues(end = 8.dp),
    modifier = modifier,
)

internal const val GripWidth = 24f

@Composable
internal fun ColumnResizeGrip(modifier: Modifier, onDrag: (Float) -> Unit) {
    val density = LocalDensity.current
    val interaction = remember { MutableInteractionSource() }
    val label = stringResource(R.string.a11y_resize_columns)
    Box(
        modifier
            .fillMaxHeight()
            .width(GripWidth.dp)
            .draggable(
                orientation = Orientation.Horizontal,
                interactionSource = interaction,
                // Right to left, the history is on the left: dragging left then narrows it.
                reverseDirection = LocalLayoutDirection.current == LayoutDirection.Rtl,
                state = rememberDraggableState { px -> onDrag(with(density) { px.toDp() }.value) },
            )
            .pointerHoverIcon(PointerIcon.Hand)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { VerticalDragHandle(interactionSource = interaction) }
}
