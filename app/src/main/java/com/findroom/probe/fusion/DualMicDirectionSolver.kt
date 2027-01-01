package com.findroom.probe.fusion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin 360° Bayesian direction solver fusing S24 FE dual-mic TDOA cones
 * with 100 Hz drift-free phone orientation + BeepBeep distance & Hot/Cold trend.
 *
 * Phase 1.5 upgrade:
 *  - Marginalizes over 5 elevation angles (-20°, -10°, 0°, +10°, +20°) so holding the phone
 *    at a natural tilted viewing angle (micZ = 0.5..0.85) fits accurately and locks fast!
 *  - Dynamic half-life (6 s when < 2.5 m, 11 s otherwise) so walking at close range tracks crisply.
 *  - Calibrated baseline = 18.0 cm from real S24 FE live data.
 */
class DualMicDirectionSolver(
    private val baselineCm: Double = 16.5,
) {
    companion object {
        const val STEP_DEG = 2
        const val BINS = 360 / STEP_DEG // 180 azimuth bins
        private val ELEV_DEGS = doubleArrayOf(-20.0, -10.0, 0.0, 10.0, 20.0)
        private val ELEV_PRIOR_LOG = doubleArrayOf(ln(0.10), ln(0.22), ln(0.36), ln(0.22), ln(0.10))
        private val ELEV_COS = DoubleArray(ELEV_DEGS.size) { i -> cos(ELEV_DEGS[i] * PI / 180.0) }
        private val ELEV_SIN = DoubleArray(ELEV_DEGS.size) { i -> sin(ELEV_DEGS[i] * PI / 180.0) }

        private const val NORMAL_HALF_LIFE_MS = 11_000.0
        private const val CLOSE_HALF_LIFE_MS = 6_000.0
        const val MAX_OBS = 128
        const val SINGLE_CHIRP_WEIGHT = 0.25
        const val SINGLE_CHIRP_SIGMA_CM = 2.1
        /** Keep 18..22 cm censored "at least" threshold separate from the 16.5 cm effective baseline (#45 A). */
        const val CENSOR_BOUND_CM = 18.0
        private const val LOCK_ERROR_DEG = 25
        private const val KEEP_ERROR_DEG = 35
        private const val MIN_LOCK_SPREAD_DEG = 30.0
        private const val DIRECTION_CLUSTER_DEG = 30.0
        private const val MAX_DIR_EVIDENCE = 3.0
        private const val ERROR_FLOOR_DEG = 8.0
        private const val WEAK_EXTREME_CM = 22.0
        private const val WEAK_SIGMOID_BASE = 0.3
        private const val WEAK_SIGMOID_SPAN = 0.7
        private const val WEAK_SIGMOID_CENTER = 0.45
        private const val WEAK_SIGMOID_SCALE = 0.12
        private const val MAX_ACCEPTED_CM = 30.5
        private const val SURE = 0.90
        private const val OUTLIER_PROB = 0.14

        private val SIN = DoubleArray(BINS) { i -> sin(i * STEP_DEG * PI / 180.0) }
        private val COS = DoubleArray(BINS) { i -> cos(i * STEP_DEG * PI / 180.0) }
    }

    data class ConeObservation(
        val atMs: Long,
        val pathDiffCm: Double,
        val micX: Double,
        val micY: Double,
        val micZ: Double,
        val chirpsAgree: Int,
        val sharpness: Double,
        val clear: Boolean,
        val highLowTiltDb: Double,
        val clipped: Boolean = false,
        val weight: Double = 1.0,
        val singleChirp: Boolean = false,
    )

    data class DistanceSample(
        val atMs: Long,
        val meters: Double,
        val blocked: Boolean,
        val aroundMeters: Double?,
    )

    enum class Trend { CLOSER, FARTHER, STEADY, UNKNOWN }

    data class Estimate(
        val heatmap: FloatArray,
        val azimuthDeg: Double,
        val errorDeg: Int,
        val rawErrorDeg: Int,
        val locked: Boolean,
        val bimodal: Boolean,
        val coneCount: Int,
        val axisSpreadDeg: Double,
        val meters: Double?,
        val blocked: Boolean,
        val aroundMeters: Double?,
        val trend: Trend,
        val trendDeltaM: Double,
    )

    private val cones = ArrayDeque<ConeObservation>()
    private val dists = ArrayDeque<DistanceSample>()
    private var locked = false

    @Synchronized
    fun reset() {
        cones.clear()
        dists.clear()
        locked = false
    }

    /** Clear directional cones for a fresh re-lock burst while keeping recent distance history. */
    @Synchronized
    fun resetCones() {
        cones.clear()
        locked = false
    }

    @Synchronized
    fun addCone(obs: ConeObservation): Boolean {
        if (abs(obs.pathDiffCm) > MAX_ACCEPTED_CM) return false
        if (obs.sharpness < 2.2) return false
        if (!obs.singleChirp && obs.chirpsAgree < 2) return false
        if (obs.weight <= 0.0) return false
        cones.addLast(obs)
        while (cones.size > MAX_OBS) cones.removeFirst()
        return true
    }

    @Synchronized
    fun addDistance(sample: DistanceSample) {
        dists.addLast(sample)
        while (dists.size > MAX_OBS) dists.removeFirst()
    }

    @Synchronized
    fun estimate(nowMs: Long): Estimate {
        while (cones.isNotEmpty() && nowMs - cones.first().atMs > 35_000L) cones.removeFirst()
        while (dists.isNotEmpty() && nowMs - dists.first().atMs > 18_000L) dists.removeFirst()

        val latestDist = dists.lastOrNull()
        val halfLifeMs = if ((latestDist?.meters ?: 5.0) < 2.5) CLOSE_HALF_LIFE_MS else NORMAL_HALF_LIFE_MS

        // 2D log-posterior over (elevation e, azimuth i)
        val elevCount = ELEV_DEGS.size
        val logGrid = DoubleArray(elevCount * BINS)
        for (e in 0 until elevCount) {
            val base = e * BINS
            val prior = ELEV_PRIOR_LOG[e]
            for (i in 0 until BINS) logGrid[base + i] = prior
        }

        val validCones = mutableListOf<ConeObservation>()
        val axisAngles = mutableListOf<Double>()
        val timeWeights = mutableListOf<Double>()

        for (c in cones) {
            val horiz = hypot(c.micX, c.micY)
            if (horiz < 0.25) continue
            validCones += c
            axisAngles += OrientationHistory.norm360(atan2(c.micX, c.micY) * 180.0 / PI)
            val ageMs = max(0L, nowMs - c.atMs).toDouble()
            timeWeights += c.weight * exp(-ln(2.0) * ageMs / halfLifeMs)
        }
        val usedCones = validCones.size
        val effectiveWeightSum = validCones.sumOf { it.weight }

        // Cap per-direction evidence density so lingering in one heading cannot overwhelm prior headings
        // or falsely inflate confidence. Uses full 0..180° heading separation so front != back.
        for (idx in 0 until usedCones) {
            val c = validCones[idx]
            val azI = axisAngles[idx]
            var dirDensity = 0.0
            for (j in 0 until usedCones) {
                val diff = abs(OrientationHistory.norm180(azI - axisAngles[j]))
                if (diff < DIRECTION_CLUSTER_DEG) {
                    dirDensity += timeWeights[j] * (1.0 - diff / DIRECTION_CLUSTER_DEG)
                }
            }
            val baseW = timeWeights[idx]
            val effWeight = if (dirDensity > MAX_DIR_EVIDENCE) baseW * (MAX_DIR_EVIDENCE / dirDensity) else baseW

            var sigma = when {
                c.singleChirp -> SINGLE_CHIRP_SIGMA_CM
                c.chirpsAgree >= 4 && c.sharpness >= 4.0 -> 1.7
                c.chirpsAgree >= 4 -> 2.1
                c.chirpsAgree >= 3 -> 2.6
                else -> 4.0
            }
            if (!c.clear) sigma += 2.0

            val inv2Var = -0.5 / (sigma * sigma)
            val normG = (1.0 - OUTLIER_PROB) / (sigma * sqrt(2.0 * PI))
            val outFloor = OUTLIER_PROB / (2.0 * baselineCm)

            val isWeakExtreme = c.clipped || abs(c.pathDiffCm) > WEAK_EXTREME_CM
            val extremeSign = if (c.pathDiffCm >= 0.0) 1.0 else -1.0
            val lowerBoundPos = !isWeakExtreme && c.pathDiffCm > CENSOR_BOUND_CM
            val upperBoundNeg = !isWeakExtreme && c.pathDiffCm < -CENSOR_BOUND_CM

            for (e in 0 until elevCount) {
                val base = e * BINS
                val cosPhi = ELEV_COS[e]
                val zTerm = baselineCm * ELEV_SIN[e] * c.micZ
                val hScale = baselineCm * cosPhi
                val mx = hScale * c.micX
                val my = hScale * c.micY
                for (i in 0 until BINS) {
                    val predCm = mx * SIN[i] + my * COS[i] + zTerm
                    val lik = if (isWeakExtreme) {
                        // > ±22 cm or boundary-clipped: weak front/back-hemisphere hint that cannot pull the lock off-axis
                        val u = predCm / baselineCm
                        val z = (u * extremeSign - WEAK_SIGMOID_CENTER) / WEAK_SIGMOID_SCALE
                        WEAK_SIGMOID_BASE + WEAK_SIGMOID_SPAN / (1.0 + exp(-z))
                    } else {
                        // 18..22 cm observations keep censored "at least" likelihood (CENSOR_BOUND_CM = 18, #45 A)
                        val err = when {
                            lowerBoundPos -> max(0.0, baselineCm - predCm)
                            upperBoundNeg -> max(0.0, predCm + baselineCm)
                            else -> c.pathDiffCm - predCm
                        }
                        normG * exp(inv2Var * err * err) + outFloor
                    }
                    logGrid[base + i] += effWeight * ln(lik)
                }
            }
        }

        // Marginalize out elevation -> 1D azimuth posterior
        var maxLog = Double.NEGATIVE_INFINITY
        for (v in logGrid) if (v > maxLog) maxLog = v

        val prob = DoubleArray(BINS)
        var total = 0.0
        var maxProb = 0.0
        if (usedCones == 0) {
            for (i in 0 until BINS) prob[i] = 1.0 / BINS
            total = 1.0
            maxProb = 1.0 / BINS
        } else {
            for (e in 0 until elevCount) {
                val base = e * BINS
                for (i in 0 until BINS) {
                    val p = exp(logGrid[base + i] - maxLog)
                    prob[i] += p
                }
            }
            for (i in 0 until BINS) {
                total += prob[i]
                if (prob[i] > maxProb) maxProb = prob[i]
            }
        }

        val heatmap = FloatArray(BINS) { i ->
            if (maxProb > 0.0) (prob[i] / maxProb).toFloat() else 0f
        }

        val (azimuth, rawErrDeg) = if (usedCones == 0) 0.0 to 180 else narrowestArc(prob, total)
        val displayErrDeg = if (usedCones == 0) {
            180
        } else {
            ceil(hypot(rawErrDeg.toDouble(), ERROR_FLOOR_DEG)).toInt().coerceIn(2, 180)
        }
        val spread = angularDiversity(axisAngles)
        // Require phone rotation (axisSpread >= 30°) and ~2 slots worth of evidence (weight >= 1.75)
        // so per-chirp 0.25-weight updates preserve the exact same lock rigor as whole-slot updates (#42 A).
        val effectiveConeCount = if (usedCones == 0) 0 else max(1, kotlin.math.round(effectiveWeightSum).toInt())
        val canLock = effectiveWeightSum >= 1.75 && spread >= MIN_LOCK_SPREAD_DEG
        locked = canLock && rawErrDeg <= if (locked) KEEP_ERROR_DEG else LOCK_ERROR_DEG
        val bimodal = !locked && usedCones > 0 && detectBimodal(prob, maxProb)

        val (trend, deltaM) = computeTrend(nowMs)

        return Estimate(
            heatmap = heatmap,
            azimuthDeg = azimuth,
            errorDeg = displayErrDeg,
            rawErrorDeg = rawErrDeg,
            locked = locked,
            bimodal = bimodal,
            coneCount = effectiveConeCount,
            axisSpreadDeg = spread,
            meters = latestDist?.meters,
            blocked = latestDist?.blocked ?: false,
            aroundMeters = latestDist?.aroundMeters,
            trend = trend,
            trendDeltaM = deltaM,
        )
    }

    private fun narrowestArc(prob: DoubleArray, total: Double): Pair<Double, Int> {
        var bestFrom = 0
        var bestWidth = BINS
        val target = SURE * total
        for (from in 0 until BINS) {
            var sum = 0.0
            for (width in 1 until bestWidth) {
                sum += prob[(from + width - 1) % BINS]
                if (sum >= target) {
                    bestFrom = from
                    bestWidth = width
                    break
                }
            }
        }
        var sx = 0.0
        var sy = 0.0
        for (k in 0 until bestWidth) {
            val idx = (bestFrom + k) % BINS
            sx += prob[idx] * SIN[idx]
            sy += prob[idx] * COS[idx]
        }
        val az = OrientationHistory.norm360(atan2(sx, sy) * 180.0 / PI)
        if (bestWidth >= BINS) return az to 180
        val edge1 = abs(OrientationHistory.norm180((bestFrom - 0.5) * STEP_DEG - az))
        val edge2 = abs(OrientationHistory.norm180((bestFrom + bestWidth - 0.5) * STEP_DEG - az))
        return az to ceil(max(edge1, edge2)).toInt().coerceIn(2, 180)
    }

    private fun detectBimodal(prob: DoubleArray, maxProb: Double): Boolean {
        if (maxProb <= 0.0) return false
        val peaks = mutableListOf<Int>()
        for (i in 0 until BINS) {
            val prev = prob[(i - 1 + BINS) % BINS]
            val cur = prob[i]
            val next = prob[(i + 1) % BINS]
            if (cur >= 0.45 * maxProb && cur >= prev && cur > next) {
                peaks += i * STEP_DEG
            }
        }
        for (a in peaks) {
            for (b in peaks) {
                if (abs(OrientationHistory.norm180((a - b).toDouble())) >= 36.0) return true
            }
        }
        return false
    }

    private fun angularDiversity(angles: List<Double>): Double {
        if (angles.size < 2) return 0.0
        var best = 0.0
        for (i in angles.indices) {
            for (j in i + 1 until angles.size) {
                val d = abs(OrientationHistory.norm180(angles[i] - angles[j]))
                val acute = if (d > 90.0) 180.0 - d else d
                if (acute > best) best = acute
            }
        }
        return best
    }

    private fun computeTrend(nowMs: Long): Pair<Trend, Double> {
        val recent = dists.filter { !it.blocked && nowMs - it.atMs <= 6000L }
        if (recent.size < 4) return Trend.UNKNOWN to 0.0
        val half = recent.size / 2
        val earlyMed = median(recent.subList(0, half).map { it.meters })
        val lateMed = median(recent.subList(half, recent.size).map { it.meters })
        val delta = lateMed - earlyMed
        val trend = when {
            delta <= -0.22 -> Trend.CLOSER
            delta >= 0.22 -> Trend.FARTHER
            else -> Trend.STEADY
        }
        return trend to delta
    }

    private fun median(v: List<Double>): Double {
        val s = v.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else 0.5 * (s[m - 1] + s[m])
    }
}
