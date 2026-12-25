package com.orion.hometheater.ui.components

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import com.orion.hometheater.ui.theme.OrionColors

data class OrionAppPalette(
    val light: Color,
    val dark: Color,
    val darkText: Boolean = false,
) {
    companion object {
        val Netflix = OrionAppPalette(Color(0xFFC3131C), Color(0xFF5F060B))
        val YouTube = OrionAppPalette(Color(0xFFF4F4F5), Color(0xFFC9CBD2), darkText = true)
        val Megogo = OrionAppPalette(Color(0xFF1F6FE0), Color(0xFF0B2F73))
        val Spotify = OrionAppPalette(Color(0xFF1F9D55), Color(0xFF0B4A28))
        val Kodi = OrionAppPalette(Color(0xFF1C8FB8), Color(0xFF0B3F58))
        val Browser = OrionAppPalette(Color(0xFF6A5AD0), Color(0xFF2D2468))
        val Files = OrionAppPalette(Color(0xFFC98A2B), Color(0xFF6A4110))
        val AddShortcut = OrionAppPalette(Color(0xDB1E212C), Color(0xDB12141C))

        fun fromIcon(icon: Bitmap): OrionAppPalette {
            val software = if (icon.config == Bitmap.Config.HARDWARE) {
                icon.copy(Bitmap.Config.ARGB_8888, false) ?: return AddShortcut
            } else icon
            val miniature = Bitmap.createScaledBitmap(software, 24, 24, true)
            val pixels = IntArray(24 * 24)
            miniature.getPixels(pixels, 0, 24, 0, 0, 24, 24)
            if (miniature !== software) miniature.recycle()
            if (software !== icon) software.recycle()

            val hsv = FloatArray(3)
            val totals = FloatArray(12)
            val saturation = FloatArray(12)
            val value = FloatArray(12)
            val reds = FloatArray(12)
            val greens = FloatArray(12)
            val blues = FloatArray(12)
            for (pixel in pixels) {
                val alpha = android.graphics.Color.alpha(pixel)
                if (alpha < 128) continue
                android.graphics.Color.colorToHSV(pixel, hsv)
                val weight = hsv[1] * hsv[2] * (alpha / 255f)
                val bin = (hsv[0] / 30f).toInt().coerceIn(0, 11)
                totals[bin] += weight
                saturation[bin] += hsv[1] * weight
                value[bin] += hsv[2] * weight
                reds[bin] += android.graphics.Color.red(pixel) * weight
                greens[bin] += android.graphics.Color.green(pixel) * weight
                blues[bin] += android.graphics.Color.blue(pixel) * weight
            }
            val bin = totals.indices.maxBy { totals[it] }
            val weight = totals[bin]
            if (weight < 1f) return AddShortcut
            val dominant = Color(
                (reds[bin] / (weight * 255f)).coerceIn(0f, 1f),
                (greens[bin] / (weight * 255f)).coerceIn(0f, 1f),
                (blues[bin] / (weight * 255f)).coerceIn(0f, 1f),
            )
            val strength = saturation[bin] / weight
            val brightness = value[bin] / weight
            val surface = lerp(dominant, OrionColors.surfaceApp, if (brightness > .75f) .35f else .2f)
            val shade = lerp(surface, OrionColors.surfaceApp, .45f + .15f * strength)
            return OrionAppPalette(surface, shade)
        }
    }
}

