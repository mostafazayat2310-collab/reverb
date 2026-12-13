package com.sadacam

import kotlin.math.*

/**
 * Real-time STFT Spectral Wiener Noise Reducer (512-pt Hann window, 50% overlap).
 * Learns room noise floor adaptively and suppresses hiss/hum even while speaking/singing.
 */
class SpectralDenoiser(private val sampleRate: Int = 44100) {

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
    private val noisePow = DoubleArray(bins) { 1e-6 }
    private val prevGain = DoubleArray(bins) { 1.0 }
    private var frameCount = 0

    fun reset() {
        inRing.fill(0f)
        outAccum.fill(0f)
        outQueue.fill(0f)
        inPos = 0
        outQueueRead = 0
        outQueueWrite = 0
        noisePow.fill(1e-6)
        prevGain.fill(1.0)
        frameCount = 0
    }

    fun processInPlace(buffer: FloatArray, count: Int) {
        for (i in 0 until count) {
            inRing[inPos++] = buffer[i]
            if (inPos == n) {
                processFrame()
                // Shift 50% overlap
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

        val alphaSmooth = 0.96
        val overSub = 1.65
        val gainFloor = 0.08 // -22 dB floor to prevent musical noise

        for (k in 0 until bins) {
            val re = fftRe[k]
            val im = fftIm[k]
            val magSq = re * re + im * im

            // Adaptive minimum-tracking noise floor estimation
            if (frameCount <= 18) {
                noisePow[k] = (noisePow[k] * (frameCount - 1) + magSq) / frameCount
            } else if (magSq < noisePow[k] * 2.2) {
                noisePow[k] = alphaSmooth * noisePow[k] + (1.0 - alphaSmooth) * magSq
            } else {
                noisePow[k] = min(noisePow[k] * 1.002, magSq)
            }

            val snrPost = magSq / (noisePow[k] * overSub + 1e-12)
            var wienerGain = max(gainFloor, (snrPost - 1.0) / (snrPost + 1e-12))
            // Smooth gain across time to avoid watery artifacts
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
