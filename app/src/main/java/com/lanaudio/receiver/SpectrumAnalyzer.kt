package com.lanaudio.receiver

import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Turns the PCM the TV is about to play into [BANDS] log-spaced frequency bands (0..1) for the
 * visualizer. Fed from the playback thread right before audio goes to the AudioTrack, so the
 * picture lines up with what you hear. Runs only while [enabled] (visualizer on screen).
 */
object SpectrumAnalyzer {

    const val BANDS = 32
    private const val N = 1024                      // FFT size (~21 ms at 48 kHz)
    private const val HOP = 1600                    // analyse ~30 times per second

    @Volatile var enabled = false

    /** Latest band magnitudes, 0..1. A new array per update; never mutated after publishing. */
    @Volatile var bands: FloatArray = FloatArray(BANDS)
        private set

    /** Overall loudness, 0..1. */
    @Volatile var energy = 0f
        private set

    @Volatile var updatedAt = 0L
        private set

    private val ring = FloatArray(N)
    private var ringPos = 0
    private var sinceLast = 0
    private var sampleRate = 48_000

    private val window = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / (N - 1))).toFloat() }
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val bitrev = IntArray(N).also { r ->
        val bits = Integer.numberOfTrailingZeros(N)
        for (i in 0 until N) {
            var x = i
            var y = 0
            repeat(bits) { y = (y shl 1) or (x and 1); x = x shr 1 }
            r[i] = y
        }
    }

    /** PCM16 LE interleaved → mono into the ring buffer; analyse every [HOP] samples. */
    fun feed(pcm: ByteArray, channels: Int, rate: Int) {
        if (!enabled) return
        sampleRate = rate
        val frameBytes = channels * 2
        var i = 0
        while (i + frameBytes <= pcm.size) {
            var sum = 0
            for (c in 0 until channels) {
                val o = i + c * 2
                sum += ((pcm[o + 1].toInt() shl 8) or (pcm[o].toInt() and 0xFF)).toShort().toInt()
            }
            ring[ringPos] = sum / (channels * 32768f)
            ringPos = (ringPos + 1) % N
            i += frameBytes
        }
        sinceLast += pcm.size / frameBytes
        if (sinceLast >= HOP) {
            sinceLast = 0
            analyse()
        }
    }

    private fun analyse() {
        var sq = 0f
        for (k in 0 until N) {
            val s = ring[(ringPos + k) % N]
            sq += s * s
            val j = bitrev[k]
            re[j] = s * window[k]
            im[j] = 0f
        }
        fft()

        val out = FloatArray(BANDS)
        val nyquist = sampleRate / 2f
        val fMin = 40f
        val fMax = min(16_000f, nyquist)
        for (b in 0 until BANDS) {
            val lo = fMin * (fMax / fMin).pow(b / BANDS.toFloat())
            val hi = fMin * (fMax / fMin).pow((b + 1) / BANDS.toFloat())
            val k0 = max(1, (lo / nyquist * (N / 2)).toInt())
            val k1 = max(k0 + 1, (hi / nyquist * (N / 2)).toInt())
            var peak = 0f
            for (k in k0 until min(k1, N / 2)) {
                val m = sqrt(re[k] * re[k] + im[k] * im[k])
                if (m > peak) peak = m
            }
            // Magnitude → dB → 0..1 over a 60 dB window, with a gentle tilt so highs aren't flat.
            val db = 20f * log10(peak / (N / 4f) + 1e-9f) + b * 0.35f
            out[b] = ((db + 60f) / 60f).coerceIn(0f, 1f)
        }
        bands = out
        energy = (sqrt(sq / N) * 3.2f).coerceIn(0f, 1f)
        updatedAt = SystemClock.uptimeMillis()
    }

    /** In-place iterative radix-2 FFT on [re]/[im] (input already in bit-reversed order). */
    private fun fft() {
        var size = 2
        while (size <= N) {
            val half = size / 2
            val step = -2.0 * PI / size
            for (start in 0 until N step size) {
                for (k in 0 until half) {
                    val a = step * k
                    val wr = cos(a).toFloat()
                    val wi = sin(a).toFloat()
                    val i = start + k
                    val j = i + half
                    val tr = wr * re[j] - wi * im[j]
                    val ti = wr * im[j] + wi * re[j]
                    re[j] = re[i] - tr
                    im[j] = im[i] - ti
                    re[i] += tr
                    im[i] += ti
                }
            }
            size *= 2
        }
    }
}
