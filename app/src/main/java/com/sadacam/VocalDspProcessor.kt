package com.sadacam

import kotlin.math.*

/**
 * Pro Studio Vocal Chain:
 * Spectral Wiener Denoiser -> HPF (95 Hz) -> Warm/Presence/Air EQ -> De-Esser
 * -> Opto Compressor -> Dattorro Studio Reverb (200 Hz Low-Cut) -> True-Peak Limiter
 */
class VocalDspProcessor(private val sampleRate: Int = 44100) {

    @Volatile
    var mode: AudioMode = AudioMode.NASHEED

    @Volatile
    var reverbMix: Float = AudioMode.NASHEED.defaultReverb

    private class Biquad {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var z1 = 0.0
        private var z2 = 0.0

        fun reset() { z1 = 0.0; z2 = 0.0 }

        fun setHighPass(sr: Int, freq: Double, q: Double = 0.7071) {
            val w0 = 2.0 * PI * freq / sr
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = ((1.0 + cosW) / 2.0) / a0
            b1 = (-(1.0 + cosW)) / a0
            b2 = ((1.0 + cosW) / 2.0) / a0
            a1 = (-2.0 * cosW) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setBandPass(sr: Int, freq: Double, q: Double) {
            val w0 = 2.0 * PI * freq / sr
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = alpha / a0
            b1 = 0.0
            b2 = -alpha / a0
            a1 = (-2.0 * cosW) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setPeaking(sr: Int, freq: Double, q: Double, gainDb: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freq / sr
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha / a
            b0 = (1.0 + alpha * a) / a0
            b1 = (-2.0 * cosW) / a0
            b2 = (1.0 - alpha * a) / a0
            a1 = (-2.0 * cosW) / a0
            a2 = (1.0 - alpha / a) / a0
        }

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    private val denoiser = SpectralDenoiser(sampleRate)
    private val reverb = DattorroReverb(sampleRate)

    private val hpf95 = Biquad()
    private val eqWarmth = Biquad()
    private val eqPresence = Biquad()
    private val eqAir = Biquad()
    private val deEssBand = Biquad()
    private val revLowCutL = Biquad()
    private val revLowCutR = Biquad()

    private var deEssEnv = 0.0
    private var compEnv = 0.0
    private var workBuf = FloatArray(2048)

    init {
        hpf95.setHighPass(sampleRate, 95.0, 0.7071)
        eqWarmth.setPeaking(sampleRate, 220.0, 0.85, 2.5)
        eqPresence.setPeaking(sampleRate, 2800.0, 1.1, 2.5)
        eqAir.setPeaking(sampleRate, 9500.0, 0.9, 1.5)
        deEssBand.setBandPass(sampleRate, 6600.0, 1.4)
        revLowCutL.setHighPass(sampleRate, 200.0, 0.7071)
        revLowCutR.setHighPass(sampleRate, 200.0, 0.7071)
    }

    fun reset() {
        denoiser.reset()
        reverb.reset()
        hpf95.reset()
        eqWarmth.reset()
        eqPresence.reset()
        eqAir.reset()
        deEssBand.reset()
        revLowCutL.reset()
        revLowCutR.reset()
        deEssEnv = 0.0
        compEnv = 0.0
    }

    fun processBuffer(monoIn: ShortArray, frames: Int, stereoOut: ShortArray): Float {
        val currentMode = mode
        if (currentMode == AudioMode.RAW) {
            var sumSq = 0.0
            for (i in 0 until frames) {
                val s = monoIn[i]
                stereoOut[i * 2] = s
                stereoOut[i * 2 + 1] = s
                val f = s / 32768.0
                sumSq += f * f
            }
            return sqrt(sumSq / max(1, frames)).toFloat().coerceIn(0f, 1f)
        }

        if (workBuf.size < frames) workBuf = FloatArray(frames)
        for (i in 0 until frames) {
            workBuf[i] = monoIn[i] / 32768f
        }

        // 1. STFT Spectral Wiener Noise Reduction
        denoiser.processInPlace(workBuf, frames)

        val isNasheed = (currentMode == AudioMode.NASHEED)
        val decay = if (isNasheed) 0.54f else 0.44f
        val damping = if (isNasheed) 0.48f else 0.55f
        val preDelayMs = if (isNasheed) 32f else 22f
        val wet = reverbMix.coerceIn(0f, 0.65f)
        val dry = 0.95f

        val deEssThresh = 0.045
        val deEssAtt = exp(-1.0 / (0.002 * sampleRate))
        val deEssRel = exp(-1.0 / (0.040 * sampleRate))

        val compThresh = 0.14
        val compRatio = 3.2
        val compMakeup = 1.85
        val compAtt = exp(-1.0 / (0.008 * sampleRate))
        val compRel = exp(-1.0 / (0.120 * sampleRate))

        var sumSq = 0.0

        for (i in 0 until frames) {
            var x = workBuf[i].toDouble()

            // 2. High-Pass + Studio EQ
            x = hpf95.process(x)
            x = eqWarmth.process(x)
            x = eqPresence.process(x)
            x = eqAir.process(x)

            // 3. De-Esser
            val sib = deEssBand.process(x)
            val absSib = abs(sib)
            deEssEnv = if (absSib > deEssEnv) deEssAtt * deEssEnv + (1.0 - deEssAtt) * absSib
            else deEssRel * deEssEnv + (1.0 - deEssRel) * absSib
            if (deEssEnv > deEssThresh) {
                x -= sib * ((deEssEnv - deEssThresh) / deEssEnv * 0.65)
            }

            // 4. Opto Compressor
            val absC = abs(x)
            compEnv = if (absC > compEnv) compAtt * compEnv + (1.0 - compAtt) * absC
            else compRel * compEnv + (1.0 - compRel) * absC
            val compGain = if (compEnv > compThresh) {
                val overDb = 20.0 * log10(compEnv / compThresh)
                10.0.pow((overDb / compRatio - overDb) / 20.0)
            } else 1.0
            val drySample = (x * compGain * compMakeup).toFloat()

            // 5. Dattorro Studio Hall/Plate Reverb
            val (rawRevL, rawRevR) = reverb.process(drySample, decay, damping, preDelayMs)
            val revL = revLowCutL.process(rawRevL.toDouble()).toFloat()
            val revR = revLowCutR.process(rawRevR.toDouble()).toFloat()

            // 6. True-Peak Soft Limiter (-1.0 dBFS)
            val outL = softLimit(drySample * dry + revL * wet)
            val outR = softLimit(drySample * dry + revR * wet)

            sumSq += 0.5 * (outL * outL + outR * outR)
            stereoOut[i * 2] = (outL * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            stereoOut[i * 2 + 1] = (outR * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }

        return sqrt(sumSq / max(1, frames)).toFloat().coerceIn(0f, 1f)
    }

    private fun softLimit(x: Float): Float {
        val ceiling = 0.891f
        val ax = abs(x)
        if (ax <= 0.72f) return x
        val sign = if (x >= 0f) 1f else -1f
        val excess = ax - 0.72f
        return sign * (0.72f + (ceiling - 0.72f) * tanh(excess / (ceiling - 0.72f)))
    }
}
