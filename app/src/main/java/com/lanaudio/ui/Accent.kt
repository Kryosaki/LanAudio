package com.lanaudio.ui

import android.content.res.ColorStateList
import android.graphics.Color
import androidx.core.graphics.ColorUtils

/** Helpers for the user's accent colour. */
object Accent {
    const val DEFAULT = 0xFF00FFFF.toInt()

    /** Shown as swatches in settings: cyan, blue, green, purple, pink, orange, white. */
    val PRESETS = intArrayOf(
        DEFAULT, 0xFF4FC3F7.toInt(), 0xFF3DDC97.toInt(), 0xFFA78BFA.toInt(),
        0xFFFF6FB5.toInt(), 0xFFFFA94D.toInt(), 0xFFE8EDF2.toInt(),
    )

    /** "#00FFFF", "00ffff" or "#0ff". Null if it isn't a colour. */
    fun parse(text: String): Int? {
        var hex = text.trim().removePrefix("#")
        if (hex.length == 3) hex = hex.map { "$it$it" }.joinToString("")
        if (hex.length != 6 || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return (0xFF000000 or hex.toLong(16)).toInt()
    }

    fun hex(color: Int) = "#%06X".format(color and 0xFFFFFF)

    /** Text or icons drawn on top of the accent: dark on light colours, white on dark ones. */
    fun on(accent: Int): Int =
        if (ColorUtils.calculateLuminance(accent) > 0.35) ColorUtils.blendARGB(accent, Color.BLACK, 0.85f)
        else Color.WHITE

    /** A dark wash of the accent, for halos and backgrounds. */
    fun container(accent: Int): Int = ColorUtils.blendARGB(accent, Color.BLACK, 0.78f)

    fun dim(color: Int, amount: Float): Int = ColorUtils.blendARGB(color, Color.BLACK, amount)

    /** A few neighbouring shades for the TV visualizer, first repeated at the end so it loops. */
    fun shades(accent: Int): IntArray {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(accent, hsl)
        fun shift(dh: Float, dl: Float) = ColorUtils.HSLToColor(
            floatArrayOf((hsl[0] + dh + 360f) % 360f, hsl[1], (hsl[2] + dl).coerceIn(0.25f, 0.85f))
        )
        val a = shift(0f, 0f)
        return intArrayOf(a, shift(25f, 0.08f), shift(-25f, -0.05f), shift(10f, 0.15f), a)
    }

    /** Pills: accent when selected, dark otherwise. */
    fun pillBackground(accent: Int, pill: Int) = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(ColorUtils.setAlphaComponent(pill, 128), accent, pill),
    )

    fun pillText(accent: Int, normal: Int, disabled: Int) = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(disabled, on(accent), normal),
    )

    fun checked(on: Int, off: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(on, off),
    )
}
