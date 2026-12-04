package com.lanaudio.receiver

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Music-reactive visualizer drawn with a rolling rainbow gradient.
 *  - [MODE_WAVE]: two flowing waveform lines whose height follows the spectrum and whose speed
 *    follows the loudness (concept V2).
 *  - [MODE_SPECTRUM]: centred bars, one per frequency band.
 * Reads [SpectrumAnalyzer] every frame; eases to silence when no audio arrives.
 */
class VisualizerView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    companion object {
        const val MODE_OFF = 0
        const val MODE_WAVE = 1
        const val MODE_SPECTRUM = 2
        private val RAINBOW = intArrayOf(
            0xFFFF5F6D.toInt(), 0xFFFFC371.toInt(), 0xFF7CF29C.toInt(),
            0xFF4FC3F7.toInt(), 0xFFA78BFA.toInt(), 0xFFFF5F6D.toInt(),
        )
    }

    var mode = MODE_WAVE
        set(value) {
            field = value
            invalidate()
        }

    /** Gradient colours; null = the rolling rainbow. */
    var colors: IntArray? = null
        set(value) {
            field = value
            rebuildShader()
        }

    private val density = resources.displayMetrics.density
    private val line1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.5f * density; strokeCap = Paint.Cap.ROUND; alpha = 150
    }
    private val line2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * density; strokeCap = Paint.Cap.ROUND; alpha = 75
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = 140 }
    private val path = Path()
    private val rect = RectF()
    private val shaderMatrix = Matrix()
    private var shader: LinearGradient? = null

    private val shown = FloatArray(SpectrumAnalyzer.BANDS)
    private var energy = 0f
    private var phase1 = 0.0
    private var phase2 = 1.7
    private var lastFrame = 0L

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = rebuildShader()

    private fun rebuildShader() {
        if (width == 0) return
        // One gradient spanning the width; repeating so it can scroll forever without a seam.
        shader = LinearGradient(0f, 0f, width.toFloat(), 0f, colors ?: RAINBOW, null, Shader.TileMode.REPEAT)
        line1.shader = shader
        line2.shader = shader
        barPaint.shader = shader
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrame = SystemClock.uptimeMillis()
    }

    override fun onDraw(canvas: Canvas) {
        if (mode == MODE_OFF || width == 0) return
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrame).coerceIn(0, 100)) / 1000.0
        lastFrame = now

        // Ease displayed bands toward the analyser's latest (fast attack, slow decay).
        val fresh = now - SpectrumAnalyzer.updatedAt < 250
        val target = SpectrumAnalyzer.bands
        for (i in shown.indices) {
            val t = if (fresh) target[i] else 0f
            val k = if (t > shown[i]) 0.45f else 0.08f
            shown[i] += (t - shown[i]) * k
        }
        val e = if (fresh) SpectrumAnalyzer.energy else 0f
        energy += (e - energy) * 0.1f

        // Rolling rainbow: the gradient slides sideways one full width every ~20 s.
        val offset = ((now % 20_000L) / 20_000f) * width
        shaderMatrix.setTranslate(offset, 0f)
        shader?.setLocalMatrix(shaderMatrix)

        when (mode) {
            MODE_WAVE -> drawWave(canvas, dt)
            MODE_SPECTRUM -> drawSpectrum(canvas)
        }
        postInvalidateOnAnimation()
    }

    private fun bandAt(x: Float): Float {
        // Spread the spectrum across the width: lows on the left, highs on the right.
        val pos = (x / width) * (shown.size - 1)
        val i = pos.toInt().coerceIn(0, shown.size - 2)
        val f = pos - i
        return shown[i] * (1 - f) + shown[i + 1] * f
    }

    private fun drawWave(canvas: Canvas, dt: Double) {
        val mid = height / 2f
        val maxAmp = height * 0.42f
        phase1 += dt * (1.1 + 4.5 * energy)
        phase2 += dt * (0.7 + 3.0 * energy)
        drawLine(canvas, line1, mid, maxAmp, phase1, 1.0, 0.95f)
        drawLine(canvas, line2, mid, maxAmp * 0.7f, phase2, 1.6, 0.8f)
    }

    private fun drawLine(
        canvas: Canvas, paint: Paint, mid: Float, maxAmp: Float,
        phase: Double, freq: Double, gain: Float,
    ) {
        path.reset()
        val steps = 120
        for (s in 0..steps) {
            val x = width * s / steps.toFloat()
            val edge = sin(PI * s / steps).toFloat()                // taper to zero at the edges
            val amp = maxAmp * edge * (0.08f + gain * bandAt(x))   // a quiet ripple even at rest
            val y = mid + amp * sin(phase + freq * 2 * PI * s / steps * 3).toFloat() *
                sin(phase * 0.37 + freq * PI * s / steps).toFloat()
            if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, paint)
    }

    private fun drawSpectrum(canvas: Canvas) {
        val n = 48
        val gap = 4f * density
        val barW = min(6f * density, (width - gap * (n - 1)) / n)
        val total = n * barW + (n - 1) * gap
        var x = (width - total) / 2f
        for (i in 0 until n) {
            val v = bandAt(width * i / (n - 1f))
            val h = max(barW, height * (0.06f + 0.9f * v))
            rect.set(x, height - h, x + barW, height.toFloat())
            canvas.drawRoundRect(rect, barW / 2, barW / 2, barPaint)
            x += barW + gap
        }
    }
}
