package com.findroom.probe.fusion

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin port of find-room Web's `public/geo.js` radar calculation & copy rules
 * so Web and Android App present identical GPS blur circles, range scaling, staleness,
 * and direction/distance wording across all endpoints in the room.
 */
object GeoRelate {
    const val FRESH_MS = 15_000L
    const val POOR_ACC_M = 50.0
    private const val WALK_M_PER_S = 80.0 / 60.0 // ~80 m/min walking drift after 15 s
    private val RANGE_STEPS = intArrayOf(1, 2, 5)
    private val COMPASS_WORDS = arrayOf("北", "東北", "東", "東南", "南", "西南", "西", "西北")
    private val RELATIVE_WORDS = arrayOf("正前方", "右前方", "右邊", "右後方", "正後方", "左後方", "左邊", "左前方")

    /** Distinct per-peer colors (dark-mode tuned counterpart of Web's 8-color palette). */
    val PEER_COLORS = intArrayOf(
        0xFFEA580C.toInt(), // Orange
        0xFF3B82F6.toInt(), // Blue
        0xFFA855F7.toInt(), // Purple
        0xFF14B8A6.toInt(), // Teal
        0xFFEC4899.toInt(), // Pink
        0xFFEAB308.toInt(), // Amber
        0xFF84CC16.toInt(), // Lime
        0xFF94A3B8.toInt(), // Slate
    )

    enum class Mode {
        ARROW,
        SECTOR,
        NEAR,
        RING,
    }

    data class Relation(
        val distM: Double,
        val radiusM: Double,
        val fresh: Boolean,
        val bearingDeg: Double,
        val mode: Mode,
        val spreadDeg: Double,
        val isSound: Boolean = false,
        val isOld: Boolean = false,
        val isRelative: Boolean = false,
    )

    fun driftMeters(ageMs: Long): Double =
        if (ageMs < FRESH_MS) 0.0 else (ageMs / 1000.0) * WALK_M_PER_S

    /**
     * Exact equivalent of Web `geo.relate(me, them, now)`.
     * - `NEAR`: combined accuracy + drift radius already covers `distM`
     * - `ARROW`: fresh fix & angular uncertainty within threshold (`<= 35°`, or `<= 12°` when `radius > 50 m`)
     * - `SECTOR`: rough direction wedge (`±spreadDeg`)
     */
    fun relate(
        self: LocalGpsTracker.LocalFix,
        peer: LocalGpsTracker.LocalFix,
        nowMs: Long,
    ): Relation {
        val myAge = max(0L, nowMs - self.fixTimeMs)
        val peerAge = max(0L, nowMs - peer.fixTimeMs)
        val fresh = myAge < FRESH_MS && peerAge < FRESH_MS
        val de = peer.eastM - self.eastM
        val dn = peer.northM - self.northM
        val dist = hypot(de, dn)
        val bearing = OrientationHistory.norm360(atan2(de, dn) * 180.0 / PI)
        val radius = self.accM.coerceAtLeast(0.0) + peer.accM.coerceAtLeast(0.0) + driftMeters(myAge) + driftMeters(peerAge)
        if (radius >= dist || dist <= 1e-6) {
            return Relation(
                distM = dist,
                radiusM = radius,
                fresh = fresh,
                bearingDeg = bearing,
                mode = Mode.NEAR,
                spreadDeg = 180.0,
            )
        }
        val spread = asin(min(1.0, radius / dist)) * 180.0 / PI
        val limit = if (radius > POOR_ACC_M) 12.0 else 35.0
        val mode = if (fresh && spread <= limit) Mode.ARROW else Mode.SECTOR
        return Relation(
            distM = dist,
            radiusM = radius,
            fresh = fresh,
            bearingDeg = bearing,
            mode = mode,
            spreadDeg = spread,
        )
    }

    /** Radar outer range in meters (`[1, 2, 5] * 10^p`), matching Web `niceRange` + hysteresis. */
    fun niceRange(meters: Double, least: Double = 20.0): Double {
        val target = max(least, if (meters.isFinite()) meters else least)
        var p = 1.0
        while (p <= 100_000.0) {
            for (s in RANGE_STEPS) {
                val cand = s * p
                if (cand >= target) return cand
            }
            p *= 10.0
        }
        return 100_000.0
    }

    /**
     * Compute radar outer range in meters:
     * - Scales primarily by actual peer distance (`1.25 * distM`), only expanding for tight blur circles
     *   (`<= 40 m`) so coarse indoor fixes (`±100 m`) or stale walking drift NEVER blow the dial out to
     *   500 m / 1 km when two people are actually close.
     * - When no peer is focused yet, scales to the nearest peer (distant peers stay clamped on the outer rim).
     */
    fun chooseRadarRange(
        allRelations: List<Relation>,
        focusRel: Relation?,
        lastRange: Double,
        acousticClose: Boolean,
    ): Double {
        fun extent(r: Relation): Double {
            val base = 1.25 * r.distM
            val modestBlur = if (r.mode == Mode.NEAR && r.radiusM <= 40.0) r.distM + r.radiusM else 0.0
            return max(base, modestBlur)
        }

        val wanted = when {
            focusRel != null -> extent(focusRel)
            allRelations.isNotEmpty() -> allRelations.minOf { extent(it) }
            else -> 0.0
        }
        val minRange = if (acousticClose) 5.0 else 20.0
        if (lastRange <= 50.0 && lastRange >= minRange && wanted <= lastRange && wanted > lastRange * 0.35) {
            return lastRange
        }
        return niceRange(wanted, minRange)
    }

    fun formatMeters(m: Double): String {
        if (!m.isFinite() || m < 0.0) return "—"
        return when {
            m < 100.0 -> "${max(1, m.roundToInt())} 公尺"
            m < 995.0 -> "${((m / 10.0).roundToInt() * 10)} 公尺"
            m < 9950.0 -> String.format("%.1f 公里", m / 1000.0)
            else -> "${(m / 1000.0).roundToInt()} 公里"
        }
    }

    fun formatScaleLabel(m: Double): String = when {
        m >= 1000.0 -> if (m % 1000.0 == 0.0) "${(m / 1000.0).toInt()} 公里" else String.format("%.1f 公里", m / 1000.0)
        m < 10.0 && m % 1.0 != 0.0 -> String.format("%.1f 公尺", m)
        else -> "${m.toInt()} 公尺"
    }

    /** Compact distance badge for radar dots and corner HUD (e.g. "18m", "200m", "1.2km", "<30m"). */
    fun formatCompactDistance(r: Relation): String {
        if (r.mode == Mode.NEAR) return "<${formatCompactMeters(r.distM + r.radiusM)}"
        return formatCompactMeters(r.distM)
    }

    fun formatCompactMeters(m: Double): String {
        if (!m.isFinite() || m < 0.0) return "—"
        return when {
            m < 100.0 -> "${max(1, m.roundToInt())}m"
            m < 995.0 -> "${((m / 10.0).roundToInt() * 10)}m"
            m < 9950.0 -> String.format("%.1fkm", m / 1000.0)
            else -> "${(m / 1000.0).roundToInt()}km"
        }
    }

    fun describeDistance(r: Relation): String {
        if (r.mode == Mode.NEAR) return "${formatMeters(r.distM + r.radiusM)}內"
        if (r.mode == Mode.ARROW || r.mode == Mode.RING || r.isSound) return "約 ${formatMeters(r.distM)}"
        val from = formatMeters(max(0.0, r.distM - r.radiusM))
        val to = formatMeters(r.distM + r.radiusM)
        if (from == to) return "約 $to"
        val unit = if (to.length >= 2) to.takeLast(2) else ""
        val trimmedFrom = if (unit.isNotEmpty() && from.endsWith(unit) && from.length > 3) from.dropLast(3) else from
        return "$trimmedFrom–$to"
    }

    /** `headingDeg == null` falls back to cardinal 東南西北, matching Web `describeDirection`. */
    fun describeDirection(r: Relation, headingDeg: Double?): String {
        if (r.mode == Mode.RING) return "方向還不知道"
        if (r.mode == Mode.NEAR) return if (r.radiusM > POOR_ACC_M) "方向不確定" else "就在附近"
        val effHeading = if (r.isRelative) 0.0 else headingDeg
        val words = if (effHeading == null) COMPASS_WORDS else RELATIVE_WORDS
        val idx = (OrientationHistory.norm360(r.bearingDeg - (effHeading ?: 0.0)) / 45.0).roundToInt() % 8
        val word = words[idx]
        return when {
            r.mode == Mode.ARROW -> if (effHeading == null) "${word}方" else word
            else -> "大約${if (effHeading == null) "${word}方" else word}"
        }
    }

    fun relativeWord(relDeg: Double): String {
        val idx = (OrientationHistory.norm360(relDeg) / 45.0).roundToInt() % 8
        return RELATIVE_WORDS[idx]
    }

    fun describeAge(ageMs: Long): String {
        val s = max(0L, floor(ageMs / 1000.0).toLong())
        return when {
            s < 5L -> "剛剛更新"
            s < 60L -> "${s} 秒前更新"
            else -> "${s / 60L} 分鐘前更新"
        }
    }

    fun describeElapsedShort(ageMs: Long): String {
        val s = max(0L, ageMs / 1000L)
        return when {
            s < 2L -> "剛剛"
            s < 60L -> "${s} 秒前"
            else -> "${s / 60L} 分鐘前"
        }
    }
}
