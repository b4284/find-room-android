package com.findroom.probe.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DualMicRelayProtocolTest {
    @Test
    fun `slot schedule matches Web PR7 sound-relay exactly`() {
        assertEquals(0.0, DualMicRelay.plan(0), 1e-9)
        assertEquals(0.67, DualMicRelay.plan(1), 1e-9)
        assertEquals(1.64, DualMicRelay.plan(2), 1e-9) // 2*0.67 + 0.30 FIRST_REST_S
        assertEquals(2.31, DualMicRelay.plan(3), 1e-9)
        assertEquals(2.98, DualMicRelay.plan(4), 1e-9)
    }

    @Test
    fun `buildGapBody matches Web sound-link brief schema`() {
        val ok = DualMicRelay.buildGapBody(
            relayId = "rel-1",
            pairIndex = 3,
            gapSec = 0.6712,
            error = null,
            ownSnrDb = 42,
            otherClear = true,
            otherRiseMs = 0.25,
            otherSnrDb = 24,
            otherSpeedMps = 0.0,
        )
        assertEquals("gap", ok.getString("kind"))
        assertEquals("rel-1", ok.getString("id"))
        assertEquals(3, ok.getInt("n"))
        val mine = ok.getJSONObject("mine")
        assertEquals(0.6712, mine.getDouble("gap"), 1e-9)
        assertFalse(mine.has("error"))
        assertEquals(42, mine.getInt("own"))
        val other = mine.getJSONObject("other")
        assertTrue(other.getBoolean("clear"))
        assertEquals(0.25, other.getDouble("rise"), 1e-9)
        assertEquals(24, other.getInt("snr"))
        assertFalse("Zero speed should be omitted like JS brief()", other.has("speed"))

        val err = DualMicRelay.buildGapBody(
            relayId = "rel-1",
            pairIndex = 4,
            gapSec = null,
            error = "other",
            ownSnrDb = 40,
            otherClear = false,
            otherRiseMs = 0.0,
            otherSnrDb = 4,
            otherSpeedMps = 0.3,
        )
        val errMine = err.getJSONObject("mine")
        assertFalse(errMine.has("gap"))
        assertEquals("other", errMine.getString("error"))
        assertEquals(0.3, errMine.getJSONObject("other").getDouble("speed"), 1e-9)
    }

    @Test
    fun `buildSilentPauseBody formats zero-limit relay keepalive`() {
        val pause = DualMicRelay.buildSilentPauseBody("pause-abc")
        assertEquals("relay", pause.getString("kind"))
        assertEquals("pause-abc", pause.getString("id"))
        assertEquals(0, pause.getInt("late"))
        assertEquals(0, pause.getInt("limit"))
    }

    @Test
    fun `one-way BeaconReceiver slot plan has 0_67s spacing without FIRST_REST_S`() {
        assertEquals(0.0, BeaconReceiver.plan(0), 1e-9)
        assertEquals(0.67, BeaconReceiver.plan(1), 1e-9)
        assertEquals(1.34, BeaconReceiver.plan(2), 1e-9)
        assertEquals(2.01, BeaconReceiver.plan(3), 1e-9)
    }

    @Test
    fun `BeaconReceiver ClockTracker requires 2-slot confirmation, rejects false lock, and widens on recovery`() {
        val rate = 96000
        val ct = BeaconReceiver.ClockTracker(rate)

        // Initially WIDE with [-0.85 .. +1.35 s]
        val w0 = ct.windowFor(0, defaultStartFrame = 100_000.0)
        assertEquals(BeaconReceiver.ClockTracker.State.WIDE, w0.state)
        assertEquals((100_000.0 - 0.85 * rate).toLong(), w0.searchStartFrame)
        assertEquals((100_000.0 + 1.35 * rate).toLong(), w0.searchEndFrame)

        // False lock on slot 0 -> moves to VERIFYING, NOT LOCKED!
        ct.onHeard(0, 100_000.0 + 0.67 * rate)
        assertEquals(BeaconReceiver.ClockTracker.State.VERIFYING, ct.state)
        // Next slot misses -> discards false candidate and returns straight to WIDE!
        ct.onMissed()
        assertEquals(BeaconReceiver.ClockTracker.State.WIDE, ct.state)
        assertEquals(null, ct.lockedBaseFrame)

        // True arrival on slot 2 (VERIFYING) and slot 3 (LOCKED!)
        val trueBase = 120_000.0
        ct.onHeard(2, trueBase + BeaconReceiver.plan(2) * rate)
        assertEquals(BeaconReceiver.ClockTracker.State.VERIFYING, ct.state)
        val w3 = ct.windowFor(3, defaultStartFrame = 100_000.0)
        assertEquals(BeaconReceiver.ClockTracker.State.VERIFYING, w3.state)
        assertEquals((0.20 * rate).toLong(), w3.searchEndFrame - w3.searchStartFrame) // ±0.10 s

        ct.onHeard(3, trueBase + BeaconReceiver.plan(3) * rate)
        assertEquals(BeaconReceiver.ClockTracker.State.LOCKED, ct.state)
        assertEquals(trueBase, ct.lockedBaseFrame!!, 1.0)

        // 3 consecutive locked misses -> unlock back to WIDE
        ct.onMissed()
        assertEquals(BeaconReceiver.ClockTracker.State.LOCKED, ct.state)
        ct.onMissed()
        assertEquals(BeaconReceiver.ClockTracker.State.LOCKED, ct.state)
        ct.onMissed()
        assertEquals(BeaconReceiver.ClockTracker.State.WIDE, ct.state)

        // 2 consecutive WIDE misses -> drops stale base and expands to EXTRA_WIDE [-1.20 .. +1.80 s]!
        ct.onMissed()
        ct.onMissed()
        val wRec = ct.windowFor(10, defaultStartFrame = 100_000.0)
        assertEquals(BeaconReceiver.ClockTracker.State.WIDE, wRec.state)
        assertEquals(((1.20 + 1.80) * rate).toLong(), wRec.searchEndFrame - wRec.searchStartFrame)
    }
}
