package com.sadacam

import kotlin.math.*

/**
 * Real-time studio vocal chain:
 * HPF (100 Hz) -> Noise Gate -> 3-Band Vocal EQ -> De-Esser (5.5-10 kHz)
 * -> Compressor (3.5:1) -> Stereo Hall Reverb (Low-cut 200 Hz + Pre-delay) -> Limiter (-1 dBFS)
 */
class VocalDspProcessor(private val sampleRate: Int = 44100) {

    @Volatile
    var mode: AudioMode = AudioMode.NASHEED

    // --- Biquad Filter ---
    private class Biquad {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var z1 = 0.0
        private var z2 = 0.0

        fun reset() {
            z1 = 0.0
            z2 = 0.0
        }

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

    // --- Comb & AllPass for Stereo Hall Reverb ---
    private class CombFilter(size: Int) {
        private val buf = FloatArray(size)
        private var idx = 0
        private var filterStore = 0f

        fun process(input: Float, feedback: Float, damp: Float): Float {
            val output = buf[idx]
            filterStore = output * (1f - damp) + filterStore * damp
            buf[idx] = input + filterStore * feedback
            idx++
            if (idx >= buf.size) idx = 0
            return output
        }

        fun reset() {
            buf.fill(0f)
            filterStore = 0f
            idx = 0
        }
    }

    private class AllPassFilter(size: Int) {
        private val buf = FloatArray(size)
        private var idx = 0

        fun process(input: Float): Float {
            val buffered = buf[idx]
            val output = -input + buffered
            buf[idx] = input + buffered * 0.5f
            idx++
            if (idx >= buf.size) idx = 0
            return output
        }

        fun reset() {
            buf.fill(0f)
            idx = 0
        }
    }

    // Filters
    private val hpf100 = Biquad()
    private val eqWarmth = Biquad()
    private val eqPresence = Biquad()
    private val eqAirTame = Biquad()
    private val deEssBand = Biquad()
    private val reverbLowCutL = Biquad()
    private val reverbLowCutR = Biquad()

    // Dynamics state
    private var gateEnv = 0.0
    private var gateGain = 1.0
    private var deEssEnv = 0.0
    private var compEnv = 0.0

    // Pre-delay buffer (up to 60ms)
    private val preDelayBuf = FloatArray((sampleRate * 0.06).toInt())
    private var preDelayIdx = 0

    // Stereo Reverb network (Freeverb-inspired tuned lengths for 44.1kHz)
    private val combL = arrayOf(
        CombFilter((1116 * sampleRate / 44100.0).toInt()),
        CombFilter((1188 * sampleRate / 44100.0).toInt()),
        CombFilter((1277 * sampleRate / 44100.0).toInt()),
        CombFilter((1356 * sampleRate / 44100.0).toInt())
    )
    private val combR = arrayOf(
        CombFilter((1139 * sampleRate / 44100.0).toInt()),
        CombFilter((1211 * sampleRate / 44100.0).toInt()),
        CombFilter((1300 * sampleRate / 44100.0).toInt()),
        CombFilter((1379 * sampleRate / 44100.0).toInt())
    )
    private val allPassL = arrayOf(
        AllPassFilter((556 * sampleRate / 44100.0).toInt()),
        AllPassFilter((441 * sampleRate / 44100.0).toInt())
    )
    private val allPassR = arrayOf(
        AllPassFilter((579 * sampleRate / 44100.0).toInt()),
        AllPassFilter((464 * sampleRate / 44100.0).toInt())
    )

    init {
        hpf100.setHighPass(sampleRate, 100.0, 0.7071)
        eqWarmth.setPeaking(sampleRate, 280.0, 0.9, 2.5)
        eqPresence.setPeaking(sampleRate, 2800.0, 1.2, 3.0)
        eqAirTame.setPeaking(sampleRate, 7500.0, 1.0, -2.0)
        deEssBand.setBandPass(sampleRate, 7000.0, 1.4)
        reverbLowCutL.setHighPass(sampleRate, 200.0, 0.7071)
        reverbLowCutR.setHighPass(sampleRate, 200.0, 0.7071)
    }

    fun reset() {
        hpf100.reset()
        eqWarmth.reset()
        eqPresence.reset()
        eqAirTame.reset()
        deEssBand.reset()
        reverbLowCutL.reset()
        reverbLowCutR.reset()
        preDelayBuf.fill(0f)
        preDelayIdx = 0
        combL.forEach { it.reset() }
        combR.forEach { it.reset() }
        allPassL.forEach { it.reset() }
        allPassR.forEach { it.reset() }
        gateEnv = 0.0
        gateGain = 1.0
        deEssEnv = 0.0
        compEnv = 0.0
    }

    /**
     * Processes mono 16-bit PCM input [monoIn] (count = [frames]) and writes
     * interleaved stereo 16-bit PCM into [stereoOut] (size >= frames * 2).
     * Returns peak RMS level (0f..1f) for UI meter.
     */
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

        val isNasheed = (currentMode == AudioMode.NASHEED)
        val reverbFeedback = if (isNasheed) 0.855f else 0.79f
        val reverbDamp = if (isNasheed) 0.36f else 0.42f
        val wetMix = if (isNasheed) 0.24f else 0.16f
        val dryMix = 0.92f
        val preDelaySamples = ((if (isNasheed) 0.032 else 0.022) * sampleRate).toInt()
            .coerceIn(1, preDelayBuf.size - 1)

        // Gate constants
        val gateThresh = 0.0040 // ~ -48 dBFS
        val gateAtt = exp(-1.0 / (0.004 * sampleRate))
        val gateRel = exp(-1.0 / (0.180 * sampleRate))

        // De-Esser constants
        val deEssThresh = 0.045
        val deEssAtt = exp(-1.0 / (0.002 * sampleRate))
        val deEssRel = exp(-1.0 / (0.040 * sampleRate))

        // Compressor constants
        val compThresh = 0.125 // ~ -18 dBFS
        val compRatio = 3.5
        val compMakeup = 1.75 // ~ +4.8 dB
        val compAtt = exp(-1.0 / (0.008 * sampleRate))
        val compRel = exp(-1.0 / (0.110 * sampleRate))

        var sumSq = 0.0

        for (i in 0 until frames) {
            var x = monoIn[i] / 32768.0

            // 1. High-Pass Filter (100 Hz)
            x = hpf100.process(x)

            // 2. Smooth Noise Gate
            val absX = abs(x)
            gateEnv = if (absX > gateEnv) gateAtt * gateEnv + (1.0 - gateAtt) * absX
            else gateRel * gateEnv + (1.0 - gateRel) * absX
            val targetGate = if (gateEnv < gateThresh) 0.08 else 1.0
            gateGain = 0.995 * gateGain + 0.005 * targetGate
            x *= gateGain

            // 3. Studio Vocal EQ
            x = eqWarmth.process(x)
            x = eqPresence.process(x)
            x = eqAirTame.process(x)

            // 4. De-Esser (attenuate harsh sibilance)
            val sibilant = deEssBand.process(x)
            val absSib = abs(sibilant)
            deEssEnv = if (absSib > deEssEnv) deEssAtt * deEssEnv + (1.0 - deEssAtt) * absSib
            else deEssRel * deEssEnv + (1.0 - deEssRel) * absSib
            if (deEssEnv > deEssThresh) {
                val excess = (deEssEnv - deEssThresh) / deEssEnv
                x -= sibilant * (excess * 0.65)
            }

            // 5. Compressor
            val absC = abs(x)
            compEnv = if (absC > compEnv) compAtt * compEnv + (1.0 - compAtt) * absC
            else compRel * compEnv + (1.0 - compRel) * absC
            val compGain = if (compEnv > compThresh) {
                val overDb = 20.0 * log10(compEnv / compThresh)
                val reducedDb = overDb / compRatio
                10.0.pow((reducedDb - overDb) / 20.0)
            } else 1.0
            val dry = (x * compGain * compMakeup).toFloat()

            // 6. Pre-delay + Stereo Hall Reverb
            val readIdx = (preDelayIdx - preDelaySamples + preDelayBuf.size) % preDelayBuf.size
            val revIn = preDelayBuf[readIdx] * 0.25f
            preDelayBuf[preDelayIdx] = dry
            preDelayIdx = (preDelayIdx + 1) % preDelayBuf.size

            var revL = 0f
            var revR = 0f
            for (c in 0 until 4) {
                revL += combL[c].process(revIn, reverbFeedback, reverbDamp)
                revR += combR[c].process(revIn, reverbFeedback, reverbDamp)
            }
            for (a in 0 until 2) {
                revL = allPassL[a].process(revL)
                revR = allPassR[a].process(revR)
            }

            // Low-cut reverb at 200 Hz to keep voice clean
            revL = reverbLowCutL.process(revL.toDouble()).toFloat()
            revR = reverbLowCutR.process(revR.toDouble()).toFloat()

            // Mix dry (center) + stereo reverb
            val outL = softLimit(dry * dryMix + revL * wetMix)
            val outR = softLimit(dry * dryMix + revR * wetMix)

            sumSq += 0.5 * (outL * outL + outR * outR)

            stereoOut[i * 2] = (outL * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            stereoOut[i * 2 + 1] = (outR * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }

        return sqrt(sumSq / max(1, frames)).toFloat().coerceIn(0f, 1f)
    }

    // Soft-knee Brickwall Limiter capped around -1.0 dBFS (0.891)
    private fun softLimit(x: Float): Float {
        val ceiling = 0.891f
        val ax = abs(x)
        if (ax <= 0.75f) return x
        val sign = if (x >= 0f) 1f else -1f
        val excess = ax - 0.75f
        val compressed = 0.75f + (ceiling - 0.75f) * tanh(excess / (ceiling - 0.75f))
        return sign * compressed
    }
}
