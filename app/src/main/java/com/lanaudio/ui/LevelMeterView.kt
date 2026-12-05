package com.lanaudio.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Level meter, or a thin line when segments = 1 (also used as a progress bar). */
class LevelMeterView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    var segments = 28
    var litColor = 0xFF4FC3F7.toInt()
    var hotColor = 0xFFFFB547.toInt()
    var offColor = 0xFF1F2A36.toInt()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val gap = 3f * resources.displayMetrics.density
    private var shown = 0f
    private var target = 0f

    var anchorStart = false

    fun setProgress(fraction: Float) {
        target = fraction.coerceIn(0f, 1f)
        shown = target
        invalidate()
    }

    fun setLevel(level: Float) {
        target = level.coerceIn(0f, 1f)
        if (target > shown) shown = target
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        if (segments <= 1) {
            paint.color = offColor
            rect.set(0f, 0f, width.toFloat(), h)
            canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
            val bar = width * shown
            paint.color = litColor
            if (anchorStart) rect.set(0f, 0f, bar, h) else rect.set((width - bar) / 2f, 0f, (width + bar) / 2f, h)
            canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
            if (shown > target) {
                shown = max(target, shown - 0.015f)
                postInvalidateOnAnimation()
            }
            return
        }
        val n = segments
        val w = (width - gap * (n - 1)) / n
        val radius = min(w, h) / 2f
        val lit = (shown * n).roundToInt()
        for (i in 0 until n) {
            paint.color = when {
                i >= lit -> offColor
                i >= (n * 0.82f).toInt() -> hotColor
                else -> litColor
            }
            val x = i * (w + gap)
            rect.set(x, 0f, x + w, h)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
        if (shown > target) {
            shown = max(target, shown - 0.015f)
            postInvalidateOnAnimation()
        }
    }
}
