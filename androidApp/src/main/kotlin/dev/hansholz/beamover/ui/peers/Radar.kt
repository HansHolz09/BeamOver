@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.peers

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import kotlin.math.pow

private const val WAVES = 3
private const val WAVE_MS = 3_300

/** The clock is read only while drawing: the animation never recomposes. */
@Composable
fun Radar(modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.primary
    val clock = rememberInfiniteTransition(label = "radar").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(WAVE_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "t",
    )
    Box(modifier, contentAlignment = Alignment.Center) {
        Spacer(
            Modifier.fillMaxSize().drawBehind {
                val max = size.minDimension / 2
                val t = clock.value
                repeat(WAVES) { i ->
                    val p = (t + i.toFloat() / WAVES) % 1f
                    val radius = max * (1f - (1f - p).pow(2.2f))
                    // Smooth fade-in over the first fifth, then a long fade-out to exactly 0 at p = 1.
                    val fadeIn = (p / 0.2f).coerceAtMost(1f).let { it * it * (3 - 2 * it) }
                    val alpha = 0.32f * fadeIn * (1f - p).pow(1.6f)
                    drawCircle(color.copy(alpha = alpha), radius)
                }
            },
        )
        Box(
            Modifier
                .size(44.dp)
                // One lobe (a ninth of a turn) per round of the clock, so the loop has no seam.
                .graphicsLayer { rotationZ = clock.value * 40f }
                .background(MaterialTheme.colorScheme.primaryContainer, MaterialShapes.Cookie9Sided.toShape()),
        )
        Icon(painterResource(R.drawable.ic_sym_bluetooth), null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(24.dp))
    }
}
