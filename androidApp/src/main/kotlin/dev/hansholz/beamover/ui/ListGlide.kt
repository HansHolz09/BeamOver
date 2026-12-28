package dev.hansholz.beamover.ui

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.delay

private val Glide = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntOffset.VisibilityThreshold)

/** The list measures in the frame that brings the new keys; what glides then goes on by itself. */
private const val OPEN_MILLIS = 100L

/**
 * How the items of a lazy list move, for `animateItem(placementSpec = …)`: they glide when one comes or goes ([keys]).
 * Otherwise null, as they move because one above changes its height: they have to follow that in the same frame, and an
 * animation of their own would lag behind and overlap it.
 */
@Composable
internal fun rememberGlide(keys: List<String>): FiniteAnimationSpec<IntOffset>? {
    var settled by remember { mutableStateOf(keys) }
    LaunchedEffect(keys) {
        delay(OPEN_MILLIS)
        settled = keys
    }
    return Glide.takeIf { keys != settled }
}
