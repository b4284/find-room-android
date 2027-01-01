package com.findroom.probe.fusion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalGpsTrackerTest {
    @Test
    fun `first fix becomes local origin (0,0) and peer offset computes accurate ENU meters and bearing error`() {
        val origin = LocalGpsTracker.LocalOrigin()

        // First fix sets RAM-only origin -> (0.0, 0.0)
        val self = origin.project(lat = 25.0330, lng = 121.5654, accM = 5.0, fixTimeMs = 1_000_000L)
        assertNotNull(self)
        assertEquals(0.0, self!!.eastM, 1e-6)
        assertEquals(0.0, self.northM, 1e-6)
        assertEquals(1_000_000L, self.fixTimeMs)

        // Peer 25 m due North -> ~25.0 m, bearing 0°, combined acc = sqrt(50) = 7.07 m -> atan(7.07/25) = 15.8°
        val dLat25m = 25.0 / 111_320.0
        val peer25 = origin.project(lat = 25.0330 + dLat25m, lng = 121.5654, accM = 5.0, fixTimeMs = 1_001_000L)!!
        assertEquals(0.0, peer25.eastM, 1e-3)
        assertEquals(25.0, peer25.northM, 1e-3)
        val ref25 = origin.computeReference(self, peer25)
        assertEquals(25.0, ref25.gpsMeters, 1e-2)
        assertEquals(0.0, ref25.gpsBearingDeg, 1e-2)
        assertEquals(15.8, ref25.gpsBearingErrDeg, 0.3)

        // Peer 50 m due East -> ~50.0 m, bearing 90°, err = atan(7.07/50) = 8.05°
        val cosLat = kotlin.math.cos(25.0330 * Math.PI / 180.0)
        val dLng50m = 50.0 / (111_320.0 * cosLat)
        val peer50 = origin.project(lat = 25.0330, lng = 121.5654 + dLng50m, accM = 5.0, fixTimeMs = 1_002_000L)!!
        assertEquals(50.0, peer50.eastM, 1e-2)
        assertEquals(0.0, peer50.northM, 1e-3)
        val ref50 = origin.computeReference(self, peer50)
        assertEquals(50.0, ref50.gpsMeters, 1e-2)
        assertEquals(90.0, ref50.gpsBearingDeg, 1e-2)
        assertEquals(8.05, ref50.gpsBearingErrDeg, 0.2)
    }

    @Test
    fun `GPS provider priority, log throttling, and magnetic-to-true-north conversion work accurately`() {
        val gps = LocalGpsTracker.LocalFix(0.0, 0.0, accM = 4.5, fixTimeMs = 10_000L, provider = "gps")
        val netNewer = LocalGpsTracker.LocalFix(3.0, 2.0, accM = 30.0, fixTimeMs = 12_000L, provider = "network")

        // Within 10 s, fresh GPS beats newer noisy network fix!
        assertEquals("gps", LocalGpsTracker.LocalOrigin.pickBestFix(gps, netNewer, nowMs = 15_000L)?.provider)
        // Even past 10 s, better accuracy GPS beats 30 m network fix
        assertEquals("gps", LocalGpsTracker.LocalOrigin.pickBestFix(gps, netNewer, nowMs = 25_000L)?.provider)
        // If GPS is stale (>10 s) and network has better accuracy, network wins
        val netTight = LocalGpsTracker.LocalFix(1.0, 1.0, accM = 3.0, fixTimeMs = 24_000L, provider = "network")
        assertEquals("network", LocalGpsTracker.LocalOrigin.pickBestFix(gps, netTight, nowMs = 25_000L)?.provider)

        // Throttle: small jitter (< 1 m, < 5 s) is skipped; >= 1 m OR >= 5 s is logged
        val jitter = LocalGpsTracker.LocalFix(0.3, 0.4, accM = 4.5, fixTimeMs = 11_000L, provider = "gps")
        assertFalse(LocalGpsTracker.LocalOrigin.shouldLogFix(gps, jitter))
        val moved = LocalGpsTracker.LocalFix(1.1, 0.0, accM = 4.5, fixTimeMs = 11_000L, provider = "gps")
        assertTrue(LocalGpsTracker.LocalOrigin.shouldLogFix(gps, moved))
        val elapsed = LocalGpsTracker.LocalFix(0.0, 0.0, accM = 4.5, fixTimeMs = 15_000L, provider = "gps")
        assertTrue(LocalGpsTracker.LocalOrigin.shouldLogFix(gps, elapsed))

        // Magnetic North -> True North: Taiwan declination ~ -4.5 deg (4.5° West)
        assertEquals(355.5, LocalGpsTracker.LocalOrigin.magneticToTrueNorth(0.0, -4.5), 1e-6)
        assertEquals(85.5, LocalGpsTracker.LocalOrigin.magneticToTrueNorth(90.0, -4.5), 1e-6)
        assertEquals(5.0, LocalGpsTracker.LocalOrigin.magneticToTrueNorth(0.0, +5.0), 1e-6)
    }
}
