package com.sadacam

import kotlin.math.*

/**
 * Dual-stage STFT Spectral Wiener Noise Reducer (512-pt Hann window, 50% overlap)
 * with continuous minimum-statistics noise floor tracking.
 */
class SpectralDenoiser(private val sampleRate: Int = 44100) {

    @Volatile
    var strength: Float = 0.80f // 0f..1f

    private val n = 512
    private val hop = 256
    private val bins = n / 2 + 1

    private val window = FloatArray(n) { i ->
        sqrt(0.5 * (1.0 - cos(2.0 * PI * i / n))).toFloat()
    }

    private val inRing = FloatArray(n)
    private val outAccum = FloatArray(n)
    private val outQueue = FloatArray(n * 2)
    private var inPos = 0
    private var outQueueRead = 0
    private var outQueueWrite = 0

    private val fftRe = DoubleArray(n)
    private val fftIm = DoubleArray(n)
    private val noisePow = DoubleArray(bins) { 1e-5 }
    private val minPow = DoubleArray(bins) { 1e-5 }
    private val prevGain = DoubleArray(bins) { 1.0 }
    private var frameCount = 0

    fun reset() {
        inRing.fill(0f)
        outAccum.fill(0f)
        outQueue.fill(0f)
        inPos = 0
        outQueueRead = 0
        outQueueWrite = 0
        noisePow.fill(1e-5)
        minPow.fill(1e-5)
        prevGain.fill(1.0)
        frameCount = 0
    }

    fun processInPlace(buffer: FloatArray, count: Int) {
        if (strength <= 0.01f) return
        for (i in 0 until count) {
            inRing[inPos++] = buffer[i]
            if (inPos == n) {
                processFrame()
                System.arraycopy(inRing, hop, inRing, 0, hop)
                inPos = hop
            }
            buffer[i] = if (outQueueRead < outQueueWrite) {
                val v = outQueue[outQueueRead++]
                if (outQueueRead == outQueueWrite) {
                    outQueueRead = 0
                    outQueueWrite = 0
                }
                v
            } else {
                0f
            }
        }
    }

    private fun processFrame() {
        frameCount++
        for (i in 0 until n) {
            fftRe[i] = (inRing[i] * window[i]).toDouble()
            fftIm[i] = 0.0
        }
        fft(fftRe, fftIm, false)

        val overSub = 1.2 + strength * 1.8       // up to 3.0x over-subtraction
        val gainFloor = 0.15 - strength * 0.13   // down to 0.02 (-34 dB)

        for (k in 0 until bins) {
            val re = fftRe[k]
            val im = fftIm[k]
            val magSq = re * re + im * im

            if (frameCount <= 12) {
                noisePow[k] = (noisePow[k] * (frameCount - 1) + magSq) / frameCount
                minPow[k] = noisePow[k]
            } else {
                // Continuous minimum-statistics tracking so it adapts even if user speaks immediately
                minPow[k] = if (magSq < minPow[k]) {
                    0.85 * minPow[k] + 0.15 * magSq
                } else {
                    minPow[k] * 1.003
                }
                noisePow[k] = 0.92 * noisePow[k] + 0.08 * minPow[k]
            }

            val snrPost = magSq / (noisePow[k] * overSub + 1e-12)
            var wienerGain = max(gainFloor, (snrPost - 1.0) / (snrPost + 1e-12))
            wienerGain = 0.55 * prevGain[k] + 0.45 * wienerGain
            prevGain[k] = wienerGain

            fftRe[k] = re * wienerGain
            fftIm[k] = im * wienerGain
            if (k in 1 until n / 2) {
                fftRe[n - k] = fftRe[k]
                fftIm[n - k] = -fftIm[k]
            }
        }

        fft(fftRe, fftIm, true)

        for (i in 0 until n) {
            outAccum[i] += (fftRe[i] * window[i]).toFloat()
        }
        for (i in 0 until hop) {
            if (outQueueWrite < outQueue.size) {
                outQueue[outQueueWrite++] = outAccum[i]
            }
        }
        System.arraycopy(outAccum, hop, outAccum, 0, hop)
        for (i in hop until n) outAccum[i] = 0f
    }

    private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        val sign = if (inverse) 1.0 else -1.0
        while (len <= n) {
            val ang = sign * 2.0 * PI / len
            val wLenRe = cos(ang)
            val wLenIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until len / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + len / 2] * wRe - im[i + k + len / 2] * wIm
                    val vIm = re[i + k + len / 2] * wIm + im[i + k + len / 2] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + len / 2] = uRe - vRe
                    im[i + k + len / 2] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            val invN = 1.0 / n
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }
}
