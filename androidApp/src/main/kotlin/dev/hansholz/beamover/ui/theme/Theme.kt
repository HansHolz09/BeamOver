package dev.hansholz.beamover.ui.theme

import android.content.Context
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.edit
import dev.hansholz.beamover.ui.received.copy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object BeamOverColors {
    val Petrol = Color(0xFF088A8A)
}

// Every role that shows is set: one left out would fall back to Material's baseline, whose surfaces and inverse colors
// are purple.
private val Light = lightColorScheme(
    primary = BeamOverColors.Petrol,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFA9F0E1),
    onPrimaryContainer = Color(0xFF00201C),
    inversePrimary = Color(0xFF5FDCC3),
    secondary = Color(0xFF4A6360),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCE8E3),
    onSecondaryContainer = Color(0xFF051F1D),
    tertiary = Color(0xFF456179),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFCCE5FF),
    onTertiaryContainer = Color(0xFF001E31),
    background = Color(0xFFF5FBF9),
    surface = Color(0xFFF5FBF9),
    onBackground = Color(0xFF171D1B),
    onSurface = Color(0xFF171D1B),
    surfaceBright = Color(0xFFF9FEFC),
    surfaceDim = Color(0xFFD5DBD9),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFEFF5F3),
    surfaceContainer = Color(0xFFE9EFED),
    surfaceContainerHigh = Color(0xFFE3EAE8),
    surfaceContainerHighest = Color(0xFFDDE4E2),
    surfaceVariant = Color(0xFFDAE5E1),
    onSurfaceVariant = Color(0xFF3F4947),
    outline = Color(0xFF6F7977),
    outlineVariant = Color(0xFFBEC9C6),
    inverseSurface = Color(0xFF2B3230),
    inverseOnSurface = Color(0xFFECF2F0),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF5FDCC3),
    onPrimary = Color(0xFF003731),
    primaryContainer = Color(0xFF005048),
    onPrimaryContainer = Color(0xFF9EF2DF),
    inversePrimary = BeamOverColors.Petrol,
    secondary = Color(0xFFB1CCC7),
    onSecondary = Color(0xFF1C3532),
    secondaryContainer = Color(0xFF334B48),
    onSecondaryContainer = Color(0xFFCCE8E3),
    tertiary = Color(0xFFADCAE5),
    onTertiary = Color(0xFF153349),
    tertiaryContainer = Color(0xFF2D4960),
    onTertiaryContainer = Color(0xFFCCE5FF),
    background = Color(0xFF0E1513),
    surface = Color(0xFF0E1513),
    onBackground = Color(0xFFDDE4E2),
    onSurface = Color(0xFFDDE4E2),
    surfaceBright = Color(0xFF343B39),
    surfaceDim = Color(0xFF0E1513),
    surfaceContainerLowest = Color(0xFF09100E),
    surfaceContainerLow = Color(0xFF161D1B),
    surfaceContainer = Color(0xFF1A2120),
    surfaceContainerHigh = Color(0xFF252B2A),
    surfaceContainerHighest = Color(0xFF2F3635),
    surfaceVariant = Color(0xFF3F4947),
    onSurfaceVariant = Color(0xFFBEC9C6),
    outline = Color(0xFF899390),
    outlineVariant = Color(0xFF3F4947),
    inverseSurface = Color(0xFFDDE4E2),
    inverseOnSurface = Color(0xFF2B3230),
)

/** The screen is toned, and groups and cards stand out by being brighter (in dark mode too) instead of by a shadow. */
internal val ColorScheme.screen: Color get() = surfaceContainer
internal val ColorScheme.card: Color get() = surfaceBright

/**
 * Floats over screen and cards alike, so it is brighter than both, in light mode with the help of its shadow. Mixed in
 * dark mode: no role is certain to be brighter than [card] in the dynamic colors of every Android version.
 */
internal val ColorScheme.toast: Color
    get() = if (surface.luminance() < 0.5f) onSurface.copy(alpha = 0.1f).compositeOver(card) else surfaceContainerLowest

class Appearance(context: Context) {
    private val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private val _dynamicColor = MutableStateFlow(prefs.getBoolean(KEY_DYNAMIC, false))

    val dynamicColor: StateFlow<Boolean> = _dynamicColor

    fun setDynamicColor(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_DYNAMIC, enabled) }
        _dynamicColor.value = enabled
    }

    companion object {
        val supportsDynamicColor get() = Build.VERSION.SDK_INT >= 31
        private const val KEY_DYNAMIC = "dynamicColor"
    }
}

private val BeamOverTypography = Typography().run {
    fun TextStyle.rounded() = copy(fontFamily = RoundedFontFamily)
    fun TextStyle.bold() = copy(fontWeight = FontWeight.Bold)
    copy(
        displayLarge = displayLarge.rounded(),
        displayLargeEmphasized = displayLargeEmphasized.rounded(),
        displayMedium = displayMedium.rounded(),
        displayMediumEmphasized = displayMediumEmphasized.rounded(),
        displaySmall = displaySmall.rounded(),
        displaySmallEmphasized = displaySmallEmphasized.rounded(),
        headlineLarge = headlineLarge.rounded(),
        headlineLargeEmphasized = headlineLargeEmphasized.rounded().bold(),
        headlineMedium = headlineMedium.rounded(),
        headlineMediumEmphasized = headlineMediumEmphasized.rounded().bold(),
        headlineSmall = headlineSmall.rounded(),
        headlineSmallEmphasized = headlineSmallEmphasized.rounded().bold(),
        titleLarge = titleLarge.rounded(),
        titleLargeEmphasized = titleLargeEmphasized.rounded().bold(),
        titleMedium = titleMedium.rounded(),
        titleMediumEmphasized = titleMediumEmphasized.rounded().bold(),
        titleSmall = titleSmall.rounded(),
        titleSmallEmphasized = titleSmallEmphasized.rounded().bold(),
        labelLarge = labelLarge.rounded(),
        labelLargeEmphasized = labelLargeEmphasized.rounded(),
        labelMedium = labelMedium.rounded(),
        labelMediumEmphasized = labelMediumEmphasized.rounded(),
        labelSmall = labelSmall.rounded(),
        labelSmallEmphasized = labelSmallEmphasized.rounded(),
    )
}

@Composable
fun BeamOverTheme(dynamicColor: Boolean, content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        dynamicColor && Appearance.supportsDynamicColor -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> Dark
        else -> Light
    }
    MaterialExpressiveTheme(colorScheme = scheme, motionScheme = MotionScheme.expressive(), typography = BeamOverTypography, content = content)
}
