@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.peers

import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

internal val avatarPalettes = listOf(
    listOf(Color(0xFF2ED4B4), Color(0xFF088595)),
    listOf(Color(0xFFFF7A59), Color(0xFFFF3D7F)),
    listOf(Color(0xFF22C1A4), Color(0xFF1C8DD9)),
    listOf(Color(0xFFFFB13D), Color(0xFFFF6A3D)),
    listOf(Color(0xFF8E4DFF), Color(0xFFD14DFF)),
    listOf(Color(0xFF4CC26A), Color(0xFF1FA59A)),
)

/** Full enough in the middle for two letters and close enough to a circle for the ring. */
internal val avatarShapes = listOf(
    MaterialShapes.Cookie9Sided, MaterialShapes.Clover4Leaf, MaterialShapes.Sunny,
    MaterialShapes.Cookie6Sided, MaterialShapes.Pentagon, MaterialShapes.Cookie4Sided, MaterialShapes.Clover8Leaf,
)

internal fun initials(name: String): String {
    val words = name.split(' ', '-', '_', '’', '\'').filter { it.isNotBlank() }
    return when {
        words.isEmpty() -> "?"
        words.size == 1 -> words[0].take(2)
        else -> "${words[0].first()}${words[1].first()}"
    }.uppercase()
}

private val InkOnLight = Color(0xFF00201C)

/**
 * Whichever of white and dark ink has the higher WCAG contrast ratio in the middle of the gradient, where the initials
 * sit.
 */
internal fun inkFor(palette: List<Color>): Color {
    val middle = lerp(palette.first(), palette.last(), 0.5f).luminance()
    val onWhite = 1.05f / (middle + 0.05f)
    val onInk = (middle + 0.05f) / (InkOnLight.luminance() + 0.05f)
    return if (onInk > onWhite) InkOnLight else Color.White
}
