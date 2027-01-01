package com.findroom.probe.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Native acoustic ranging + CIR-gated direct-path dual-mic TDOA engine.
 *
 * 100% waveform-compatible with find-room's `public/ranging.js` (2-10 kHz, 4x 50 ms chirps,
 * TRAIN_S = 0.47 s, CODE_BYTES = 13) so S24 FE interoperates directly with iPhone Safari,
 * while upgrading the receiver with:
 *  - Regularized PHAT-whitened complex matched filtering (sharper direct peak vs reflections)
 *  - Own-speaker peak detection without 45 ms pre-echo sidelobe false starts
 *  - Moving-friendly direct-peak tone verification (instead of fragile 45 ms echo tail correlation)
 *  - CIR-gated direct-path dual-mic TDOA at 96 kHz (gates out room echoes > 1.3 ms after direct path!)
 */
object RangingEngine {
    const val LOW_HZ = 2000.0
    const val HIGH_HZ = 10000.0
    const val SWEEP_S = 0.05
    const val COUNT = 4
    const val REST_S = 0.05
    const val JITTER_S = 0.04
    const val TRAIN_S = COUNT * SWEEP_S + (COUNT - 1) * (REST_S + JITTER_S) // 0.47 s
    const val CODE_BYTES = 1 + 2 * 2 * (COUNT - 1) // 13 bytes
    const val SPEED = 344.5
    const val SELF_M = 0.10 // S24 FE bottom speaker->Ch1 (~2 cm) + iPhone avg (~16-18 cm) / 2

    private const val MIN_RATIO = 5.0
    private const val DIRECT_RATIO = 2.6
    private const val DIRECT_SHARE = 0.12
    private const val LOOK_BACK_MS = 45.0
    private const val CLEAR_SHARE = 0.42
    private const val CLEAR_MS = 1.5
    private const val RISE_SHARE = 0.316
    private const val MAX_SPEED = 1.65
    private const val SPEED_STEP = 0.15
    private const val STILL_BONUS = 1.05
    private const val PHAT_BETA = 0.45 // Moderate whitening: sharpens direct peak while keeping SNR high

    enum class Band(
        val wireName: String,
        val lowHz: Double,
        val highHz: Double,
        val fadeS: Double,
        val label: String,
    ) {
        V1("v1", 2000.0, 10000.0, 0.005, "2–10 kHz"),
        ULTRA("ultra", 15000.0, 19000.0, 0.008, "15–19 kHz");

        companion object {
            fun fromWire(raw: String?): Band = if (raw == ULTRA.wireName) ULTRA else V1
        }
    }

    data class Tone(val at: Double, val rising: Boolean)

    // Matches PR #7 in public/ranging.js: always 2 rising + 2 falling chirps so velocity & distance decouple
    private val PATTERNS = intArrayOf(0b0011, 0b0101, 0b0110, 0b1001, 0b1010, 0b1100)

    /** Byte-for-byte port of `makeSignals(code)` in `public/ranging.js` (PR #7 balanced 2-up/2-down). */
    fun makeSignals(code: ByteArray): Pair<List<Tone>, List<Tone>> {
        require(code.size >= CODE_BYTES) { "Expected $CODE_BYTES code bytes, got ${code.size}" }
        val pattern = PATTERNS[(code[0].toInt() and 0xFF) % PATTERNS.size]
        fun build(flip: Boolean, offset: Int): List<Tone> {
            var at = 0.0
            return List(COUNT) { k ->
                if (k > 0) {
                    val i = offset + 2 * (k - 1)
                    val hi = code[i].toInt() and 0xFF
                    val lo = code[i + 1].toInt() and 0xFF
                    at += SWEEP_S + REST_S + (JITTER_S * (hi * 256 + lo)) / 65536.0
                }
                Tone(at, (((pattern shr k) and 1) != 0) != flip)
            }
        }
        return build(false, 1) to build(true, 1 + 2 * (COUNT - 1))
    }

    private fun phase(t: Double, rising: Boolean, band: Band = Band.V1): Double {
        val slope = (band.highHz - band.lowHz) / SWEEP_S
        return 2.0 * PI * if (rising) {
            band.lowHz * t + 0.5 * slope * t * t
        } else {
            band.highHz * t - 0.5 * slope * t * t
        }
    }

    /** Exact chirp train matching `makeTrain(rate, signal)` in `public/ranging.js` (5 ms fade for v1, 8 ms for ultra). */
    fun makeTrain(sampleRate: Int, signal: List<Tone>, band: Band = Band.V1): FloatArray {
        val n = (SWEEP_S * sampleRate).roundToInt()
        val fade = band.fadeS * sampleRate
        val out = FloatArray(ceil(TRAIN_S * sampleRate).toInt())
        for (tone in signal) {
            val start = (tone.at * sampleRate).roundToInt()
            for (i in 0 until n) {
                if (start + i >= out.size) break
                val edge = min(1.0, min(i / fade, (n - 1 - i) / fade))
                val env = sin(0.5 * PI * edge).let { it * it }
                out[start + i] = (0.95 * env * sin(phase(i.toDouble() / sampleRate, tone.rising, band))).toFloat()
            }
        }
        return out
    }

    fun distance(gapFirst: Double, gapSecond: Double): Double =
        (SPEED * (gapFirst - gapSecond)) / 2.0 + SELF_M

    fun pathAround(meters: Double, riseA: Double, riseB: Double): Double =
        meters + (SPEED * (riseA + riseB)) / 2.0 / 1000.0

    data class TrainMatch(
        val at: Double?, // sub-sample index in input slice (null if error)
        val error: String?, // null if ok, "" if unheard, "-broken" if tones disagree
        val snrDb: Int,
        val levelDb: Int,
        val speedMps: Double,
        val agree: Int,
        val clear: Boolean,
        val riseMs: Double,
        val leadMs: Double,
    )

    data class DirectTdoa(
        /** Lag in samples at sampleRate: >0 means Ch0 (top/back mic) hit first, <0 means Ch1 (bottom mic) hit first. */
        val lagSamples: Double,
        val lagMs: Double,
        val pathDiffCm: Double,
        /** Number of the 4 individual chirps agreeing within ±1.8 cm of consensus lag. */
        val chirpsAgree: Int,
        val sharpness: Double,
        val ch0DirectDb: Double,
        val ch1DirectDb: Double,
        /** High-band (6-10k) minus low-band (2-5k) direct level in dB (drops when torso shadows). */
        val highLowTiltDb: Double,
        /** True if the peak landed on the ±maxLag search boundary (not an interior local maximum). */
        val clipped: Boolean = false,
        /** Per-chirp path differences in cm using the new symmetric window (up to 4 chirps). */
        val chirpPathDiffsCm: DoubleArray = DoubleArray(0),
        /** Diagnostic A/B comparison: legacy asymmetric-window TDOA on the exact same recording slice. */
        val pathDiffOldCm: Double? = null,
        val chirpsAgreeOld: Int = 0,
        val sharpnessOld: Double = 0.0,
        /** 4-chirp averaged CIR envelopes from peakIdx -20 cm to +60 cm (1 cm step, 81 pts, jointly peak-normalized). */
        val ch0EnvCm: DoubleArray = DoubleArray(0),
        val ch1EnvCm: DoubleArray = DoubleArray(0),
    )

    data class StereoSlotResult(
        val gapSec: Double?,
        val error: String?,
        val own: TrainMatch,
        val other: TrainMatch?,
        val directTdoa: DirectTdoa?,
    )

    data class OneWaySlotResult(
        val other: TrainMatch,
        val directTdoa: DirectTdoa?,
    )

    /** Per-chirp direct-path stereo TDOA result for streaming low-latency updates (TALK #42 A). */
    data class SingleChirpTdoa(
        val chirpIndex: Int,
        val arrivalSample: Double,
        val lagSamples: Double,
        val pathDiffCm: Double,
        val sharpness: Double,
        val snrDb: Int,
        val clear: Boolean,
        val clipped: Boolean,
    )

    private data class ComplexCir(val re: FloatArray, val im: FloatArray, val env: FloatArray)

    /**
     * Streaming single-chirp CIR-gated direct-path stereo TDOA at native sample rate (96 kHz).
     * Searches `[searchFromSample, searchToSample]` for one 50 ms chirp (`rising`), locates its
     * earliest direct arrival, applies the exact symmetric `[-0.60 ms .. +0.65 ms]` gate on both
     * channels, and returns its path difference + single-chirp sharpness (`#42` A).
     */
    fun measureSingleChirpStereoTdoa(
        ch0Top: FloatArray,
        ch1Bottom: FloatArray,
        sampleRate: Int,
        chirpIndex: Int,
        rising: Boolean,
        band: Band,
        searchFromSample: Int,
        searchToSample: Int,
        maxBaselineCm: Double = 30.0,
    ): SingleChirpTdoa? {
        val len = min(ch0Top.size, ch1Bottom.size)
        val ms = sampleRate / 1000.0
        val chirpLen = (SWEEP_S * sampleRate).roundToInt()
        if (len <= chirpLen + (10.0 * ms).roundToInt()) return null

        val sFrom = searchFromSample.coerceIn(0, max(0, len - chirpLen - 1))
        val sTo = searchToSample.coerceIn(sFrom, max(sFrom, len - chirpLen - 1))
        if (sTo - sFrom < (4.0 * ms).roundToInt()) return null

        val seg0 = if (ch0Top.size == len) ch0Top else ch0Top.copyOf(len)
        val seg1 = if (ch1Bottom.size == len) ch1Bottom else ch1Bottom.copyOf(len)
        val cir0 = complexMatchedFilterOne(seg0, sampleRate, rising, phatBeta = PHAT_BETA, band = band)
        val cir1 = complexMatchedFilterOne(seg1, sampleRate, rising, phatBeta = PHAT_BETA, band = band)

        val validEnd = max(sTo + 1, len - chirpLen)
        val combEnv = FloatArray(validEnd) { i -> hypot(cir0.env[i].toDouble(), cir1.env[i].toDouble()).toFloat() }
        var top = sFrom
        for (i in sFrom..sTo) {
            if (combEnv[i] > combEnv[top]) top = i
        }
        val noise = background(combEnv, 0, validEnd)
        val snrDb = (20.0 * log10(combEnv[top] / noise)).roundToInt()
        if (combEnv[top] < MIN_RATIO * noise) return null

        // Single unstacked chirp: keep direct-peak look-back tight (8 ms, 4.0x noise / 28% top)
        // so Rayleigh pre-chirp noise bumps cannot falsely hijack the direct-path gate!
        val back = (8.0 * ms).roundToInt()
        val need = max(4.0 * noise, 0.28 * combEnv[top])
        var start = top
        for (i in max(sFrom + 1, top - back) until top) {
            if (combEnv[i] >= need && combEnv[i] >= combEnv[i - 1] && combEnv[i] > combEnv[i + 1]) {
                start = i
                break
            }
        }
        val arrivalSample = refinePeak(combEnv, start)

        val clearEnd = min(validEnd - 1, start + ceil(CLEAR_MS * ms).toInt())
        var arrivalMax = 0f
        for (i in start..clearEnd) if (combEnv[i] > arrivalMax) arrivalMax = combEnv[i]
        val clear = arrivalMax >= CLEAR_SHARE * combEnv[top]

        // Refine peakIdx on strongest channel within ±0.6 ms of earliest direct arrival
        val pFrom = max(0, start - (0.6 * ms).roundToInt())
        val pTo = min(len - 1, start + (0.6 * ms).roundToInt())
        var peakIdx = start
        var peakVal = -1.0
        for (i in pFrom..pTo) {
            val e = max(cir0.env[i], cir1.env[i]).toDouble()
            if (e > peakVal) {
                peakVal = e
                peakIdx = i
            }
        }
        if (peakVal <= 1e-9) return null

        val gPre = (0.60 * ms).roundToInt()
        val gPost = (0.65 * ms).roundToInt()
        val gStart = max(0, peakIdx - gPre)
        val gEnd = min(len - 1, peakIdx + gPost)
        if (gEnd - gStart < (0.4 * ms).roundToInt()) return null

        var e0 = 0.0
        var e1 = 0.0
        for (i in gStart..gEnd) {
            e0 += cir0.re[i] * cir0.re[i] + cir0.im[i] * cir0.im[i]
            e1 += cir1.re[i] * cir1.re[i] + cir1.im[i] * cir1.im[i]
        }
        val norm = sqrt(e0 * e1).coerceAtLeast(1e-18)

        val maxLag = ceil((maxBaselineCm / 100.0) / SPEED * sampleRate).toInt()
        val lagCount = 2 * maxLag + 1
        val corr = DoubleArray(lagCount)
        var bestIdx = maxLag
        var bestVal = Double.NEGATIVE_INFINITY
        for (li in 0 until lagCount) {
            val lag = li - maxLag
            val iFrom = max(gStart, gStart - lag)
            val iTo = min(gEnd, gEnd - lag)
            var reAcc = 0.0
            var imAcc = 0.0
            for (i in iFrom..iTo) {
                val j = i + lag
                reAcc += cir0.re[i] * cir1.re[j] + cir0.im[i] * cir1.im[j]
                imAcc += cir0.re[i] * cir1.im[j] - cir0.im[i] * cir1.re[j]
            }
            val v = hypot(reAcc, imAcc) / norm
            corr[li] = v
            if (v > bestVal) {
                bestVal = v
                bestIdx = li
            }
        }

        val clipped = (bestIdx == 0 || bestIdx == lagCount - 1)
        val refinedLag = refineLag(corr, bestIdx) - maxLag
        val bwKhz = (band.highHz - band.lowHz) / 1000.0
        val mainlobeHalfMs = max(0.22, 1.4 / bwKhz)
        val mainlobeHalf = max(6, (mainlobeHalfMs * ms).roundToInt())
        var bgSq = 0.0
        var bgN = 0
        for (li in 0 until lagCount) {
            if (abs(li - bestIdx) <= mainlobeHalf) continue
            bgSq += corr[li] * corr[li]
            bgN++
        }
        val bgRms = if (bgN > 0) sqrt(bgSq / bgN) else 1e-9
        val sharpness = if (bgRms > 1e-12) bestVal / bgRms else 0.0
        val pathDiffCm = (refinedLag / sampleRate) * SPEED * 100.0

        return SingleChirpTdoa(
            chirpIndex = chirpIndex,
            arrivalSample = arrivalSample,
            lagSamples = refinedLag,
            pathDiffCm = pathDiffCm,
            sharpness = sharpness,
            snrDb = snrDb,
            clear = clear,
            clipped = clipped,
        )
    }

    /**
     * Analyzes a listen-only (one-way beacon) stereo recording slice with NO own speaker burst.
     * Searches `[searchFromSample, searchToSample)` for the peer's chirp train on Ch0+Ch1, then runs
     * full-rate (96 kHz) CIR-gated direct-path dual-mic TDOA on the detected arrival.
     */
    fun analyzeOneWaySlot(
        ch0Top: FloatArray,
        ch1Bottom: FloatArray,
        sampleRate: Int,
        signal: List<Tone>,
        band: Band = Band.V1,
        searchFromSample: Int = 0,
        searchToSample: Int = Int.MAX_VALUE,
        maxBaselineCm: Double = 30.0,
    ): OneWaySlotResult {
        val len = min(ch0Top.size, ch1Bottom.size)
        val span = (TRAIN_S * sampleRate).roundToInt()
        if (len <= span + (0.08 * sampleRate).roundToInt()) {
            return OneWaySlotResult(TrainMatch(null, "-broken", 0, -120, 0.0, 0, false, 0.0, 0.0), null)
        }

        val decim = if (sampleRate >= 88200) 2 else 1
        val workRate = sampleRate / decim
        val workCh0 = if (decim == 2) decimate2(ch0Top, len) else ch0Top.copyOf(len)
        val workCh1 = if (decim == 2) decimate2(ch1Bottom, len) else ch1Bottom.copyOf(len)
        val workSpan = (TRAIN_S * workRate).roundToInt()

        val maxTo = max(0, workCh0.size - workSpan)
        val workFrom = (searchFromSample / decim).coerceIn(0, maxTo)
        val workTo = if (searchToSample == Int.MAX_VALUE) {
            maxTo
        } else {
            (searchToSample / decim).coerceIn(workFrom, maxTo)
        }
        if (workTo - workFrom < (0.06 * workRate).roundToInt()) {
            return OneWaySlotResult(TrainMatch(null, "-broken", 0, -120, 0.0, 0, false, 0.0, 0.0), null)
        }

        val env0 = envelopeMatchedFilter(workCh0, workRate, phatBeta = PHAT_BETA, band = band)
        val env1 = envelopeMatchedFilter(workCh1, workRate, phatBeta = PHAT_BETA, band = band)
        val combined = DualEnv(
            rising = FloatArray(workCh0.size) { i -> hypot(env0.rising[i].toDouble(), env1.rising[i].toDouble()).toFloat() },
            falling = FloatArray(workCh0.size) { i -> hypot(env0.falling[i].toDouble(), env1.falling[i].toDouble()).toFloat() },
        )

        val otherLocal = findPeerTrain(combined, workRate, signal, workFrom, workTo, band = band)
        val other = if (otherLocal.at != null) otherLocal.copy(at = otherLocal.at * decim) else otherLocal
        val otherAt = other.at
        if (other.error != null || otherAt == null) {
            return OneWaySlotResult(other, null)
        }

        val directTdoa = measureDirectStereoTdoa(
            ch0Top = ch0Top,
            ch1Bottom = ch1Bottom,
            sampleRate = sampleRate,
            signal = signal,
            burstStartSample = otherAt,
            speedMps = other.speedMps,
            maxBaselineCm = maxBaselineCm,
            band = band,
        )
        return OneWaySlotResult(other, directTdoa)
    }

    /**
     * Analyzes a stereo recording slice containing S24 FE's own train (`ownSignal`, played on right/bottom speaker)
     * and the peer's train (`otherSignal`).
     *
     * @param first `true` when own train precedes peer train (normal slots); `false` when peer train
     *              precedes own train (`mine = 1` responder's `hearFirst()` for slot 0 -> slot 1).
     */
    fun analyzeStereoSlot(
        ch0Top: FloatArray,
        ch1Bottom: FloatArray,
        sampleRate: Int,
        ownSignal: List<Tone>,
        otherSignal: List<Tone>,
        first: Boolean = true,
        mostSec: Double = Double.POSITIVE_INFINITY,
        maxBaselineCm: Double = 30.0,
        band: Band = Band.V1,
    ): StereoSlotResult {
        val len = min(ch0Top.size, ch1Bottom.size)
        val span = (TRAIN_S * sampleRate).roundToInt()
        if (len <= span + (0.15 * sampleRate).roundToInt()) {
            val bad = TrainMatch(null, "-broken", 0, -120, 0.0, 0, false, 0.0, 0.0)
            return StereoSlotResult(null, "own-broken", bad, null, null)
        }

        // For coarse train search (own + other), decimate 96k -> 48k if rate >= 88200 so FFT stays fast (~8-12 ms),
        // then run full-rate 96 kHz CIR-gated stereo TDOA tightly around the detected peer burst!
        val decim = if (sampleRate >= 88200) 2 else 1
        val workRate = sampleRate / decim
        val workCh1 = if (decim == 2) decimate2(ch1Bottom, len) else ch1Bottom.copyOf(len)
        val workCh0 = if (decim == 2) decimate2(ch0Top, len) else ch0Top.copyOf(len)
        val workSpan = (TRAIN_S * workRate).roundToInt()

        // Step 1: Detect own train on Ch1 (bottom mic, right next to bottom speaker)
        val ownLevels = envelopeMatchedFilter(workCh1, workRate, phatBeta = 0.0, band = band)
        val own = findOwnTrain(ownLevels, workRate, ownSignal, 0, workCh1.size - workSpan)
        if (own.error != null || own.at == null) {
            return StereoSlotResult(null, "own${own.error ?: ""}", own, null, null)
        }

        // Step 2: Detect peer train using dual-mic diversity envelope (Ch0 & Ch1 CIR envelopes)
        val fromOther: Int
        val toOther: Int
        val sliceStart: Int
        val sliceEnd: Int
        if (first) {
            fromOther = (own.at + workSpan + 0.10 * workRate).roundToInt().coerceAtMost(workCh1.size - workSpan)
            toOther = min(
                workCh1.size - workSpan,
                if (mostSec.isFinite()) (own.at + mostSec * workRate).roundToInt() else workCh1.size - workSpan,
            )
            sliceStart = max(0, fromOther - (0.06 * workRate).roundToInt())
            sliceEnd = min(workCh1.size, toOther + workSpan + (0.06 * workRate).roundToInt())
        } else {
            // Peer arrived BEFORE own burst (responder hearFirst: slot 0 -> slot 1).
            // Strictly exclude own speaker's loud burst from the slice so PHAT & noise floor stay clean!
            fromOther = 0
            toOther = (own.at - workSpan).roundToInt().coerceAtLeast(0)
            sliceStart = 0
            sliceEnd = min(workCh1.size, own.at.roundToInt())
        }
        if (toOther - fromOther < (0.08 * workRate).roundToInt() || sliceEnd - sliceStart <= workSpan) {
            val bad = TrainMatch(null, "-broken", 0, -120, 0.0, 0, false, 0.0, 0.0)
            return StereoSlotResult(null, "other-broken", own.copy(at = own.at * decim), bad, null)
        }

        val sub0 = workCh0.copyOfRange(sliceStart, sliceEnd)
        val sub1 = workCh1.copyOfRange(sliceStart, sliceEnd)
        val env0 = envelopeMatchedFilter(sub0, workRate, phatBeta = PHAT_BETA, band = band)
        val env1 = envelopeMatchedFilter(sub1, workRate, phatBeta = PHAT_BETA, band = band)
        val combined = DualEnv(
            rising = FloatArray(sub0.size) { i -> hypot(env0.rising[i].toDouble(), env1.rising[i].toDouble()).toFloat() },
            falling = FloatArray(sub0.size) { i -> hypot(env0.falling[i].toDouble(), env1.falling[i].toDouble()).toFloat() },
        )

        val localFrom = fromOther - sliceStart
        val localTo = toOther - sliceStart
        val otherLocal = findPeerTrain(combined, workRate, otherSignal, localFrom, localTo, band = band)
        val other = if (otherLocal.at != null) {
            otherLocal.copy(at = (otherLocal.at + sliceStart) * decim)
        } else {
            otherLocal
        }
        val ownFull = own.copy(at = own.at * decim)

        val otherAt = other.at
        val ownAt = ownFull.at
        if (other.error != null || otherAt == null || ownAt == null) {
            return StereoSlotResult(null, "other${other.error ?: ""}", ownFull, other, null)
        }

        // Step 3: Full-rate (96 kHz!) CIR-gated direct-path stereo TDOA across all 4 peer chirps
        val directTdoa = measureDirectStereoTdoa(
            ch0Top = ch0Top,
            ch1Bottom = ch1Bottom,
            sampleRate = sampleRate,
            signal = otherSignal,
            burstStartSample = otherAt,
            speedMps = other.speedMps,
            maxBaselineCm = maxBaselineCm,
            band = band,
        )

        // Use Ch1 (bottom mic) for both own & other arrival time consistency in BeepBeep gap
        val gapSec = abs(otherAt - ownAt) / sampleRate
        return StereoSlotResult(gapSec, null, ownFull, other, directTdoa)
    }

    /**
     * CIR-gated direct-path dual-mic TDOA at full native sample rate (96 kHz).
     *
     * For each of the 4 peer chirps:
     *  1) Runs complex matched filter on Ch0 (top) and Ch1 (bottom) in a tight window around the chirp.
     *  2) Gates ONLY the direct-arrival window [-0.7 ms .. +1.3 ms] around the earliest arrival,
     *     completely rejecting wall reflections arriving > 45 cm later!
     *  3) Computes complex cross-correlation between gated CIR_ch0 and CIR_ch1 over [-maxLag .. +maxLag].
     *  4) Checks per-chirp consensus and sums all 4 chirp correlation curves for sub-sample peak precision.
     */
    fun measureDirectStereoTdoa(
        ch0Top: FloatArray,
        ch1Bottom: FloatArray,
        sampleRate: Int,
        signal: List<Tone>,
        burstStartSample: Double,
        speedMps: Double = 0.0,
        maxBaselineCm: Double = 30.0,
        band: Band = Band.V1,
    ): DirectTdoa? {
        val ms = sampleRate / 1000.0
        val maxLag = ceil((maxBaselineCm / 100.0) / SPEED * sampleRate).toInt()
        val lagCount = 2 * maxLag + 1
        val totalCorr = DoubleArray(lagCount)
        val perChirpLags = mutableListOf<Double>()
        val oldTotalCorr = DoubleArray(lagCount)
        val oldPerChirpLags = mutableListOf<Double>()

        val envMinCm = -20
        val envMaxCm = 60
        val envLen = envMaxCm - envMinCm + 1 // 81 points (-20..+60 cm, 1 cm step)
        val ch0EnvAcc = DoubleArray(envLen)
        val ch1EnvAcc = DoubleArray(envLen)
        var envCount = 0

        val late = slips(signal, speedMps, band)
        val prePad = (8.0 * ms).roundToInt()
        val postPad = (20.0 * ms).roundToInt()
        val chirpLen = (SWEEP_S * sampleRate).roundToInt()
        val winLen = prePad + chirpLen + postPad

        var ch0SumSq = 0.0
        var ch1SumSq = 0.0
        var lowBandSum = 0.0
        var highBandSum = 0.0

        for (k in 0 until COUNT) {
            val tone = signal[k]
            val expectedStart = (burstStartSample + (tone.at + late[k]) * sampleRate).roundToInt()
            val s0 = expectedStart - prePad
            val s1 = s0 + winLen
            if (s0 < 0 || s1 > ch0Top.size || s1 > ch1Bottom.size) continue

            val seg0 = ch0Top.copyOfRange(s0, s1)
            val seg1 = ch1Bottom.copyOfRange(s0, s1)
            val cir0 = complexMatchedFilterOne(seg0, sampleRate, tone.rising, phatBeta = PHAT_BETA, band = band)
            val cir1 = complexMatchedFilterOne(seg1, sampleRate, tone.rising, phatBeta = PHAT_BETA, band = band)

            // Locate direct arrival peak tightly around burstStartSample (prePad ± 0.6 ms)
            // using the stronger of Ch0/Ch1 so we never jump onto a stronger late wall reflection
            // AND stay robust if one mic is partially shadowed.
            val searchFrom = max(0, prePad - (0.6 * ms).roundToInt())
            val searchTo = min(winLen - 1, prePad + (0.6 * ms).roundToInt())
            var peakIdx = prePad
            var peakVal = -1.0
            for (i in searchFrom..searchTo) {
                val e = max(cir0.env[i], cir1.env[i]).toDouble()
                if (e > peakVal) {
                    peakVal = e
                    peakIdx = i
                }
            }
            if (peakVal <= 1e-9) continue

            // Symmetric direct-path gate on BOTH channels: [-0.60 ms .. +0.65 ms] around peakIdx, zero outside.
            // Prevents Ch1 from sliding out to +1.53 ms (+52 cm) into hand/chest reflections while keeping
            // the earlier mic intact if peakIdx lands on the later mic.
            val gPre = (0.60 * ms).roundToInt()
            val gPost = (0.65 * ms).roundToInt()
            val gStart = max(0, peakIdx - gPre)
            val gEnd = min(winLen - 1, peakIdx + gPost)
            if (gEnd - gStart < (0.4 * ms).roundToInt()) continue

            // Accumulate 1 cm CIR envelope profile from peakIdx -20 cm to +60 cm
            val smpPerCm = (0.01 / SPEED) * sampleRate
            for (p in 0 until envLen) {
                val pos = peakIdx + (envMinCm + p) * smpPerCm
                val idx0 = pos.toInt()
                if (idx0 >= 0 && idx0 + 1 < winLen) {
                    val frac = pos - idx0
                    ch0EnvAcc[p] += cir0.env[idx0] * (1.0 - frac) + cir0.env[idx0 + 1] * frac
                    ch1EnvAcc[p] += cir1.env[idx0] * (1.0 - frac) + cir1.env[idx0 + 1] * frac
                }
            }
            envCount++

            // Measure direct-path energy on each mic + high/low spectral tilt around direct gate
            var e0 = 0.0
            var e1 = 0.0
            for (i in gStart..gEnd) {
                e0 += cir0.re[i] * cir0.re[i] + cir0.im[i] * cir0.im[i]
                e1 += cir1.re[i] * cir1.re[i] + cir1.im[i] * cir1.im[i]
            }
            val norm = sqrt(e0 * e1).coerceAtLeast(1e-18)
            ch0SumSq += e0 / (gEnd - gStart + 1)
            ch1SumSq += e1 / (gEnd - gStart + 1)

            // Band tilt on the raw chirp waveform segment [peakIdx .. peakIdx + chirpLen]
            val rawEnd = min(winLen, peakIdx + chirpLen)
            if (rawEnd - peakIdx >= chirpLen / 2) {
                val bands = SignalMath.measureBands(seg1.copyOfRange(peakIdx, rawEnd), sampleRate)
                lowBandSum += 10.0.pow(bands.low2to5kDb / 20.0)
                highBandSum += 10.0.pow(bands.mid5to10kDb / 20.0)
            }

            // Symmetric complex ENVELOPE cross-correlation: BOTH i and j = i + lag are restricted to [gStart..gEnd]
            // (equivalent to zeroing both cir0 and cir1 outside the direct-path window).
            val chirpCorr = DoubleArray(lagCount)
            var bestIdx = maxLag
            var bestC = Double.NEGATIVE_INFINITY
            for (li in 0 until lagCount) {
                val lag = li - maxLag
                val iFrom = max(gStart, gStart - lag)
                val iTo = min(gEnd, gEnd - lag)
                var reAcc = 0.0
                var imAcc = 0.0
                for (i in iFrom..iTo) {
                    val j = i + lag
                    // conj(cir0[i]) * cir1[j] = (r0 - j*i0)(r1 + j*i1)
                    reAcc += cir0.re[i] * cir1.re[j] + cir0.im[i] * cir1.im[j]
                    imAcc += cir0.re[i] * cir1.im[j] - cir0.im[i] * cir1.re[j]
                }
                val v = hypot(reAcc, imAcc) / norm
                chirpCorr[li] = v
                totalCorr[li] += v
                if (v > bestC) {
                    bestC = v
                    bestIdx = li
                }
            }
            perChirpLags += refineLag(chirpCorr, bestIdx) - maxLag

            // Diagnostic A/B comparison: legacy asymmetric window (cir0 gated [-0.45..+0.65 ms], cir1 ungated)
            val oldPre = (0.45 * ms).roundToInt()
            val oldPost = (0.65 * ms).roundToInt()
            val oldStart = max(maxLag, peakIdx - oldPre)
            val oldEnd = min(winLen - maxLag - 1, peakIdx + oldPost)
            if (oldEnd - oldStart >= (0.4 * ms).roundToInt()) {
                var oe0 = 0.0
                var oe1 = 0.0
                for (i in oldStart..oldEnd) {
                    oe0 += cir0.re[i] * cir0.re[i] + cir0.im[i] * cir0.im[i]
                    oe1 += cir1.re[i] * cir1.re[i] + cir1.im[i] * cir1.im[i]
                }
                val oldNorm = sqrt(oe0 * oe1).coerceAtLeast(1e-18)
                val oldChirpCorr = DoubleArray(lagCount)
                var oldBestIdx = maxLag
                var oldBestC = Double.NEGATIVE_INFINITY
                for (li in 0 until lagCount) {
                    val lag = li - maxLag
                    var reAcc = 0.0
                    var imAcc = 0.0
                    for (i in oldStart..oldEnd) {
                        val j = i + lag
                        reAcc += cir0.re[i] * cir1.re[j] + cir0.im[i] * cir1.im[j]
                        imAcc += cir0.re[i] * cir1.im[j] - cir0.im[i] * cir1.re[j]
                    }
                    val v = hypot(reAcc, imAcc) / oldNorm
                    oldChirpCorr[li] = v
                    oldTotalCorr[li] += v
                    if (v > oldBestC) {
                        oldBestC = v
                        oldBestIdx = li
                    }
                }
                oldPerChirpLags += refineLag(oldChirpCorr, oldBestIdx) - maxLag
            }
        }

        if (perChirpLags.isEmpty()) return null

        // Global peak across summed 4-chirp direct-path correlation
        var bestIdx = maxLag
        var bestVal = Double.NEGATIVE_INFINITY
        for (li in 0 until lagCount) {
            if (totalCorr[li] > bestVal) {
                bestVal = totalCorr[li]
                bestIdx = li
            }
        }
        val clipped = (bestIdx == 0 || bestIdx == lagCount - 1)
        val refinedLag = refineLag(totalCorr, bestIdx) - maxLag

        // Peak sharpness vs sidelobe RMS (scale mainlobe exclusion cleanly with chirp bandwidth)
        val bwKhz = (band.highHz - band.lowHz) / 1000.0
        val mainlobeHalfMs = max(0.22, 1.4 / bwKhz)
        val mainlobeHalf = max(6, (mainlobeHalfMs * ms).roundToInt())
        var bgSq = 0.0
        var bgN = 0
        for (li in 0 until lagCount) {
            if (abs(li - bestIdx) <= mainlobeHalf) continue
            bgSq += totalCorr[li] * totalCorr[li]
            bgN++
        }
        val bgRms = if (bgN > 0) sqrt(bgSq / bgN) else 1e-9
        val sharpness = if (bgRms > 1e-12) bestVal / bgRms else 0.0

        // Consensus count: how many individual chirps agree within ±1.8 cm
        val tolSamples = (0.018 / SPEED) * sampleRate
        val agree = perChirpLags.count { abs(it - refinedLag) <= tolSamples }
        val chirpPathDiffsCm = DoubleArray(perChirpLags.size) { k -> (perChirpLags[k] / sampleRate) * SPEED * 100.0 }

        // Legacy window summary for diagnostic A/B comparison
        var pathDiffOldCm: Double? = null
        var agreeOld = 0
        var sharpOld = 0.0
        if (oldPerChirpLags.isNotEmpty()) {
            var oldBestIdx = maxLag
            var oldBestVal = Double.NEGATIVE_INFINITY
            for (li in 0 until lagCount) {
                if (oldTotalCorr[li] > oldBestVal) {
                    oldBestVal = oldTotalCorr[li]
                    oldBestIdx = li
                }
            }
            val oldRefined = refineLag(oldTotalCorr, oldBestIdx) - maxLag
            var oldBgSq = 0.0
            var oldBgN = 0
            for (li in 0 until lagCount) {
                if (abs(li - oldBestIdx) <= mainlobeHalf) continue
                oldBgSq += oldTotalCorr[li] * oldTotalCorr[li]
                oldBgN++
            }
            val oldBgRms = if (oldBgN > 0) sqrt(oldBgSq / oldBgN) else 1e-9
            sharpOld = if (oldBgRms > 1e-12) oldBestVal / oldBgRms else 0.0
            agreeOld = oldPerChirpLags.count { abs(it - oldRefined) <= tolSamples }
            pathDiffOldCm = (oldRefined / sampleRate) * SPEED * 100.0
        }

        // Jointly peak-normalized 4-chirp averaged envelopes (-20..+60 cm)
        val ch0EnvCm = DoubleArray(envLen)
        val ch1EnvCm = DoubleArray(envLen)
        if (envCount > 0) {
            var jointPeak = 0.0
            for (p in 0 until envLen) {
                ch0EnvAcc[p] /= envCount
                ch1EnvAcc[p] /= envCount
                if (ch0EnvAcc[p] > jointPeak) jointPeak = ch0EnvAcc[p]
                if (ch1EnvAcc[p] > jointPeak) jointPeak = ch1EnvAcc[p]
            }
            if (jointPeak > 1e-12) {
                for (p in 0 until envLen) {
                    ch0EnvCm[p] = ch0EnvAcc[p] / jointPeak
                    ch1EnvCm[p] = ch1EnvAcc[p] / jointPeak
                }
            }
        }

        val lagMs = refinedLag * 1000.0 / sampleRate
        val pathDiffCm = (refinedLag / sampleRate) * SPEED * 100.0
        val ch0Db = SignalMath.toDb(sqrt(ch0SumSq / perChirpLags.size))
        val ch1Db = SignalMath.toDb(sqrt(ch1SumSq / perChirpLags.size))
        val tiltDb = if (lowBandSum > 1e-9 && highBandSum > 1e-9) {
            20.0 * log10(highBandSum / lowBandSum)
        } else {
            0.0
        }

        return DirectTdoa(
            lagSamples = refinedLag,
            lagMs = lagMs,
            pathDiffCm = pathDiffCm,
            chirpsAgree = agree,
            sharpness = sharpness,
            ch0DirectDb = ch0Db,
            ch1DirectDb = ch1Db,
            highLowTiltDb = tiltDb,
            clipped = clipped,
            chirpPathDiffsCm = chirpPathDiffsCm,
            pathDiffOldCm = pathDiffOldCm,
            chirpsAgreeOld = agreeOld,
            sharpnessOld = sharpOld,
            ch0EnvCm = ch0EnvCm,
            ch1EnvCm = ch1EnvCm,
        )
    }

    private fun refineLag(arr: DoubleArray, idx: Int): Double {
        if (idx <= 0 || idx >= arr.lastIndex) return idx.toDouble()
        val yL = arr[idx - 1]
        val y0 = arr[idx]
        val yR = arr[idx + 1]
        val denom = yL - 2.0 * y0 + yR
        val delta = if (abs(denom) > 1e-18) 0.5 * (yL - yR) / denom else 0.0
        return idx + delta.coerceIn(-0.5, 0.5)
    }

    private data class DualEnv(val rising: FloatArray, val falling: FloatArray)

    private fun slips(signal: List<Tone>, speed: Double, band: Band = Band.V1): DoubleArray {
        val middle = signal.sumOf { it.at } / COUNT
        val chirp = (((band.lowHz + band.highHz) / 2.0) * SWEEP_S) / (band.highHz - band.lowHz)
        return DoubleArray(COUNT) { k ->
            val t = signal[k]
            (speed / SPEED) * (t.at - middle + if (t.rising) chirp else -chirp)
        }
    }

    /** Fast, sidelobe-safe own-speaker detection (direct path is right at the main peak). */
    private fun findOwnTrain(levels: DualEnv, rate: Int, signal: List<Tone>, from: Int, to: Int): TrainMatch {
        val ms = rate / 1000.0
        if (to - from < (60 * ms).roundToInt()) {
            return TrainMatch(null, "-broken", 0, -120, 0.0, 0, false, 0.0, 0.0)
        }
        val offsets = IntArray(COUNT) { k -> (signal[k].at * rate).roundToInt() }
        val chans = Array(COUNT) { k -> if (signal[k].rising) levels.rising else levels.falling }
        val sum = FloatArray(to - from)
        var top = 0
        for (i in sum.indices) {
            val idx = from + i
            val p = getOrZero(chans[0], idx + offsets[0])
            val q = getOrZero(chans[1], idx + offsets[1])
            val r = getOrZero(chans[2], idx + offsets[2])
            val s = getOrZero(chans[3], idx + offsets[3])
            val v = (p + q + r + s - minOf(p, q, r, s) - maxOf(p, q, r, s)) / (COUNT - 2)
            sum[i] = v
            if (v > sum[top]) top = i
        }
        val noise = background(sum)
        val snrDb = (20.0 * log10(sum[top] / noise)).roundToInt()
        val levelDb = (20.0 * log10(max(1e-6, sum[top].toDouble()))).roundToInt()
        if (sum[top] < MIN_RATIO * noise) {
            return TrainMatch(null, "", snrDb, levelDb, 0.0, 0, false, 0.0, 0.0)
        }
        // Own speaker is ~2 cm from mic: only search ±2 ms around top for earliest peak >= 50% of top
        val winBack = max(1, top - (2.0 * ms).roundToInt())
        var start = top
        for (i in winBack until top) {
            if (sum[i] >= 0.5 * sum[top] && sum[i] >= sum[i - 1] && sum[i] > sum[i + 1]) {
                start = i
                break
            }
        }
        val refined = refinePeak(sum, start)
        return TrainMatch(
            at = from + refined,
            error = null,
            snrDb = snrDb,
            levelDb = levelDb,
            speedMps = 0.0,
            agree = COUNT,
            clear = true,
            riseMs = 0.0,
            leadMs = ((top - start) / ms),
        )
    }

    /** Peer train detection with velocity search + moving-friendly direct-peak consensus. */
    private fun findPeerTrain(
        levels: DualEnv,
        rate: Int,
        signal: List<Tone>,
        from: Int,
        to: Int,
        band: Band = Band.V1,
    ): TrainMatch {
        val ms = rate / 1000.0
        if (to - from < (60 * ms).roundToInt()) {
            return TrainMatch(null, "-broken", 0, -120, 0.0, 0, false, 0.0, 0.0)
        }

        data class StackRes(val speed: Double, val offsets: IntArray, val chans: Array<FloatArray>, val sum: FloatArray, val top: Int)

        fun stack(speed: Double): StackRes {
            val late = slips(signal, speed, band)
            val offsets = IntArray(COUNT) { k -> ((signal[k].at + late[k]) * rate).roundToInt() }
            val chans = Array(COUNT) { k -> if (signal[k].rising) levels.rising else levels.falling }
            val sum = FloatArray(to - from)
            var top = 0
            for (i in sum.indices) {
                val base = from + i
                val p = getOrZero(chans[0], base + offsets[0])
                val q = getOrZero(chans[1], base + offsets[1])
                val r = getOrZero(chans[2], base + offsets[2])
                val s = getOrZero(chans[3], base + offsets[3])
                val v = (p + q + r + s - minOf(p, q, r, s) - maxOf(p, q, r, s)) / (COUNT - 2)
                sum[i] = v
                if (v > sum[top]) top = i
            }
            return StackRes(speed, offsets, chans, sum, top)
        }

        var best = stack(0.0)
        val stillThreshold = best.sum[best.top] * STILL_BONUS
        var sp = SPEED_STEP
        while (sp <= MAX_SPEED + 0.01) {
            for (cand in arrayOf(stack(sp), stack(-sp))) {
                if (cand.sum[cand.top] > max(stillThreshold, best.sum[best.top].toDouble())) {
                    best = cand
                }
            }
            sp += SPEED_STEP
        }

        val sum = best.sum
        val top = best.top
        val back = (LOOK_BACK_MS * ms).roundToInt()
        val beforeStart = max(0, top - back - (20 * ms).roundToInt())
        val beforeEnd = max(beforeStart + 1, top - back)
        val noise = max(background(sum), background(sum, beforeStart, beforeEnd))
        val snrDb = (20.0 * log10(sum[top] / noise)).roundToInt()
        val levelDb = (20.0 * log10(max(1e-6, sum[top].toDouble()))).roundToInt()
        if (sum[top] < MIN_RATIO * noise) {
            return TrainMatch(null, "", snrDb, levelDb, best.speed, 0, false, 0.0, 0.0)
        }

        // Earliest peak above background and DIRECT_SHARE of top
        val need = max(DIRECT_RATIO * noise, DIRECT_SHARE * sum[top])
        var start = top
        for (i in max(1, top - back) until top) {
            if (sum[i] >= need && sum[i] >= sum[i - 1] && sum[i] > sum[i + 1]) {
                start = i
                break
            }
        }

        // Moving-friendly direct-peak consensus across the 4 tones (±0.5 ms around start)
        val tol = max(2, (0.5 * ms).roundToInt())
        var agree = 0
        for (k in 0 until COUNT) {
            val center = from + start + best.offsets[k]
            var localMax = 0f
            for (j in max(0, center - tol)..min(best.chans[k].lastIndex, center + tol)) {
                if (best.chans[k][j] > localMax) localMax = best.chans[k][j]
            }
            if (localMax >= 0.55 * need) agree++
        }

        val riseEnd = min(sum.lastIndex, top)
        var riseIdx = 0
        for (i in start..riseEnd) {
            if (sum[i] >= RISE_SHARE * sum[top]) {
                riseIdx = i - start
                break
            }
        }
        val clearEnd = min(sum.lastIndex, start + ceil(CLEAR_MS * ms).toInt())
        var arrivalMax = 0f
        for (i in start..clearEnd) if (sum[i] > arrivalMax) arrivalMax = sum[i]

        val refined = refinePeak(sum, start)
        val error = if (agree < 3) "-broken" else null
        return TrainMatch(
            at = if (error == null) from + refined else null,
            error = error,
            snrDb = snrDb,
            levelDb = levelDb,
            speedMps = (best.speed * 100.0).roundToInt() / 100.0,
            agree = agree,
            clear = arrivalMax >= CLEAR_SHARE * sum[top],
            riseMs = ((riseIdx / ms) * 100.0).roundToInt() / 100.0,
            leadMs = (((top - start) / ms) * 10.0).roundToInt() / 10.0,
        )
    }

    private fun refinePeak(arr: FloatArray, idx: Int): Double {
        if (idx <= 0 || idx >= arr.lastIndex) return idx.toDouble()
        val yL = arr[idx - 1].toDouble()
        val y0 = arr[idx].toDouble()
        val yR = arr[idx + 1].toDouble()
        val denom = yL - 2.0 * y0 + yR
        val delta = if (abs(denom) > 1e-18) 0.5 * (yL - yR) / denom else 0.0
        return idx + delta.coerceIn(-0.5, 0.5)
    }

    private fun envelopeMatchedFilter(
        samples: FloatArray,
        rate: Int,
        phatBeta: Double,
        band: Band = Band.V1,
    ): DualEnv {
        val rising = complexMatchedFilterOne(samples, rate, true, phatBeta, band).env
        val falling = complexMatchedFilterOne(samples, rate, false, phatBeta, band).env
        return DualEnv(rising, falling)
    }

    /**
     * Complex analytic matched filter (CIR) for a single chirp direction, with optional
     * band-limited regularized PHAT whitening (`phatBeta` in 0..0.8).
     */
    private fun complexMatchedFilterOne(
        samples: FloatArray,
        rate: Int,
        rising: Boolean,
        phatBeta: Double,
        band: Band = Band.V1,
    ): ComplexCir {
        val n = (SWEEP_S * rate).roundToInt()
        val size = SignalMath.nextPow2(samples.size + n)
        val re = DoubleArray(size)
        val im = DoubleArray(size)
        for (i in samples.indices) re[i] = samples[i].toDouble()
        SignalMath.fft(re, im, inverse = false)

        val pr = DoubleArray(size)
        val pi = DoubleArray(size)
        var totalW = 0.0
        for (i in 0 until n) {
            val w = sin(PI * (i + 0.5) / n).let { it * it }
            totalW += w
            val ph = phase(i.toDouble() / rate, rising, band)
            pr[i] = w * cos(ph)
            pi[i] = w * sin(ph)
        }
        SignalMath.fft(pr, pi, inverse = false)

        val binHz = rate.toDouble() / size
        val kMin = max(1, (band.lowHz / binHz).roundToInt())
        val kMax = min(size / 2 - 1, (band.highHz / binHz).roundToInt())

        val xr = DoubleArray(size)
        val xi = DoubleArray(size)
        var maxMag = 0.0
        for (k in kMin..kMax) {
            // X * conj(P)
            val r = re[k] * pr[k] + im[k] * pi[k]
            val j = im[k] * pr[k] - re[k] * pi[k]
            val m = hypot(r, j)
            if (m > maxMag) maxMag = m
            xr[k] = r
            xi[k] = j
        }
        if (phatBeta > 0.0 && maxMag > 1e-18) {
            val eps = maxMag * 0.02 + 1e-18
            // Preserve overall amplitude scale so SNR and level dB remain comparable
            val refScale = maxMag.pow(phatBeta)
            for (k in kMin..kMax) {
                val m = hypot(xr[k], xi[k])
                val w = refScale / (m.pow(phatBeta) + eps)
                xr[k] *= w
                xi[k] *= w
            }
        }
        SignalMath.fft(xr, xi, inverse = true)

        val scale = (totalW / 2.0).coerceAtLeast(1.0)
        val outRe = FloatArray(samples.size)
        val outIm = FloatArray(samples.size)
        val outEnv = FloatArray(samples.size)
        for (i in samples.indices) {
            val r = (xr[i] / scale).toFloat()
            val j = (xi[i] / scale).toFloat()
            outRe[i] = r
            outIm[i] = j
            outEnv[i] = hypot(r.toDouble(), j.toDouble()).toFloat()
        }
        return ComplexCir(outRe, outIm, outEnv)
    }

    /**
     * Zero-phase 15-tap Hann-windowed halfband FIR + 2x decimation (96 kHz -> 48 kHz).
     * Flat within ±0.02 dB across 2–10 kHz and within -1.3 dB up to 19 kHz while suppressing
     * aliased 29–33 kHz energy by 17–39 dB (only 5 non-zero symmetric tap weights!).
     */
    private fun decimate2(x: FloatArray, len: Int): FloatArray {
        val n = len / 2
        val last = len - 1
        fun s(idx: Int): Float = x[idx.coerceIn(0, last)]
        return FloatArray(n) { i ->
            val c = i * 2
            (0.49924076f * s(c) +
                0.30572999f * (s(c - 1) + s(c + 1)) -
                0.07324225f * (s(c - 3) + s(c + 3)) +
                0.01961996f * (s(c - 5) + s(c + 5)) -
                0.00172808f * (s(c - 7) + s(c + 7)))
        }
    }

    private fun getOrZero(a: FloatArray, idx: Int): Float = if (idx in a.indices) a[idx] else 0f

    private fun background(values: FloatArray, from: Int = 0, to: Int = values.size): Double {
        val len = max(1, to - from)
        val step = max(1, len / 4000)
        val picked = ArrayList<Double>(min(4000, len))
        var i = from
        while (i < to) {
            picked.add(values[i].toDouble())
            i += step
        }
        picked.sort()
        val mid = picked.size / 2
        val med = if (picked.size % 2 == 1) picked[mid] else 0.5 * (picked[mid - 1] + picked[mid])
        return med.coerceAtLeast(1e-12)
    }
}
