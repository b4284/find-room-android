package com.findroom.probe.fusion

/**
 * Pure-Kotlin state machine governing "stop sounding once direction is locked, wake up when update is needed".
 *
 * Lifecycle:
 *  - While ACTIVE, requires solid lock confirmation ([minConesToLock] cones, error <= [maxErrorDegToLock],
 *    held for [confirmLockedTdoas] consecutive TDOA events; in SEEK mode also waits briefly for a distance
 *    reading up to [waitForDistGraceMs]) before silencing both phones.
 *  - While HOLDING (completely silent), keeps [heldEstimate] anchored in world coordinates (rotated smoothly
 *    by 100 Hz gyro on the UI), counts non-turning walking steps, and triggers wake-up once the user walks
 *    far enough for parallax/distance to change (or manually requests refresh).
 *  - In SEEK mode, periodically asks caller to send a silent `limit: 0` relay keepalive so Web's AudioContext
 *    stays warm without re-prompting iOS Safari gestures, up to [maxSilentHoldMs].
 */
class SoundLockController(
    private val minConesToLock: Int = 3,
    private val maxErrorDegToLock: Int = 22,
    private val confirmLockedTdoas: Int = 2,
    private val waitForDistGraceMs: Long = 2_200L,
    private val stepsToWakeClose: Int = 3,
    private val stepsToWakeNormal: Int = 4,
    private val keepAliveIntervalMs: Long = 10_000L,
    private val maxSilentHoldMs: Long = 90_000L,
) {
    enum class Role { NONE, SEEK, HELP, BEACON }

    enum class HoldTickAction { NONE, SEND_KEEPALIVE, END_IDLE_TIMEOUT }

    var role: Role = Role.NONE
        private set
    var holding: Boolean = false
        private set
    var heldEstimate: DualMicDirectionSolver.Estimate? = null
        private set
    var holdStartedMs: Long = 0L
        private set
    var stepsSinceHold: Int = 0
        private set

    private var consecutiveLocked: Int = 0
    private var lockedSinceMs: Long? = null
    private var lastKeepAliveMs: Long = 0L
    private var hasFreshDistance: Boolean = false

    fun startSession(role: Role) {
        this.role = role
        holding = false
        heldEstimate = null
        holdStartedMs = 0L
        stepsSinceHold = 0
        consecutiveLocked = 0
        lockedSinceMs = null
        lastKeepAliveMs = 0L
        hasFreshDistance = false
    }

    /** Transition from HOLDING back to ACTIVE for a re-lock burst, keeping [heldEstimate] for display continuity. */
    fun beginWakeBurst(newRole: Role = role) {
        role = newRole
        holding = false
        stepsSinceHold = 0
        consecutiveLocked = 0
        lockedSinceMs = null
        hasFreshDistance = false
    }

    fun reset() {
        startSession(Role.NONE)
    }

    /** Feed a new solver estimate produced after a TDOA event. Returns true if sound should stop now. */
    fun onTdoaEstimate(est: DualMicDirectionSolver.Estimate, nowMs: Long): Boolean {
        if (role == Role.NONE || holding) return false
        if (est.meters != null) hasFreshDistance = true

        val solidLock = est.locked && est.coneCount >= minConesToLock && est.rawErrorDeg <= maxErrorDegToLock
        if (!solidLock) {
            consecutiveLocked = 0
            lockedSinceMs = null
            return false
        }

        consecutiveLocked++
        if (lockedSinceMs == null) lockedSinceMs = nowMs
        return maybeEnterHold(est, nowMs)
    }

    /** Feed a fresh distance sample; can immediately complete lock-silence if we were only waiting for distance. */
    fun onDistanceEstimate(est: DualMicDirectionSolver.Estimate, nowMs: Long): Boolean {
        if (role == Role.NONE || holding) return false
        if (est.meters != null) hasFreshDistance = true
        return maybeEnterHold(est, nowMs)
    }

    private fun maybeEnterHold(est: DualMicDirectionSolver.Estimate, nowMs: Long): Boolean {
        val since = lockedSinceMs ?: return false
        if (consecutiveLocked < confirmLockedTdoas) return false
        val distReady = (role != Role.SEEK) || hasFreshDistance || (nowMs - since >= waitForDistGraceMs)
        if (!distReady) return false

        holding = true
        heldEstimate = est
        holdStartedMs = nowMs
        lastKeepAliveMs = nowMs
        stepsSinceHold = 0
        return true
    }

    /** Notify a non-turning walking step while holding. Returns true when an update burst should wake up. */
    fun onWalkStep(): Boolean {
        if (!holding) return false
        stepsSinceHold++
        return stepsSinceHold >= stepsNeededToWake()
    }

    fun stepsNeededToWake(): Int {
        val dist = heldEstimate?.meters ?: 5.0
        return if (dist < 3.5) stepsToWakeClose else stepsToWakeNormal
    }

    /** Periodic check during silent hold for SEEK/BEACON 10 s keepalive & max hold timeout. */
    fun onHoldTick(nowMs: Long): HoldTickAction {
        if (!holding || (role != Role.SEEK && role != Role.BEACON)) return HoldTickAction.NONE
        if (nowMs - holdStartedMs >= maxSilentHoldMs) return HoldTickAction.END_IDLE_TIMEOUT
        if (nowMs - lastKeepAliveMs >= keepAliveIntervalMs) {
            lastKeepAliveMs = nowMs
            return HoldTickAction.SEND_KEEPALIVE
        }
        return HoldTickAction.NONE
    }
}
