package com.sadacam

import kotlin.math.*

/**
 * Full Studio Vocal Mastering Chain — Calibrated from user's vocal recording:
 * - Balanced Midrange (1.2 kHz + 3.2 kHz) + controlled 260 Hz mud-cut
 * - Aggressive Split-Band De-Esser (6.2 kHz) + 8 kHz silk roll-off (eliminates 'س' whistle)
 * - Deep, Warm Dattorro Hall Reverb (135 Hz Low-Cut + 35-45ms Pre-Delay + longer smooth decay)
 */
class VocalDspProcessor(private val sampleRate: Int = 44100) {

    @Volatile var mode: AudioMode = AudioMode.NASHEED
    @Volatile var reverbMix: Float = AudioMode.NASHEED.defaultReverb
    @Volatile var denoiseStrength: Float = AudioMode.NASHEED.defaultDenoise
    @Volatile var doublerMix: Float = AudioMode.NASHEED.defaultDoubler
    @Volatile var warmthDb: Float = 0.5f

    private class Biquad {
        private var b0 = 1.0; private var b1 = 0.0; private var b2 = 0.0
        private var a1 = 0.0; private var a2 = 0.0
        private var z1 = 0.0; private var z2 = 0.0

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
            b0 = alpha / a0; b1 = 0.0; b2 = -alpha / a0
            a1 = (-2.0 * cosW) / a0; a2 = (1.0 - alpha) / a0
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

    private val hpfStage1 = Biquad()
    private val hpfStage2 = Biquad()
    private val eqWarmth = Biquad()
    private val eqMudCut = Biquad()
    private val eqMidBody = Biquad()
    private val eqPresence = Biquad()
    private val eqSilkCut = Biquad()
    private val deEssBand = Biquad()
    private val revLowCutL = Biquad()
    private val revLowCutR = Biquad()

    private var gateEnv = 0.0
    private var gateGain = 0.02
    private var gateOpen = false
    private var deEssEnv = 0.0
    private var comp1Env = 0.0
    private var comp2Env = 0.0

    private val dblBuf = FloatArray((sampleRate * 0.04).toInt())
    private var dblIdx = 0
    private var dblPhase = 0.0
    private var lastWarmthDb = 0.5f

    private var workBuf = FloatArray(2048)

    init {
        hpfStage1.setHighPass(sampleRate, 90.0, 0.7071)
        hpfStage2.setHighPass(sampleRate, 90.0, 0.7071)
        eqWarmth.setPeaking(sampleRate, 170.0, 0.85, 0.5)
        eqMudCut.setPeaking(sampleRate, 260.0, 1.2, -2.0)
        eqMidBody.setPeaking(sampleRate, 1200.0, 0.8, 2.2)
        eqPresence.setPeaking(sampleRate, 3200.0, 1.0, 1.8)
        eqSilkCut.setPeaking(sampleRate, 8000.0, 0.8, -2.2)
        deEssBand.setBandPass(sampleRate, 6200.0, 1.0)
        revLowCutL.setHighPass(sampleRate, 135.0, 0.7071)
        revLowCutR.setHighPass(sampleRate, 135.0, 0.7071)
    }

    fun reset() {
        denoiser.reset()
        reverb.reset()
        hpfStage1.reset(); hpfStage2.reset()
        eqWarmth.reset(); eqMudCut.reset(); eqMidBody.reset(); eqPresence.reset(); eqSilkCut.reset()
        deEssBand.reset(); revLowCutL.reset(); revLowCutR.reset()
        dblBuf.fill(0f); dblIdx = 0; dblPhase = 0.0
        gateEnv = 0.0; gateGain = 0.02; gateOpen = false
        deEssEnv = 0.0; comp1Env = 0.0; comp2Env = 0.0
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

        if (abs(warmthDb - lastWarmthDb) > 0.1f) {
            lastWarmthDb = warmthDb
            eqWarmth.setPeaking(sampleRate, 170.0, 0.85, warmthDb.toDouble())
        }

        denoiser.strength = denoiseStrength
        if (workBuf.size < frames) workBuf = FloatArray(frames)
        for (i in 0 until frames) workBuf[i] = monoIn[i] / 32768f

        denoiser.processInPlace(workBuf, frames)

        val isNasheed = (currentMode == AudioMode.NASHEED)
        val isPodcast = (currentMode == AudioMode.PODCAST)
        val decay = when {
            isNasheed -> 0.74f
            isPodcast -> 0.30f
            else -> 0.67f
        }
        val damping = if (isNasheed) 0.58f else 0.64f
        val preDelayMs = if (isNasheed) 45f else 35f
        val wet = reverbMix.coerceIn(0f, 0.65f)
        val dbl = doublerMix.coerceIn(0f, 0.40f)
        val dry = 0.96f

        val gateOpenThresh = 0.012 + denoiseStrength * 0.016
        val gateCloseThresh = gateOpenThresh * 0.58
        val gateAtt = exp(-1.0 / (0.003 * sampleRate))
        val gateRel = exp(-1.0 / (0.160 * sampleRate))

        // Sensitive De-Esser to catch 'س' / 'ص' whistle cleanly
        val deEssThresh = 0.020
        val deEssAtt = exp(-1.0 / (0.0015 * sampleRate))
        val deEssRel = exp(-1.0 / (0.035 * sampleRate))

        val c1Thresh = 0.25; val c1Ratio = 4.0
        val c1Att = exp(-1.0 / (0.002 * sampleRate)); val c1Rel = exp(-1.0 / (0.050 * sampleRate))
        val c2Thresh = 0.13; val c2Ratio = 2.6; val c2Makeup = 2.05
        val c2Att = exp(-1.0 / (0.012 * sampleRate)); val c2Rel = exp(-1.0 / (0.140 * sampleRate))

        var sumSq = 0.0

        for (i in 0 until frames) {
            var x = workBuf[i].toDouble()

            x = hpfStage1.process(x)
            x = hpfStage2.process(x)

            if (denoiseStrength > 0.15f) {
                val absX = abs(x)
                gateEnv = if (absX > gateEnv) gateAtt * gateEnv + (1.0 - gateAtt) * absX
                else gateRel * gateEnv + (1.0 - gateRel) * absX
                if (gateOpen && gateEnv < gateCloseThresh) gateOpen = false
                else if (!gateOpen && gateEnv > gateOpenThresh) gateOpen = true
                val targetG = if (gateOpen) 1.0 else (1.0 - denoiseStrength * 0.96)
                val coeff = if (gateOpen) 0.985 else 0.996
                gateGain = coeff * gateGain + (1.0 - coeff) * targetG
                x *= gateGain
            }

            x = eqWarmth.process(x)
            x = eqMudCut.process(x)
            x = eqMidBody.process(x)
            x = eqPresence.process(x)
            x = eqSilkCut.process(x)

            // Strong De-Esser
            val sib = deEssBand.process(x)
            val absSib = abs(sib)
            deEssEnv = if (absSib > deEssEnv) deEssAtt * deEssEnv + (1.0 - deEssAtt) * absSib
            else deEssRel * deEssEnv + (1.0 - deEssRel) * absSib
            if (deEssEnv > deEssThresh) {
                x -= sib * ((deEssEnv - deEssThresh) / deEssEnv * 0.78)
            }

            val a1 = abs(x)
            comp1Env = if (a1 > comp1Env) c1Att * comp1Env + (1.0 - c1Att) * a1
            else c1Rel * comp1Env + (1.0 - c1Rel) * a1
            if (comp1Env > c1Thresh) {
                val over = 20.0 * log10(comp1Env / c1Thresh)
                x *= 10.0.pow((over / c1Ratio - over) / 20.0)
            }

            val a2 = abs(x)
            comp2Env = if (a2 > comp2Env) c2Att * comp2Env + (1.0 - c2Att) * a2
            else c2Rel * comp2Env + (1.0 - c2Rel) * a2
            val g2 = if (comp2Env > c2Thresh) {
                val over = 20.0 * log10(comp2Env / c2Thresh)
                10.0.pow((over / c2Ratio - over) / 20.0)
            } else 1.0
            val drySample = (x * g2 * c2Makeup).toFloat()

            dblBuf[dblIdx] = drySample
            dblPhase += 2.0 * PI * 0.65 / sampleRate
            if (dblPhase > 2.0 * PI) dblPhase -= 2.0 * PI
            val dOffL = (0.011 * sampleRate + sin(dblPhase) * 35.0).toInt().coerceIn(2, dblBuf.size - 1)
            val dOffR = (0.017 * sampleRate - sin(dblPhase) * 35.0).toInt().coerceIn(2, dblBuf.size - 1)
            val dblL = dblBuf[(dblIdx - dOffL + dblBuf.size) % dblBuf.size]
            val dblR = dblBuf[(dblIdx - dOffR + dblBuf.size) % dblBuf.size]
            dblIdx = (dblIdx + 1) % dblBuf.size

            val (rawRevL, rawRevR) = reverb.process(drySample, decay, damping, preDelayMs)
            val revL = revLowCutL.process(rawRevL.toDouble()).toFloat()
            val revR = revLowCutR.process(rawRevR.toDouble()).toFloat()

            val outL = softLimit(drySample * dry + dblL * dbl + revL * wet)
            val outR = softLimit(drySample * dry + dblR * dbl + revR * wet)

            sumSq += 0.5 * (outL * outL + outR * outR)
            stereoOut[i * 2] = (outL * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            stereoOut[i * 2 + 1] = (outR * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }

        return sqrt(sumSq / max(1, frames)).toFloat().coerceIn(0f, 1f)
    }

    private fun softLimit(x: Float): Float {
        val ceiling = 0.912f
        val ax = abs(x)
        if (ax <= 0.74f) return x
        val sign = if (x >= 0f) 1f else -1f
        val excess = ax - 0.74f
        return sign * (0.74f + (ceiling - 0.74f) * tanh(excess / (ceiling - 0.74f)))
    }
}
