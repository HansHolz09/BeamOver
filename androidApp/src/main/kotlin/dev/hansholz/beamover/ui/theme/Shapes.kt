@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.theme

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.toPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon

/**
 * The progress is read only while drawing, so a morphing shape never recomposes; drawn as a path, not clipped, so its
 * edge stays smooth.
 */
@Composable
internal fun Modifier.morphBackground(morph: Morph, brush: Brush, progress: () -> Float): Modifier {
    val path = remember { Path() }
    val matrix = remember { Matrix() }
    return drawBehind {
        morph.toPath(progress(), path)
        matrix.reset()
        matrix.scale(size.width, size.height)
        path.transform(matrix)
        path.translate(size.center - path.getBounds().center)
        drawPath(path, brush)
    }
}

@Composable
internal fun ShapeTile(
    shape: RoundedPolygon,
    color: Color,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    var morph by remember { mutableStateOf(Morph(shape, shape)) }
    var current by remember { mutableStateOf(shape) }
    val progress = remember { Animatable(1f) }
    val motion = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    LaunchedEffect(shape) {
        if (shape == current) return@LaunchedEffect
        progress.snapTo(0f)
        morph = Morph(current, shape)
        current = shape
        progress.animateTo(1f, motion)
    }
    Box(modifier.morphBackground(morph, SolidColor(color)) { progress.value }, contentAlignment = Alignment.Center, content = content)
}

@Composable
internal fun ShapeIcon(
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    shape: RoundedPolygon = MaterialShapes.Cookie9Sided,
    size: Dp = 48.dp,
    container: Color = MaterialTheme.colorScheme.primaryContainer,
    ink: Color = MaterialTheme.colorScheme.onPrimaryContainer,
) {
    ShapeTile(shape, container, modifier.size(size)) { Icon(painterResource(icon), null, tint = ink, modifier = Modifier.size(size / 2)) }
}
