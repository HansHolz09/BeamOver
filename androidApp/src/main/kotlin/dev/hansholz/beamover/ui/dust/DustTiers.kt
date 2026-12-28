/*
 * Parts of the effect are derived from DustDissolve (repgem-catalog,
 * packages/android/dust-dissolve-android); the rest is BeamOver's own.
 *
 * MIT License
 *
 * Copyright (c) 2026 ismnoiet
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package dev.hansholz.beamover.ui.dust

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.graphics.get
import dev.hansholz.beamover.BeamOverSettings
import dev.hansholz.beamover.diagnostics.Diagnostics

internal object DustTiers {
    fun detect(context: Context): DustTier {
        when (Diagnostics.dustTier) {
            "full" -> return DustTier.FULL
            "reduced", "clip" -> return DustTier.REDUCED
            "none" -> return DustTier.NONE
        }
        if (!BeamOverSettings.dustEffectEnabled(context) || !canRun(context)) return DustTier.NONE
        if (Build.VERSION.SDK_INT < 33) return DustTier.REDUCED
        if (context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true) return DustTier.REDUCED
        val power = context.getSystemService(PowerManager::class.java)
        if (power != null && (power.isPowerSaveMode || power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE)) return DustTier.REDUCED
        return DustTier.FULL
    }

    /**
     * Animations turned off are a lasting user choice; power-save mode and heat are passing states and only reduce the
     * effect.
     */
    fun canRun(context: Context): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f

    val shaderErosion: Boolean get() = Build.VERSION.SDK_INT >= 33 && Diagnostics.dustTier != "clip"
}
