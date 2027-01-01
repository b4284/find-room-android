package com.findroom.probe.fusion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RendezvousControllerTest {

    @Test
    fun `AutoBeaconController triggers at 50m and indoor accuracy margin, skips app peers, and re-arms past 65m`() {
        val ctrl = AutoBeaconController()

        // 60 m with tight accuracy (5+5m -> 50 > 15): does not trigger
        assertFalse(
            ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 60.0, 5.0, 5.0, 1_000L),
        )
        // 60 m with indoor noisy accuracy (25+25m -> 60 - 50 = 10 <= 15): triggers!
        assertTrue(
            ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 60.0, 25.0, 25.0, 2_000L),
        )
        // Already triggered -> does NOT spam again at 45 m until moving > 65 m
        assertFalse(
            ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 45.0, 5.0, 5.0, 3_000L),
        )
        // Leaves > 65 m -> re-arms!
        assertFalse(
            ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 70.0, 5.0, 5.0, 4_000L),
        )
        assertTrue(
            ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 48.0, 5.0, 5.0, 5_000L),
        )

        // Never auto-triggers on another App peer (`peerIsApp = true`) or while busy seeking
        assertFalse(
            ctrl.shouldAutoTrigger("appPeer", true, false, true, true, true, 12.0, 4.0, 4.0, 6_000L),
        )
        assertFalse(
            ctrl.shouldAutoTrigger("p2", true, false, true, false, false, 12.0, 4.0, 4.0, 6_000L),
        )
    }

    @Test
    fun `AutoBeaconController retries busy and sound-end after 30s, pauses after 2 timeouts, suppresses refusal or manual stop`() {
        val ctrl = AutoBeaconController()

        // First trigger
        assertTrue(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 30.0, 5.0, 5.0, 1_000L))
        // Busy -> waits 30 s then retries
        ctrl.onPeerBusy("p1", 2_000L)
        assertFalse(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 30.0, 5.0, 5.0, 20_000L))
        assertTrue(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 30.0, 5.0, 5.0, 32_500L))

        // Peer sends sound-end (screen off or stop): treated like busy (30 s retry, NOT permanent suppression)
        ctrl.onPeerEnded("p1", 33_000L)
        assertFalse(ctrl.isSuppressed("p1"))
        assertFalse(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 30.0, 5.0, 5.0, 50_000L))
        assertTrue(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 30.0, 5.0, 5.0, 64_000L))

        // 45 s timeout: 1st timeout retries after 30 s; 2nd consecutive timeout pauses until away changes or >65 m
        ctrl.onAskTimeout("p1", 109_000L)
        assertFalse(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 30.0, 5.0, 5.0, 130_000L))
        assertTrue(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 30.0, 5.0, 5.0, 140_000L))
        ctrl.onAskTimeout("p1", 185_000L)
        assertFalse(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 30.0, 5.0, 5.0, 250_000L))

        // Peer away transition (away=true -> away=false) clears timeout pause and re-arms!
        ctrl.onPeerAwayState("p1", false)
        ctrl.onPeerAwayState("p1", true)
        ctrl.onPeerAwayState("p1", false)
        assertTrue(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 30.0, 5.0, 5.0, 260_000L))

        // Peer explicitly refuses -> suppressed even after leaving >65 m
        ctrl.onPeerRefused("p1")
        assertTrue(ctrl.isSuppressed("p1"))
        assertFalse(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 80.0, 5.0, 5.0, 300_000L))
        assertFalse(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 20.0, 5.0, 5.0, 301_000L))

        // User manually stops -> suppressed for session
        ctrl.onUserStopped("p2")
        assertTrue(ctrl.isSuppressed("p2"))
        assertFalse(ctrl.shouldAutoTrigger("p2", true, false, true, false, true, 15.0, 5.0, 5.0, 302_000L))
    }

    @Test
    fun `AutoBeaconController re-arms immediately after App background and foreground while still within 50m`() {
        val ctrl = AutoBeaconController()

        // 1. Trigger within 50 m
        assertTrue(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 25.0, 5.0, 5.0, 1_000L))
        // Still disarmed while idle after e.g. END_IDLE_TIMEOUT (does not auto-restart)
        assertFalse(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 25.0, 5.0, 5.0, 2_000L))

        // 2. App goes to background while active -> re-arms without 30 s wait
        ctrl.onAppBackgrounded("p1")

        // 3. App returns to foreground 3 seconds later, peer still at 25 m (< 50 m), away unchanged -> triggers again!
        assertTrue(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 25.0, 5.0, 5.0, 5_000L))

        // 4. Suppressed peer stays suppressed even after background/foreground
        ctrl.onPeerRefused("p1")
        ctrl.onAppBackgrounded("p1")
        assertFalse(ctrl.shouldAutoTrigger("p1", true, false, true, false, true, 25.0, 5.0, 5.0, 8_000L))
    }

    @Test
    fun `AutoBeaconController caps accuracy credit at 50m and waits for user selection when multiple peers exist`() {
        val ctrl = AutoBeaconController()

        // Poor accuracy (> 50 m on EITHER side) must NOT auto-trigger even on first encounter or at 6 m!
        assertFalse(
            ctrl.shouldAutoTrigger("laptop", true, false, true, false, true, 75.3, 100.0, 149.0, 1_000L),
        )
        assertFalse(
            ctrl.shouldAutoTrigger("s9fe", true, false, true, false, true, 6.0, 100.0, 6.2, 1_500L),
        )
        assertFalse(
            ctrl.shouldAutoTrigger("s9fe", true, false, true, false, true, 12.0, 10.0, 60.0, 1_800L),
        )
        // Once both sides have <= 50 m accuracy, triggers cleanly within 50 m
        assertTrue(
            ctrl.shouldAutoTrigger("s9fe", true, false, true, false, true, 12.0, 20.0, 15.0, 2_000L),
        )
        // Indoor GPS drift while motionless (selfAcc=100m, peerAcc=45m): drifting to 88m and back to 22m MUST NOT re-arm!
        assertFalse(
            ctrl.shouldAutoTrigger("s9fe", true, false, true, false, true, 88.0, 100.0, 45.0, 2_500L),
        )
        // Even a huge 300 m Wi-Fi/IP jump with poor peer accuracy (> 50 m) MUST NOT re-arm!
        assertFalse(
            ctrl.shouldAutoTrigger("s9fe", true, false, true, false, true, 300.0, 10.0, 60.0, 2_600L),
        )
        assertFalse(
            ctrl.shouldAutoTrigger("s9fe", true, false, true, false, true, 22.0, 10.0, 13.8, 2_800L),
        )

        // Multi-peer room (2 eligible web peers) before user selects -> does NOT auto-trigger
        assertFalse(
            ctrl.shouldAutoTrigger(
                peerId = "peerA",
                peerOnline = true,
                peerAway = false,
                peerSoundOk = true,
                peerIsApp = false,
                seekIdle = true,
                gpsMeters = 20.0,
                selfAccM = 5.0,
                peerAccM = 5.0,
                nowMs = 3_000L,
                eligiblePeerCount = 2,
                userExplicitlySelected = false,
            ),
        )
        // Once user explicitly selects peerA -> triggers immediately!
        assertTrue(
            ctrl.shouldAutoTrigger(
                peerId = "peerA",
                peerOnline = true,
                peerAway = false,
                peerSoundOk = true,
                peerIsApp = false,
                seekIdle = true,
                gpsMeters = 20.0,
                selfAccM = 5.0,
                peerAccM = 5.0,
                nowMs = 3_500L,
                eligiblePeerCount = 2,
                userExplicitlySelected = true,
            ),
        )
    }

    @Test
    fun `switching peer mid-seek and during silent hold sends sound-end to A, re-arms A, and routes sound-dir only to B`() {
        val ctrl = AutoBeaconController()
        val compass = CompassOffsetTracker()
        compass.recordSample(1_000L, magAzDeg = 0.0, declinationDeg = 0.0, gyroForwardDeg = 0.0, compassAcc = 3)

        // Case 1: Active search on A -> switch to B
        assertTrue(ctrl.shouldAutoTrigger("A", true, false, true, false, true, 20.0, 5.0, 5.0, 1_000L))
        val dirA = compass.buildSoundDirIfDue(2_000L, "ask-A", true, 90.0, 12, 1_800L, inHold = false, stepsSinceHold = 0)
        assertEquals("ask-A", dirA?.id)

        val endEvents = mutableListOf<Pair<String, String?>>()
        val toStop1 = ctrl.planPeerSwitch("on", "A", "ask-A", "B", compass)
        assertNotNull("Switching away from active A must return sound-end target", toStop1)
        endEvents += toStop1!!
        assertEquals("A" to "ask-A", endEvents.last())

        // B auto-triggers cleanly; subsequent sound-dir carries only B's askId (not throttled by A's send!)
        assertTrue(ctrl.shouldAutoTrigger("B", true, false, true, false, true, 15.0, 5.0, 5.0, 2_200L))
        val dirB = compass.buildSoundDirIfDue(2_300L, "ask-B", true, 90.0, 12, 2_250L, inHold = false, stepsSinceHold = 0)
        assertNotNull("Switching to B must immediately allow sound-dir for B", dirB)
        assertEquals("ask-B", dirB!!.id)

        // Case 2: Switch back from B while B is in silent locked_hold -> A was re-armed and triggers again!
        val toStop2 = ctrl.planPeerSwitch("locked_hold", "B", "ask-B", "A", compass)
        assertNotNull("Switching away from locked_hold B must also emit sound-end", toStop2)
        assertEquals("B" to "ask-B", toStop2)
        assertTrue("Re-armed A should auto-trigger when switched back", ctrl.shouldAutoTrigger("A", true, false, true, false, true, 20.0, 5.0, 5.0, 3_000L))
    }

    @Test
    fun `CompassOffsetTracker flips bearing to Peer-to-App, applies 15deg error floor, and blocks magnetic disturbance`() {
        val tracker = CompassOffsetTracker()

        // Stable compass: mag=5°, decl=-5° => trueNorth=0°; gyro=0° => offset=0°
        tracker.recordSample(1_000L, magAzDeg = 5.0, declinationDeg = -5.0, gyroForwardDeg = 0.0, compassAcc = 3)
        tracker.recordSample(1_500L, magAzDeg = 6.0, declinationDeg = -5.0, gyroForwardDeg = 0.0, compassAcc = 3)
        assertTrue(tracker.isStable())

        // Acoustic estimate says Peer is due East (90° in gyro = 90° true North from App)
        // -> Peer looking back at App must see due West (270°)!
        val first = tracker.buildSoundDirIfDue(
            nowMs = 2_000L,
            askId = "ask1",
            locked = true,
            estAzGyroDeg = 90.0,
            estErrorDeg = 12,
            lastConeAtMs = 1_800L,
            inHold = false,
            stepsSinceHold = 0,
        )
        assertNotNull(first)
        assertEquals("ask1", first!!.id)
        assertEquals(270.5, first.bearingDeg, 1.0)
        // hypot(12, 15) = 19.2 -> ceil = 20
        assertEquals(20, first.errDeg)
        assertEquals(200L, first.ageMs)

        // Throttled within 2 s if angle unchanged
        assertNull(
            tracker.buildSoundDirIfDue(2_800L, "ask1", true, 90.0, 12, 1_800L, false, 0),
        )
        // Fires early if angle shifts >= 5°
        val shifted = tracker.buildSoundDirIfDue(2_900L, "ask1", true, 98.0, 12, 1_800L, false, 0)
        assertNotNull(shifted)

        // Holding silent: keeps sending every 2 s with truthful age while user stands still
        val held = tracker.buildSoundDirIfDue(5_000L, "ask1", true, 98.0, 12, 1_800L, inHold = true, stepsSinceHold = 0)
        assertNotNull(held)
        assertEquals(3_200L, held!!.ageMs)

        // Once App user walks during hold -> stops sending stale direction!
        assertNull(
            tracker.buildSoundDirIfDue(7_500L, "ask1", true, 98.0, 12, 1_800L, inHold = true, stepsSinceHold = 1),
        )

        // Stops sending once age > 30 s
        assertNull(
            tracker.buildSoundDirIfDue(32_000L, "ask1", true, 98.0, 12, 1_800L, inHold = true, stepsSinceHold = 0),
        )

        // Magnetic disturbance: compass jumps +24° while gyro stayed fixed -> spread > 15° -> blocked!
        tracker.recordSample(3_500L, magAzDeg = 29.0, declinationDeg = -5.0, gyroForwardDeg = 0.0, compassAcc = 3)
        assertFalse("Expected compass disturbance (>15° spread) to mark unstable", tracker.isStable())
        assertNull(
            tracker.buildSoundDirIfDue(6_000L, "ask2", true, 90.0, 12, 5_500L, inHold = false, stepsSinceHold = 0),
        )

        // After 5 s window clears old disturbed samples and stabilizes again -> resumes!
        tracker.recordSample(9_000L, magAzDeg = 5.0, declinationDeg = -5.0, gyroForwardDeg = 0.0, compassAcc = 3)
        assertTrue(tracker.isStable())
        assertNotNull(
            tracker.buildSoundDirIfDue(9_100L, "ask2", true, 90.0, 12, 9_000L, inHold = false, stepsSinceHold = 0),
        )
    }
}
