package com.sadacam

import kotlin.math.PI
import kotlin.math.sin

/**
 * Jon Dattorro (1997) Studio Plate/Hall Reverb.
 * Features pre-delay, 4-stage cascaded input all-pass diffusers (zero metallic ringing),
 * and a figure-8 modulated stereo tank with high-frequency damping.
 */
class DattorroReverb(private val sampleRate: Int = 44100) {

    private class DelayLine(size: Int) {
        private val buf = FloatArray(maxOf(4, size))
        private var idx = 0

        fun writeAndRead(input: Float): Float {
            val out = buf[idx]
            buf[idx] = input
            idx++
            if (idx >= buf.size) idx = 0
            return out
        }

        fun tap(offset: Int): Float {
            var pos = idx - offset
            while (pos < 0) pos += buf.size
            return buf[pos % buf.size]
        }

        fun reset() {
            buf.fill(0f)
            idx = 0
        }
    }

    private class AllPass(size: Int, private val gain: Float) {
        private val buf = FloatArray(maxOf(4, size))
        private var idx = 0

        fun process(input: Float): Float {
            val delayed = buf[idx]
            val vn = input - gain * delayed
            buf[idx] = vn
            idx++
            if (idx >= buf.size) idx = 0
            return delayed + gain * vn
        }

        fun reset() {
            buf.fill(0f)
            idx = 0
        }
    }

    private fun scale(samplesAt29761: Int): Int =
        maxOf(4, (samplesAt29761 * sampleRate / 29761.0).toInt())

    private val preDelay = DelayLine((sampleRate * 0.06).toInt())
    private val inDiff1 = AllPass(scale(142), 0.75f)
    private val inDiff2 = AllPass(scale(107), 0.75f)
    private val inDiff3 = AllPass(scale(379), 0.625f)
    private val inDiff4 = AllPass(scale(277), 0.625f)

    // Tank A (Left)
    private val tankDiffA1 = AllPass(scale(672), -0.70f)
    private val tankDelayA1 = DelayLine(scale(4453))
    private val tankDiffA2 = AllPass(scale(1800), 0.50f)
    private val tankDelayA2 = DelayLine(scale(3720))

    // Tank B (Right)
    private val tankDiffB1 = AllPass(scale(908), -0.70f)
    private val tankDelayB1 = DelayLine(scale(4217))
    private val tankDiffB2 = AllPass(scale(2656), 0.50f)
    private val tankDelayB2 = DelayLine(scale(3163))

    private var lpIn = 0f
    private var lpDampA = 0f
    private var lpDampB = 0f
    private var tankOutA = 0f
    private var tankOutB = 0f
    private var lfoPhase = 0.0

    fun reset() {
        preDelay.reset()
        inDiff1.reset(); inDiff2.reset(); inDiff3.reset(); inDiff4.reset()
        tankDiffA1.reset(); tankDelayA1.reset(); tankDiffA2.reset(); tankDelayA2.reset()
        tankDiffB1.reset(); tankDelayB1.reset(); tankDiffB2.reset(); tankDelayB2.reset()
        lpIn = 0f; lpDampA = 0f; lpDampB = 0f; tankOutA = 0f; tankOutB = 0f; lfoPhase = 0.0
    }

    fun process(input: Float, decay: Float, damping: Float, preDelayMs: Float): Pair<Float, Float> {
        val pdSamples = ((preDelayMs / 1000f) * sampleRate).toInt().coerceIn(4, (sampleRate * 0.055f).toInt())
        preDelay.writeAndRead(input)
        val pdOut = preDelay.tap(pdSamples)

        // Input bandwidth smoothing (~7.5 kHz)
        lpIn += 0.65f * (pdOut - lpIn)

        // 4 cascaded diffusers -> silky smooth cloud, zero ringing
        var x = inDiff1.process(lpIn)
        x = inDiff2.process(x)
        x = inDiff3.process(x)
        x = inDiff4.process(x)

        // Subtle LFO modulation to prevent metallic standing waves
        lfoPhase += 2.0 * PI * 0.85 / sampleRate
        if (lfoPhase > 2.0 * PI) lfoPhase -= 2.0 * PI
        val mod = sin(lfoPhase).toFloat()

        // Tank A
        val inA = x + decay * tankOutB
        var a = tankDiffA1.process(inA)
        a = tankDelayA1.writeAndRead(a)
        lpDampA += (1f - damping) * (a - lpDampA)
        a = lpDampA * decay
        a = tankDiffA2.process(a)
        tankOutA = tankDelayA2.writeAndRead(a)

        // Tank B
        val inB = x + decay * tankOutA
        var b = tankDiffB1.process(inB)
        b = tankDelayB1.writeAndRead(b)
        lpDampB += (1f - damping) * (b - lpDampB)
        b = lpDampB * decay
        b = tankDiffB2.process(b)
        tankOutB = tankDelayB2.writeAndRead(b)

        // Multi-tap stereo output (balanced & lush)
        val outL = 0.6f * (
            tankDelayB1.tap(scale(266) + (mod * 4).toInt()) +
            tankDelayB1.tap(scale(2974)) -
            tankDelayB2.tap(scale(1996)) +
            tankDelayA1.tap(scale(1990)) -
            tankDelayA2.tap(scale(187))
        )
        val outR = 0.6f * (
            tankDelayA1.tap(scale(353) - (mod * 4).toInt()) +
            tankDelayA1.tap(scale(3627)) -
            tankDelayA2.tap(scale(2673)) +
            tankDelayB1.tap(scale(2111)) -
            tankDelayB2.tap(scale(335))
        )

        return Pair(outL * 0.35f, outR * 0.35f)
    }
}
