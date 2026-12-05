package com.lanaudio.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette

/** Picks colours from album art and tones them down for a black background. */
object ArtColors {

    /** Call off the main thread. */
    fun accent(art: Bitmap): Int? {
        val p = Palette.from(art).maximumColorCount(16).generate()
        val sw = p.vibrantSwatch ?: p.lightVibrantSwatch ?: p.mutedSwatch ?: p.lightMutedSwatch
            ?: p.dominantSwatch ?: return null
        return tame(sw.rgb, lightness = 0.62f)
    }

    // first colour repeated at the end so the scrolling gradient loops cleanly
    fun gradient(art: Bitmap): IntArray? {
        val p = Palette.from(art).maximumColorCount(24).generate()
        val picks = listOfNotNull(
            p.vibrantSwatch, p.lightVibrantSwatch, p.mutedSwatch, p.darkVibrantSwatch, p.lightMutedSwatch,
        ).map { tame(it.rgb, lightness = 0.6f) }.distinct()
        if (picks.size < 2) return null
        return (picks.take(4) + picks.first()).toIntArray()
    }

    private fun tame(rgb: Int, lightness: Float): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(rgb, hsl)
        hsl[1] = hsl[1].coerceIn(0.35f, 0.8f)
        hsl[2] = lightness
        return ColorUtils.HSLToColor(hsl) or Color.BLACK
    }
}
