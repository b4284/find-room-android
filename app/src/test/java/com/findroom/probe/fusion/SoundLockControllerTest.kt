package com.findroom.probe.fusion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SoundLockControllerTest {
    private fun fakeEstimate(
        az: Double = 90.0,
        err: Int = 14,
        rawErr: Int = err,
        locked: Boolean = true,
        cones: Int = 3,
        meters: Double? = 4.2,
    ) = DualMicDirectionSolver.Estimate(
        heatmap = FloatArray(DualMicDirectionSolver.BINS),
        azimuthDeg = az,
        errorDeg = err,
        rawErrorDeg = rawErr,
        locked = locked,
        bimodal = false,
        coneCount = cones,
        axisSpreadDeg = 50.0,
        meters = meters,
        blocked = false,
        aroundMeters = null,
        trend = DualMicDirectionSolver.Trend.UNKNOWN,
        trendDeltaM = 0.0,
    )

    @Test
    fun `SEEK mode silences after 2 confirmed locked TDOAs with distance and sends periodic keepalive`() {
        val ctrl = SoundLockController()
        ctrl.startSession(SoundLockController.Role.SEEK)

        // First locked TDOA -> not yet confirmed
        assertFalse(ctrl.onTdoaEstimate(fakeEstimate(cones = 3, err = 16, meters = 4.0), nowMs = 1_000L))
        assertFalse(ctrl.holding)

        // Second consecutive locked TDOA -> silences immediately!
        assertTrue(ctrl.onTdoaEstimate(fakeEstimate(cones = 4, err = 12, meters = 4.0), nowMs = 2_340L))
        assertTrue(ctrl.holding)
        assertNotNull(ctrl.heldEstimate)

        // Keepalive before 10 s -> NONE
        assertEquals(SoundLockController.HoldTickAction.NONE, ctrl.onHoldTick(11_000L))
        // Keepalive at 10 s -> SEND_KEEPALIVE (well inside Web's 30 s idle timeout)
        assertEquals(SoundLockController.HoldTickAction.SEND_KEEPALIVE, ctrl.onHoldTick(12_500L))
        // Immediately after -> NONE
        assertEquals(SoundLockController.HoldTickAction.NONE, ctrl.onHoldTick(15_000L))
        // Second keepalive 10 s later -> SEND_KEEPALIVE
        assertEquals(SoundLockController.HoldTickAction.SEND_KEEPALIVE, ctrl.onHoldTick(22_600L))
        // Idle timeout at 90 s -> END_IDLE_TIMEOUT
        assertEquals(SoundLockController.HoldTickAction.END_IDLE_TIMEOUT, ctrl.onHoldTick(93_000L))
    }

    @Test
    fun `SEEK mode waits briefly for distance then silences immediately when distance arrives`() {
        val ctrl = SoundLockController()
        ctrl.startSession(SoundLockController.Role.SEEK)

        assertFalse(ctrl.onTdoaEstimate(fakeEstimate(cones = 3, err = 15, meters = null), nowMs = 1_000L))
        assertFalse(ctrl.onTdoaEstimate(fakeEstimate(cones = 4, err = 12, meters = null), nowMs = 2_000L))
        assertFalse("Should wait briefly for first distance", ctrl.holding)

        // Distance arrives 400 ms later -> immediately enters silent hold!
        assertTrue(ctrl.onDistanceEstimate(fakeEstimate(cones = 4, err = 12, meters = 2.8), nowMs = 2_400L))
        assertTrue(ctrl.holding)
        // Close distance (< 3.5 m) wakes after 3 steps
        assertEquals(3, ctrl.stepsNeededToWake())
        assertFalse(ctrl.onWalkStep())
        assertFalse(ctrl.onWalkStep())
        assertTrue(ctrl.onWalkStep())
    }

    @Test
    fun `HELP mode silences on confirmed lock without waiting for distance and preserves estimate across wake`() {
        val ctrl = SoundLockController()
        ctrl.startSession(SoundLockController.Role.HELP)

        // Weak lock (only 2 cones) does not trigger silence yet
        assertFalse(ctrl.onTdoaEstimate(fakeEstimate(cones = 2, err = 18, meters = null), nowMs = 1_000L))
        // 3 cones, err=18 -> 1st confirmation
        assertFalse(ctrl.onTdoaEstimate(fakeEstimate(cones = 3, err = 18, meters = null), nowMs = 2_340L))
        // 4 cones, err=14 -> 2nd confirmation -> silences immediately even without distance!
        assertTrue(ctrl.onTdoaEstimate(fakeEstimate(cones = 4, err = 14, meters = null), nowMs = 3_680L))
        assertTrue(ctrl.holding)
        assertEquals(SoundLockController.HoldTickAction.NONE, ctrl.onHoldTick(100_000L))

        // Wake burst preserves heldEstimate for seamless radar continuity
        ctrl.beginWakeBurst(SoundLockController.Role.SEEK)
        assertFalse(ctrl.holding)
        assertNotNull(ctrl.heldEstimate)
        assertEquals(90.0, ctrl.heldEstimate!!.azimuthDeg, 1e-6)
    }

    @Test
    fun `BEACON mode never waits for distance and sends 10s keepalive while holding`() {
        val ctrl = SoundLockController()
        ctrl.startSession(SoundLockController.Role.BEACON)

        assertFalse(ctrl.onTdoaEstimate(fakeEstimate(cones = 3, err = 16, meters = null), nowMs = 1_000L))
        assertTrue(ctrl.onTdoaEstimate(fakeEstimate(cones = 4, err = 14, meters = null), nowMs = 1_670L))
        assertTrue(ctrl.holding)

        // 10-second silent pause keepalive works in BEACON mode!
        assertEquals(SoundLockController.HoldTickAction.NONE, ctrl.onHoldTick(10_000L))
        assertEquals(SoundLockController.HoldTickAction.SEND_KEEPALIVE, ctrl.onHoldTick(11_700L))
        assertEquals(SoundLockController.HoldTickAction.END_IDLE_TIMEOUT, ctrl.onHoldTick(92_000L))
    }

    @Test
    fun `lock threshold evaluates rawErrorDeg so 8-degree display floor does not slow lock-silence`() {
        val ctrl = SoundLockController()
        ctrl.startSession(SoundLockController.Role.BEACON)

        // rawErr=21 (<= 22) produces floored display err=23 (> 22); should still confirm lock-silence!
        assertFalse(ctrl.onTdoaEstimate(fakeEstimate(cones = 3, err = 23, rawErr = 21, meters = null), nowMs = 1_000L))
        assertTrue(ctrl.onTdoaEstimate(fakeEstimate(cones = 4, err = 23, rawErr = 21, meters = null), nowMs = 1_670L))
        assertTrue(ctrl.holding)
    }

    @Test
    fun `StepMonitor Filter counts walking cadence and ignores still gravity`() {
        val filter = StepMonitor.Filter()
        var steps = 0
        // 2 seconds standing still (~9.81 m/s²) -> 0 steps
        for (i in 0 until 120) {
            if (filter.push(9.81, i * 17L)) steps++
        }
        assertEquals(0, steps)

        // 4 seconds walking at 1.8 Hz with ±2.2 m/s² vertical bounce -> ~6-8 steps
        val baseMs = 2_100L
        for (i in 0 until 240) {
            val tSec = (i * 17L) / 1000.0
            val mag = 9.81 + 2.2 * sin(2.0 * PI * 1.8 * tSec)
            if (filter.push(mag, baseMs + i * 17L)) steps++
        }
        assertTrue("Expected 5..9 detected walking steps, got $steps", steps in 5..9)
    }
}
