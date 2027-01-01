package com.findroom.probe.fusion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure-Kotlin controllers for end-to-end rendezvous (GPS -> 50 m auto acoustic beacon -> shared `sound-dir`):
 *  1. [AutoBeaconController]: triggers `sound-ask { mode: "beacon", auto: true }` when the selected web peer
 *     comes within 50 m (or within 15 m after subtracting combined GPS accuracy for indoor fixes), with 65 m
 *     re-arm hysteresis, 30 s busy retry, and session-long suppression after refusal or explicit stop.
 *  2. [CompassOffsetTracker]: continuously monitors the stability of `(trueNorthCompass - gyroForward)` over
 *     the last 5 seconds so magnetic disturbances suppress unreliable `sound-dir` broadcasts, and builds
 *     throttled `{ kind: "sound-dir", id, bearing, err, age }` payloads pointing from Peer toward App.
 */
class AutoBeaconController {
    companion object {
        const val AUTO_DIST_M = 50.0
        const val AUTO_INDOOR_MARGIN_M = 15.0
        const val MAX_ACC_CREDIT_M = 50.0
        const val REARM_DIST_M = 65.0
        /** Minimum separation beyond combined GPS accuracy before re-arming (blocks indoor drift re-triggers). */
        const val REARM_MIN_CLEARANCE_M = 25.0
        /** Do not auto-trigger or auto-rearm when either side has poor GPS accuracy (> 50 m, matching Web `POOR_ACC`). */
        const val MAX_AUTO_FIX_ACC_M = GeoRelate.POOR_ACC_M
        const val BUSY_RETRY_MS = 30_000L
        const val MAX_CONSECUTIVE_TIMEOUTS = 2
    }

    private val suppressedPeers = HashSet<String>()
    private val armedPeers = HashMap<String, Boolean>()
    private val busyUntilMs = HashMap<String, Long>()
    private val consecutiveTimeouts = HashMap<String, Int>()
    private val lastPeerAway = HashMap<String, Boolean>()

    fun reset() {
        suppressedPeers.clear()
        armedPeers.clear()
        busyUntilMs.clear()
        consecutiveTimeouts.clear()
        lastPeerAway.clear()
    }

    fun isSuppressed(peerId: String): Boolean = peerId in suppressedPeers

    fun onPeerAccepted(peerId: String) {
        consecutiveTimeouts[peerId] = 0
    }

    fun onPeerRefused(peerId: String) {
        suppressedPeers.add(peerId)
        armedPeers[peerId] = false
        consecutiveTimeouts[peerId] = 0
    }

    /**
     * `sound-end`, peer disconnect, or transient audio error (#28 §1, #30).
     * Treat like `busy` (retry after >= 30 s); if the peer actually clicked Stop, Web replies `refused` silently.
     */
    fun onPeerEnded(peerId: String, nowMs: Long) {
        busyUntilMs[peerId] = nowMs + BUSY_RETRY_MS
        if (peerId !in suppressedPeers) {
            armedPeers[peerId] = true
        }
    }

    /**
     * App itself went to background / screen off while seeking (#30), or user switched to another peer (#36):
     * re-arm immediately (no 30 s wait) so returning to this peer while still within 50 m resumes seamlessly.
     */
    fun onAppBackgrounded(peerId: String) {
        if (peerId !in suppressedPeers) {
            armedPeers[peerId] = true
            busyUntilMs.remove(peerId)
        }
    }

    /** User switched target away from [oldPeerId] (#36): not a refusal; re-arm for if user switches back. */
    fun onPeerSwitchedAway(oldPeerId: String) = onAppBackgrounded(oldPeerId)

    /**
     * Plan and record a user-initiated switch from an active/holding sound session to [nextPeerId] (#36).
     * Returns the `(oldPartnerId, oldAskId)` that must receive `sound-end` and stop audio/hold, or `null`
     * if no active session needs termination.
     */
    fun planPeerSwitch(
        activePhase: String,
        activePartnerId: String?,
        activeAskId: String?,
        nextPeerId: String,
        compassTracker: CompassOffsetTracker,
    ): Pair<String, String?>? {
        if (activePhase == "idle" || activePartnerId == null || activePartnerId == nextPeerId) return null
        onPeerSwitchedAway(activePartnerId)
        compassTracker.resetSendThrottle()
        return activePartnerId to activeAskId
    }

    fun onUserStopped(peerId: String) {
        suppressedPeers.add(peerId)
        armedPeers[peerId] = false
    }

    fun onPeerBusy(peerId: String, nowMs: Long) {
        busyUntilMs[peerId] = nowMs + BUSY_RETRY_MS
        if (peerId !in suppressedPeers) {
            armedPeers[peerId] = true
        }
    }

    /** 45 s unanswered ask (#28 §2): retry after 30 s once, pause after 2 consecutive timeouts. */
    fun onAskTimeout(peerId: String, nowMs: Long) {
        val count = (consecutiveTimeouts[peerId] ?: 0) + 1
        consecutiveTimeouts[peerId] = count
        if (count >= MAX_CONSECUTIVE_TIMEOUTS) {
            armedPeers[peerId] = false
        } else if (peerId !in suppressedPeers) {
            busyUntilMs[peerId] = nowMs + BUSY_RETRY_MS
            armedPeers[peerId] = true
        }
    }

    /** Track peer `away` transitions: returning from away clears timeout pause and re-arms. */
    fun onPeerAwayState(peerId: String, away: Boolean) {
        val prev = lastPeerAway.put(peerId, away)
        if (prev != null && prev != away && peerId !in suppressedPeers) {
            consecutiveTimeouts[peerId] = 0
            if (!away) {
                armedPeers[peerId] = true
            }
        }
    }

    fun onPeerSpeakerBlocked(peerId: String) {
        // Don't spam prompts; re-arms if distance leaves >65 m or user taps manually
        armedPeers[peerId] = false
    }

    fun onManualStart(peerId: String) {
        // Manual seek resets unanswered timeout count and consumes current arm until >65 m
        consecutiveTimeouts[peerId] = 0
        armedPeers[peerId] = false
    }

    /**
     * Evaluates whether the selected peer should automatically receive `sound-ask { auto: true }`.
     * Never triggers on `app: true` peers, while already seeking, while the peer's flash beacon
     * (`"called"` / `"self"`) is active, or while App itself is flashing / showing a call prompt (#40 C).
     */
    fun shouldAutoTrigger(
        peerId: String,
        peerOnline: Boolean,
        peerAway: Boolean,
        peerSoundOk: Boolean,
        peerIsApp: Boolean,
        seekIdle: Boolean,
        gpsMeters: Double?,
        selfAccM: Double?,
        peerAccM: Double?,
        nowMs: Long,
        eligiblePeerCount: Int = 1,
        userExplicitlySelected: Boolean = true,
        peerBeaconActive: Boolean = false,
        selfBusyWithFlash: Boolean = false,
    ): Boolean {
        val sAcc = (selfAccM ?: Double.POSITIVE_INFINITY).coerceAtLeast(0.0)
        val pAcc = (peerAccM ?: Double.POSITIVE_INFINITY).coerceAtLeast(0.0)
        val goodAcc = sAcc <= MAX_AUTO_FIX_ACC_M && pAcc <= MAX_AUTO_FIX_ACC_M
        val accSum = (if (sAcc.isFinite()) sAcc else 0.0) + (if (pAcc.isFinite()) pAcc else 0.0)
        if (goodAcc &&
            gpsMeters != null &&
            gpsMeters.isFinite() &&
            gpsMeters > REARM_DIST_M &&
            (gpsMeters - accSum) >= REARM_MIN_CLEARANCE_M &&
            peerId !in suppressedPeers
        ) {
            armedPeers[peerId] = true
            consecutiveTimeouts[peerId] = 0
        }
        if (!goodAcc) return false
        if (!seekIdle || !peerOnline || peerAway || !peerSoundOk || peerIsApp) return false
        if (peerBeaconActive || selfBusyWithFlash) return false
        if (eligiblePeerCount >= 2 && !userExplicitlySelected) return false
        if (peerId in suppressedPeers) return false
        if (armedPeers[peerId] == false) return false
        val waitUntil = busyUntilMs[peerId] ?: 0L
        if (nowMs < waitUntil) return false
        if (gpsMeters == null || !gpsMeters.isFinite()) return false

        val accCredit = min(accSum, MAX_ACC_CREDIT_M)
        val withinRange = gpsMeters <= AUTO_DIST_M || (gpsMeters - accCredit) <= AUTO_INDOOR_MARGIN_M
        if (!withinRange) return false

        armedPeers[peerId] = false
        return true
    }
}

class CompassOffsetTracker {
    companion object {
        const val STABILITY_WINDOW_MS = 5_000L
        const val SAMPLE_MIN_GAP_MS = 100L
        const val MAX_OFFSET_SPREAD_DEG = 15.0
        const val MIN_COMPASS_ACC = 2
        const val BASE_COMPASS_ERR_DEG = 15.0
        const val SEND_INTERVAL_MS = 2_000L
        const val SEND_DELTA_DEG = 5.0
        const val MAX_AGE_MS = 30_000L
    }

    private data class OffsetSample(
        val atMs: Long,
        val offsetDeg: Double, // norm360(trueNorthPhoneDeg - gyroForwardDeg)
        val accuracy: Int,
    )

    data class SoundDirPayload(
        val id: String,
        /** True-North bearing FROM Peer looking toward App (0..360°). */
        val bearingDeg: Double,
        /** Combined acoustic + compass uncertainty in degrees. */
        val errDeg: Int,
        /** Milliseconds elapsed since the last adopted acoustic cone. */
        val ageMs: Long,
    )

    private val samples = ArrayDeque<OffsetSample>()
    private var lastRecordedMs = 0L
    private var latestAcc = 0
    private var latestOffset = Double.NaN
    private var cachedSpreadDeg = 180.0

    private var lastSentAskId: String? = null
    private var lastSentMs = 0L
    private var lastSentBearing = Double.NaN

    @Synchronized
    fun reset() {
        samples.clear()
        lastRecordedMs = 0L
        latestAcc = 0
        latestOffset = Double.NaN
        cachedSpreadDeg = 180.0
        resetSendThrottle()
    }

    @Synchronized
    fun resetSendThrottle() {
        lastSentAskId = null
        lastSentMs = 0L
        lastSentBearing = Double.NaN
    }

    /** Record `(trueNorthPhoneDeg - gyroForwardDeg)` to track magnetometer stability against the gyro. */
    @Synchronized
    fun recordSample(
        nowMs: Long,
        magAzDeg: Double,
        declinationDeg: Double,
        gyroForwardDeg: Double,
        compassAcc: Int,
    ) {
        val trueNorthPhone = LocalGpsTracker.LocalOrigin.magneticToTrueNorth(magAzDeg, declinationDeg)
        val offset = OrientationHistory.norm360(trueNorthPhone - gyroForwardDeg)
        latestAcc = compassAcc
        latestOffset = offset

        if (samples.isEmpty() || nowMs - lastRecordedMs >= SAMPLE_MIN_GAP_MS) {
            samples.addLast(OffsetSample(nowMs, offset, compassAcc))
            lastRecordedMs = nowMs
        }
        while (samples.isNotEmpty() && nowMs - samples.first().atMs > STABILITY_WINDOW_MS) {
            samples.removeFirst()
        }
        cachedSpreadDeg = computeSpreadDeg()
    }

    /** Circular spread (deg) of `(compass - gyro)` over the last 5 seconds. */
    @Synchronized
    fun offsetSpreadDeg(): Double = cachedSpreadDeg

    @Synchronized
    fun latestCompassAcc(): Int = latestAcc

    /** True only when compass accuracy >= 2 AND `(compass - gyro)` varied by <= 15° over the recent 5 s. */
    @Synchronized
    fun isStable(): Boolean =
        samples.isNotEmpty() && latestOffset.isFinite() && latestAcc >= MIN_COMPASS_ACC && cachedSpreadDeg <= MAX_OFFSET_SPREAD_DEG

    /** Smoothed true-North heading of phone top edge using 100 Hz gyro anchored to recent compass offset. */
    @Synchronized
    fun phoneTrueNorthDeg(gyroForwardDeg: Double): Double? {
        if (!latestOffset.isFinite() || samples.isEmpty()) return null
        return OrientationHistory.norm360(gyroForwardDeg + circularMeanOffset())
    }

    /**
     * Build a throttled `sound-dir` payload for the Web peer if locked, compass is stable,
     * age <= 30 s, and (if holding silent) the App user has not walked yet.
     */
    @Synchronized
    fun buildSoundDirIfDue(
        nowMs: Long,
        askId: String?,
        locked: Boolean,
        estAzGyroDeg: Double,
        estErrorDeg: Int,
        lastConeAtMs: Long,
        inHold: Boolean,
        stepsSinceHold: Int,
    ): SoundDirPayload? {
        if (!locked || askId.isNullOrEmpty() || lastConeAtMs <= 0L) return null
        if (inHold && stepsSinceHold > 0) return null
        val ageMs = max(0L, nowMs - lastConeAtMs)
        if (ageMs > MAX_AGE_MS) return null
        if (!isStable()) return null

        val offsetMean = circularMeanOffset()
        val appToPeerNorth = OrientationHistory.norm360(estAzGyroDeg + offsetMean)
        // Bearing FROM peer looking toward App = opposite direction (+180°)
        val peerToAppNorth = OrientationHistory.norm360(appToPeerNorth + 180.0)
        val compassMargin = max(BASE_COMPASS_ERR_DEG, cachedSpreadDeg)
        val combinedErr = ceil(hypot(estErrorDeg.toDouble(), compassMargin)).toInt().coerceIn(15, 180)

        val sameSession = (lastSentAskId == askId)
        val dueByTime = !sameSession || (nowMs - lastSentMs >= SEND_INTERVAL_MS)
        val dueByAngle = sameSession && lastSentBearing.isFinite() &&
            abs(OrientationHistory.norm180(peerToAppNorth - lastSentBearing)) >= SEND_DELTA_DEG
        if (!dueByTime && !dueByAngle) return null

        lastSentAskId = askId
        lastSentMs = nowMs
        lastSentBearing = peerToAppNorth
        return SoundDirPayload(
            id = askId,
            bearingDeg = peerToAppNorth,
            errDeg = combinedErr,
            ageMs = ageMs,
        )
    }

    private fun computeSpreadDeg(): Double {
        if (samples.size <= 1) return 0.0
        var maxDiff = 0.0
        val list = samples.toList()
        for (i in list.indices) {
            for (j in i + 1 until list.size) {
                val d = abs(OrientationHistory.norm180(list[i].offsetDeg - list[j].offsetDeg))
                if (d > maxDiff) maxDiff = d
            }
        }
        return maxDiff
    }

    private fun circularMeanOffset(): Double {
        if (samples.isEmpty()) return latestOffset
        var sx = 0.0
        var sy = 0.0
        for (s in samples) {
            val r = s.offsetDeg * PI / 180.0
            sx += sin(r)
            sy += cos(r)
        }
        return OrientationHistory.norm360(atan2(sx, sy) * 180.0 / PI)
    }
}
