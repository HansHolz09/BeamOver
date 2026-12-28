@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.drop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.hansholz.beamover.R
import dev.hansholz.beamover.ui.theme.ShapeIcon

/** Covers the composer while something is held over the window. */
@Composable
internal fun DropHint(visible: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(visible, modifier, enter = fadeIn(), exit = fadeOut()) {
        Surface(
            Modifier.fillMaxSize(),
            shape = MaterialTheme.shapes.extraLargeIncreased,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            border = BorderStroke(3.dp, MaterialTheme.colorScheme.primary),
        ) {
            // With many files the composer is higher than the screen: the hint stays near its top.
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.heightIn(max = 240.dp).fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val spec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
                    val pop by animateFloatAsState(if (visible) 1f else 0.6f, spec, label = "pop")
                    ShapeIcon(
                        R.drawable.ic_sym_download, Modifier.graphicsLayer { scaleX = pop; scaleY = pop },
                        shape = MaterialShapes.SoftBurst, size = 72.dp,
                        container = MaterialTheme.colorScheme.primary, ink = MaterialTheme.colorScheme.onPrimary,
                    )
                    Text(stringResource(R.string.drop_title), style = MaterialTheme.typography.titleLargeEmphasized, textAlign = TextAlign.Center)
                    Text(stringResource(R.string.drop_hint), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                }
            }
        }
    }
}
