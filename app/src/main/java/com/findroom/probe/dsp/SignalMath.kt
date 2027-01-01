package com.findroom.probe.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin DSP utilities for Phase 0 hardware probing (and later Phase 1/2 ranging & TDOA).
 * Zero Android dependencies so all math is JVM unit-testable.
 */
object SignalMath {
    const val SPEED_OF_SOUND_MPS = 344.5

    /** Next power of two >= n. */
    fun nextPow2(n: Int): Int {
        var size = 1
        while (size < n) size = size shl 1
        return size
    }

    /** In-place radix-2 Cooley-Tukey FFT. [inverse] = true divides by size. */
    fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        val n = re.size
        require(n > 0 && (n and (n - 1)) == 0) { "FFT size must be power of 2, got $n" }

        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        val sign = if (inverse) 1.0 else -1.0
        var half = 1
        while (half < n) {
            val step = half shl 1
            val angleStep = sign * 2.0 * PI / step
            val wStepRe = cos(angleStep)
            val wStepIm = sin(angleStep)
            var start = 0
            while (start < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until half) {
                    val a = start + k
                    val b = a + half
                    val xr = re[b] * wRe - im[b] * wIm
                    val xi = re[b] * wIm + im[b] * wRe
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    val nextRe = wRe * wStepRe - wIm * wStepIm
                    wIm = wRe * wStepIm + wIm * wStepRe
                    wRe = nextRe
                }
                start += step
            }
            half = step
        }

        if (inverse) {
            val inv = 1.0 / n
            for (i in 0 until n) {
                re[i] *= inv
                im[i] *= inv
            }
        }
    }

    /** Linear FM chirp with smooth sin^2 edge fade to prevent speaker clicks. */
    fun makeChirp(
        sampleRate: Int,
        durationSec: Double,
        startHz: Double,
        endHz: Double,
        amplitude: Double = 0.85,
        fadeSec: Double = 0.005,
    ): FloatArray {
        val n = (durationSec * sampleRate).roundToInt()
        val fade = max(1.0, fadeSec * sampleRate)
        val slope = (endHz - startHz) / durationSec
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            val edge = min(1.0, min(i / fade, (n - 1 - i) / fade))
            val env = sin(0.5 * PI * edge).let { it * it }
            val ph = 2.0 * PI * (startHz * t + 0.5 * slope * t * t)
            (amplitude * env * sin(ph)).toFloat()
        }
    }

    /**
     * Probe signal: 50 ms audible chirp (2-10 kHz, matching find-room web) +
     * 40 ms silence + 50 ms near-ultrasonic chirp (15-19 kHz).
     */
    fun makeDualBandProbe(sampleRate: Int): FloatArray {
        val audible = makeChirp(sampleRate, 0.06, 2000.0, 10000.0, amplitude = 0.85)
        val gap = (0.04 * sampleRate).roundToInt()
        val ultra = makeChirp(sampleRate, 0.06, 15000.0, min(19000.0, sampleRate * 0.44), amplitude = 0.85)
        val out = FloatArray(audible.size + gap + ultra.size)
        audible.copyInto(out, 0)
        ultra.copyInto(out, audible.size + gap)
        return out
    }

    data class StereoTdoaResult(
        /** Lag in samples: positive means ch1 arrives AFTER ch0 (sound hits ch0 first). */
        val lagSamples: Double,
        val lagMs: Double,
        /** Equivalent path-length difference in cm (lagSec * SPEED_OF_SOUND * 100). */
        val pathDiffCm: Double,
        /** Peak-to-RMS ratio (confidence) inside the valid lag search window. */
        val peakSharpness: Double,
        /** Normalized zero-lag correlation between ch0 and ch1. */
        val zeroLagCorr: Double,
        /** True if ch0 and ch1 are numerically near-identical (fake duplicated mono). */
        val likelyFakeMono: Boolean,
        val ch0RmsDb: Double,
        val ch1RmsDb: Double,
        val diffRmsDb: Double,
    )

    /**
     * Band-limited regularized GCC-PHAT between [ch0] and [ch1].
     *
     * Sign convention: if ch1[t] == ch0[t - d] (ch1 is delayed by d samples relative to ch0),
     * returned [StereoTdoaResult.lagSamples] is +d.
     *
     * [beta] controls whitening strength: 0.0 = plain cross-correlation, 1.0 = pure PHAT,
     * 0.75 = regularized PHAT (sharp peak without blowing up out-of-band noise).
     */
    fun stereoGccPhat(
        ch0: FloatArray,
        ch1: FloatArray,
        sampleRate: Int,
        minHz: Double = 1500.0,
        maxHz: Double = 10000.0,
        maxLagSamples: Int = (0.0012 * sampleRate).roundToInt(), // ~41 cm max baseline
        beta: Double = 0.75,
    ): StereoTdoaResult {
        val len = min(ch0.size, ch1.size)
        if (len < 64) {
            return StereoTdoaResult(0.0, 0.0, 0.0, 0.0, 1.0, true, -120.0, -120.0, -120.0)
        }

        // Remove DC offset and measure channel energies + exact difference
        var mean0 = 0.0
        var mean1 = 0.0
        for (i in 0 until len) {
            mean0 += ch0[i]
            mean1 += ch1[i]
        }
        mean0 /= len
        mean1 /= len

        var sum00 = 0.0
        var sum11 = 0.0
        var sum01 = 0.0
        var sumDiff = 0.0
        for (i in 0 until len) {
            val a = ch0[i] - mean0
            val b = ch1[i] - mean1
            sum00 += a * a
            sum11 += b * b
            sum01 += a * b
            val d = a - b
            sumDiff += d * d
        }
        val rms0 = sqrt(sum00 / len)
        val rms1 = sqrt(sum11 / len)
        val rmsDiff = sqrt(sumDiff / len)
        val zeroLagCorr = if (sum00 > 1e-18 && sum11 > 1e-18) sum01 / sqrt(sum00 * sum11) else 0.0
        val likelyFakeMono = rmsDiff < 1e-4 * max(rms0, rms1).coerceAtLeast(1e-9) ||
            (zeroLagCorr > 0.9995 && abs(rms0 - rms1) < 0.01 * max(rms0, rms1))

        val n = nextPow2(len * 2)
        val r0 = DoubleArray(n)
        val i0 = DoubleArray(n)
        val r1 = DoubleArray(n)
        val i1 = DoubleArray(n)
        for (i in 0 until len) {
            val w = 0.5 - 0.5 * cos(2.0 * PI * i / (len - 1)) // Hann window
            r0[i] = (ch0[i] - mean0) * w
            r1[i] = (ch1[i] - mean1) * w
        }
        fft(r0, i0, inverse = false)
        fft(r1, i1, inverse = false)

        val binHz = sampleRate.toDouble() / n
        val kMin = max(1, (minHz / binHz).roundToInt())
        val kMax = min(n / 2 - 1, (maxHz / binHz).roundToInt())

        // Compute cross-spectrum G = conj(X0) * X1 so lag +d corresponds to ch1 delayed by +d
        val gr = DoubleArray(n)
        val gi = DoubleArray(n)
        var maxMag = 0.0
        for (k in kMin..kMax) {
            val cr = r0[k] * r1[k] + i0[k] * i1[k]
            val ci = r0[k] * i1[k] - i0[k] * r1[k]
            val m = hypot(cr, ci)
            if (m > maxMag) maxMag = m
            gr[k] = cr
            gi[k] = ci
        }
        val eps = maxMag * 1e-3 + 1e-18
        for (k in kMin..kMax) {
            val m = hypot(gr[k], gi[k])
            val weight = 1.0 / (m.pow(beta) + eps)
            val wr = gr[k] * weight
            val wi = gi[k] * weight
            gr[k] = wr
            gi[k] = wi
            // Hermitian symmetry for real IFFT
            gr[n - k] = wr
            gi[n - k] = -wi
        }
        fft(gr, gi, inverse = true)

        val searchMax = min(maxLagSamples, n / 2 - 2)
        fun corrAt(lag: Int): Double = gr[if (lag >= 0) lag else n + lag]

        var bestLag = 0
        var bestVal = Double.NEGATIVE_INFINITY
        var energySum = 0.0
        var count = 0
        for (lag in -searchMax..searchMax) {
            val v = corrAt(lag)
            if (v > bestVal) {
                bestVal = v
                bestLag = lag
            }
            energySum += v * v
            count++
        }

        // 3-point parabolic sub-sample interpolation around peak
        val refinedLag = if (bestLag > -searchMax && bestLag < searchMax) {
            val yL = corrAt(bestLag - 1)
            val y0 = corrAt(bestLag)
            val yR = corrAt(bestLag + 1)
            val denom = (yL - 2.0 * y0 + yR)
            val delta = if (abs(denom) > 1e-18) 0.5 * (yL - yR) / denom else 0.0
            bestLag + delta.coerceIn(-0.5, 0.5)
        } else {
            bestLag.toDouble()
        }

        // Compute background RMS excluding ±3 samples around mainlobe
        var bgSum = 0.0
        var bgCount = 0
        for (lag in -searchMax..searchMax) {
            if (abs(lag - bestLag) <= 3) continue
            val v = corrAt(lag)
            bgSum += v * v
            bgCount++
        }
        val bgRms = if (bgCount > 0) sqrt(bgSum / bgCount) else sqrt(energySum / max(1, count))
        val sharpness = if (bgRms > 1e-18) bestVal / bgRms else 0.0

        val lagMs = refinedLag * 1000.0 / sampleRate
        val pathDiffCm = (refinedLag / sampleRate) * SPEED_OF_SOUND_MPS * 100.0

        return StereoTdoaResult(
            lagSamples = refinedLag,
            lagMs = lagMs,
            pathDiffCm = pathDiffCm,
            peakSharpness = sharpness,
            zeroLagCorr = zeroLagCorr,
            likelyFakeMono = likelyFakeMono,
            ch0RmsDb = toDb(rms0),
            ch1RmsDb = toDb(rms1),
            diffRmsDb = toDb(rmsDiff),
        )
    }

    /** Convert path difference (cm) and mic baseline (cm) to angle in degrees (-90..+90). */
    fun tdoaAngleDeg(pathDiffCm: Double, baselineCm: Double): Double {
        if (baselineCm <= 0.1) return 0.0
        val ratio = (pathDiffCm / baselineCm).coerceIn(-1.0, 1.0)
        return asin(ratio) * 180.0 / PI
    }

    data class BandEnergy(
        val low2to5kDb: Double,
        val mid5to10kDb: Double,
        val high10to15kDb: Double,
        val ultra15to19kDb: Double,
        val fullRmsDb: Double,
    )

    /** Measure average power per band (dBFS) to inspect microphone & speaker frequency roll-off. */
    fun measureBands(samples: FloatArray, sampleRate: Int): BandEnergy {
        val len = samples.size
        if (len < 64) return BandEnergy(-120.0, -120.0, -120.0, -120.0, -120.0)
        val n = nextPow2(len)
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        var sumSq = 0.0
        for (i in 0 until len) {
            val v = samples[i].toDouble()
            sumSq += v * v
            val w = 0.5 - 0.5 * cos(2.0 * PI * i / (len - 1))
            re[i] = v * w
        }
        fft(re, im, inverse = false)
        val binHz = sampleRate.toDouble() / n

        fun bandDb(fLow: Double, fHigh: Double): Double {
            val k0 = max(1, (fLow / binHz).roundToInt())
            val k1 = min(n / 2 - 1, (fHigh / binHz).roundToInt())
            if (k1 < k0) return -120.0
            var power = 0.0
            for (k in k0..k1) {
                val m2 = re[k] * re[k] + im[k] * im[k]
                power += m2
            }
            // Parseval normalization for Hann-windowed signal
            val rms = sqrt(2.0 * power / (len.toDouble() * len.toDouble() * 0.375))
            return toDb(rms)
        }

        return BandEnergy(
            low2to5kDb = bandDb(2000.0, 5000.0),
            mid5to10kDb = bandDb(5000.0, 10000.0),
            high10to15kDb = bandDb(10000.0, 15000.0),
            ultra15to19kDb = bandDb(15000.0, min(19000.0, sampleRate * 0.45)),
            fullRmsDb = toDb(sqrt(sumSq / len)),
        )
    }

    /** De-interleave stereo 16-bit PCM into normalized float channels [-1, 1]. */
    fun deinterleaveStereoPcm16(pcm: ShortArray, sampleCount: Int = pcm.size): Pair<FloatArray, FloatArray> {
        val frames = sampleCount / 2
        val ch0 = FloatArray(frames)
        val ch1 = FloatArray(frames)
        val scale = 1.0f / 32768.0f
        for (i in 0 until frames) {
            ch0[i] = pcm[i * 2] * scale
            ch1[i] = pcm[i * 2 + 1] * scale
        }
        return ch0 to ch1
    }

    fun toDb(linear: Double): Double = if (linear <= 1e-6) -120.0 else 20.0 * log10(linear)
}
