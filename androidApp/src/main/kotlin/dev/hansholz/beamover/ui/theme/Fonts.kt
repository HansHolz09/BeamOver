package dev.hansholz.beamover.ui.theme

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font as NativeFont
import android.graphics.fonts.FontFamily as NativeFontFamily
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import dev.hansholz.beamover.R
import java.util.concurrent.ConcurrentHashMap

/**
 * Google Sans Flex has no Cyrillic letters; those come from Google Sans, and everything else from the system's fonts. See
 * `branding/android_fonts.py`.
 */
internal val RoundedFontFamily = FontFamily(listOf(400, 500, 600, 700).map { RoundedFont(FontWeight(it)) })

/** Compose's resource fonts can't name what stands in for missing letters. */
private class RoundedFont(override val weight: FontWeight) :
    AndroidFont(FontLoadingStrategy.Blocking, Loader, FontVariation.Settings(FontVariation.weight(weight.weight))) {
    override val style get() = FontStyle.Normal

    private object Loader : TypefaceLoader {
        override fun loadBlocking(context: Context, font: AndroidFont): Typeface? = RoundedTypefaces[context, font.weight.weight]
        override suspend fun awaitLoad(context: Context, font: AndroidFont): Typeface? = loadBlocking(context, font)
    }
}

internal object RoundedTypefaces {
    private val made = ConcurrentHashMap<Int, Typeface>()

    /** Off the main thread while the process starts, so the first frame doesn't have to. */
    fun preload(context: Context) {
        Thread({ for (weight in listOf(700, 500, 600)) get(context, weight) }, "beamover-fonts").start()
    }

    /** Null if that fails: Compose then falls back to the system's font. */
    operator fun get(context: Context, weight: Int): Typeface? = made[weight] ?: runCatching {
        made.computeIfAbsent(weight) { make(context, it) }
    }.getOrNull()

    private fun make(context: Context, weight: Int): Typeface {
        fun family(id: Int) = NativeFontFamily.Builder(
            NativeFont.Builder(context.resources, id).setWeight(weight).setFontVariationSettings("'wght' $weight").build(),
        ).build()
        return Typeface.CustomFallbackBuilder(family(R.font.google_sans_flex_rounded))
            .addCustomFallback(family(R.font.google_sans_cyrillic))
            .setSystemFallback("sans-serif")
            .setStyle(android.graphics.fonts.FontStyle(weight, android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT))
            .build()
    }
}
