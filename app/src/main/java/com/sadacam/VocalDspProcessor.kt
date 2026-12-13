package com.sadacam

import kotlin.math.*

/**
 * Real-time studio vocal chain tuned for mobile microphones:
 * HPF (110 Hz) -> LPF (9.5 kHz hiss cut) -> Hysteresis Noise Gate (-32 dBFS)
 * -> 3-Band Vocal EQ -> De-Esser -> Compressor -> Stereo Hall Reverb -> Limiter (-1 dBFS)
 */
class VocalDspProcessor(private val sampleRate: Int = 44100) {

    @Volatile
    var mode: AudioMode = AudioMode.NASHEED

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

        fun setLowPass(sr: Int, freq: Double, q: Double = 0.7071) {
            val w0 = 2.0 * PI * freq / sr
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = ((1.0 - cosW) / 2.0) / a0
            b1 = (1.0 - cosW) / a0
            b2 = ((1.0 - cosW) / 2.0) / a0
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

    private val hpf110 = Biquad()
    private val lpfHiss = Biquad()
    private val eqWarmth = Biquad()
    private val eqPresence = Biquad()
    private val eqAirTame = Biquad()
    private val deEssBand = Biquad()
    private val reverbLowCutL = Biquad()
    private val reverbLowCutR = Biquad()

    private var gateEnv = 0.0
    private var gateGain = 0.03
    private var gateOpen = false
    private var deEssEnv = 0.0
    private var compEnv = 0.0

    private val preDelayBuf = FloatArray((sampleRate * 0.06).toInt())
    private var preDelayIdx = 0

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
        hpf110.setHighPass(sampleRate, 110.0, 0.7071)
        lpfHiss.setLowPass(sampleRate, 9500.0, 0.7071)
        eqWarmth.setPeaking(sampleRate, 260.0, 0.9, 2.0)
        eqPresence.setPeaking(sampleRate, 2800.0, 1.2, 2.2)
        eqAirTame.setPeaking(sampleRate, 7000.0, 1.0, -2.5)
        deEssBand.setBandPass(sampleRate, 6800.0, 1.4)
        reverbLowCutL.setHighPass(sampleRate, 220.0, 0.7071)
        reverbLowCutR.setHighPass(sampleRate, 220.0, 0.7071)
    }

    fun reset() {
        hpf110.reset()
        lpfHiss.reset()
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
        gateGain = 0.03
        gateOpen = false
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

        val isNasheed = (currentMode == AudioMode.NASHEED)
        val reverbFeedback = if (isNasheed) 0.85f else 0.78f
        val reverbDamp = if (isNasheed) 0.38f else 0.45f
        val wetMix = if (isNasheed) 0.24f else 0.16f
        val dryMix = 0.92f
        val preDelaySamples = ((if (isNasheed) 0.030 else 0.020) * sampleRate).toInt()
            .coerceIn(1, preDelayBuf.size - 1)

        // Hysteresis Noise Gate tuned for mobile mics (-31 dBFS open / -36 dBFS close)
        val gateOpenThresh = 0.028
        val gateCloseThresh = 0.016
        val gateAtt = exp(-1.0 / (0.003 * sampleRate))
        val gateRel = exp(-1.0 / (0.140 * sampleRate))

        // De-Esser
        val deEssThresh = 0.042
        val deEssAtt = exp(-1.0 / (0.002 * sampleRate))
        val deEssRel = exp(-1.0 / (0.040 * sampleRate))

        // Compressor
        val compThresh = 0.155
        val compRatio = 3.0
        val compMakeup = 1.45
        val compAtt = exp(-1.0 / (0.008 * sampleRate))
        val compRel = exp(-1.0 / (0.110 * sampleRate))

        var sumSq = 0.0

        for (i in 0 until frames) {
            var x = monoIn[i] / 32768.0

            // 1. High-Pass (110 Hz) + High-Frequency Hiss Cut (9.5 kHz)
            x = hpf110.process(x)
            x = lpfHiss.process(x)

            // 2. Hysteresis Noise Gate (silences room noise between phrases)
            val absX = abs(x)
            gateEnv = if (absX > gateEnv) gateAtt * gateEnv + (1.0 - gateAtt) * absX
            else gateRel * gateEnv + (1.0 - gateRel) * absX

            if (gateOpen && gateEnv < gateCloseThresh) gateOpen = false
            else if (!gateOpen && gateEnv > gateOpenThresh) gateOpen = true

            val targetGate = if (gateOpen) 1.0 else 0.03
            val smoothCoeff = if (gateOpen) 0.985 else 0.997
            gateGain = smoothCoeff * gateGain + (1.0 - smoothCoeff) * targetGate
            x *= gateGain

            // 3. Studio Vocal EQ
            x = eqWarmth.process(x)
            x = eqPresence.process(x)
            x = eqAirTame.process(x)

            // 4. De-Esser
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

            revL = reverbLowCutL.process(revL.toDouble()).toFloat()
            revR = reverbLowCutR.process(revR.toDouble()).toFloat()

            val outL = softLimit(dry * dryMix + revL * wetMix)
            val outR = softLimit(dry * dryMix + revR * wetMix)

            sumSq += 0.5 * (outL * outL + outR * outR)

            stereoOut[i * 2] = (outL * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            stereoOut[i * 2 + 1] = (outR * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }

        return sqrt(sumSq / max(1, frames)).toFloat().coerceIn(0f, 1f)
    }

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
