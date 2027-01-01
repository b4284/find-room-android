package com.findroom.probe.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class SignalMathTest {
    private val rate = 48000

    /** Shift a signal by a fractional number of samples using windowed sinc interpolation. */
    private fun fractionalShift(x: FloatArray, shiftSamples: Double): FloatArray {
        val out = FloatArray(x.size)
        val halfWin = 12
        for (i in x.indices) {
            val src = i - shiftSamples
            val center = src.toInt()
            var acc = 0.0
            for (k in (center - halfWin)..(center + halfWin)) {
                if (k !in x.indices) continue
                val u = src - k
                val sinc = if (abs(u) < 1e-9) 1.0 else sin(PI * u) / (PI * u)
                val win = 0.5 + 0.5 * cos(PI * u / halfWin)
                acc += x[k] * sinc * win
            }
            out[i] = acc.toFloat()
        }
        return out
    }

    @Test
    fun `GCC-PHAT recovers integer and fractional inter-mic lag with sub-sample precision`() {
        val chirp = SignalMath.makeChirp(rate, 0.05, 2000.0, 10000.0)
        val bufLen = 8192
        val ch0 = FloatArray(bufLen)
        chirp.copyInto(ch0, 1500)

        // Simulate ch1 delayed by +21.35 samples (~15.3 cm baseline at 48 kHz) + noise
        val ch1 = fractionalShift(ch0, 21.35)
        val rng = Random(42)
        for (i in 0 until bufLen) {
            ch0[i] += (rng.nextDouble() - 0.5).toFloat() * 0.02f
            ch1[i] += (rng.nextDouble() - 0.5).toFloat() * 0.02f
        }

        val res = SignalMath.stereoGccPhat(ch0, ch1, rate)
        assertFalse("Should recognize true stereo", res.likelyFakeMono)
        assertEquals(21.35, res.lagSamples, 0.25)
        assertTrue("Expected sharp peak, got ${res.peakSharpness}", res.peakSharpness > 10.0)

        // Verify negative lag sign convention (ch0 arrives AFTER ch1)
        val rev = SignalMath.stereoGccPhat(ch1, ch0, rate)
        assertEquals(-21.35, rev.lagSamples, 0.25)
    }

    @Test
    fun `detects fake duplicated mono stream`() {
        val chirp = SignalMath.makeChirp(rate, 0.05, 2000.0, 10000.0)
        val ch0 = FloatArray(4096)
        chirp.copyInto(ch0, 500)
        val ch1 = ch0.copyOf()

        val res = SignalMath.stereoGccPhat(ch0, ch1, rate)
        assertTrue("Identical channels must be flagged as fake mono", res.likelyFakeMono)
        assertEquals(0.0, res.lagSamples, 0.05)
    }

    @Test
    fun `band energy separates audible and near-ultrasonic chirps`() {
        val audible = SignalMath.makeChirp(rate, 0.06, 2000.0, 5000.0)
        val b1 = SignalMath.measureBands(audible, rate)
        assertTrue("2-5k band should dominate: $b1", b1.low2to5kDb > b1.ultra15to19kDb + 30.0)

        val ultra = SignalMath.makeChirp(rate, 0.06, 15500.0, 18500.0)
        val b2 = SignalMath.measureBands(ultra, rate)
        assertTrue("15-19k band should dominate: $b2", b2.ultra15to19kDb > b2.low2to5kDb + 30.0)
    }
}
