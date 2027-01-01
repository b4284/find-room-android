package com.findroom.probe.fusion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoRelateTest {
    @Test
    fun relateMatchesWebModesArrowSectorAndNear() {
        val now = 100_000L
        val self = LocalGpsTracker.LocalFix(eastM = 0.0, northM = 0.0, accM = 5.0, fixTimeMs = now - 1_000L)

        // Far enough with good acc -> ARROW (bearing 90° East)
        val peerFar = LocalGpsTracker.LocalFix(eastM = 40.0, northM = 0.0, accM = 5.0, fixTimeMs = now - 1_000L)
        val rFar = GeoRelate.relate(self, peerFar, now)
        assertEquals(GeoRelate.Mode.ARROW, rFar.mode)
        assertEquals(90.0, rFar.bearingDeg, 0.2)
        assertTrue(rFar.fresh)
        assertEquals("約 40 公尺", GeoRelate.describeDistance(rFar))
        assertEquals("右邊", GeoRelate.describeDirection(rFar, 0.0))

        // Inside combined accuracy circle (radius = 5 + 10 = 15 >= dist 10) -> NEAR
        val peerNear = LocalGpsTracker.LocalFix(eastM = 0.0, northM = 10.0, accM = 10.0, fixTimeMs = now - 1_000L)
        val rNear = GeoRelate.relate(self, peerNear, now)
        assertEquals(GeoRelate.Mode.NEAR, rNear.mode)
        assertEquals("25 公尺內", GeoRelate.describeDistance(rNear))
        assertEquals("就在附近", GeoRelate.describeDirection(rNear, 0.0))

        // Stale peer (>15 s) adds walking drift and degrades ARROW -> SECTOR
        val peerStale = LocalGpsTracker.LocalFix(eastM = 40.0, northM = 0.0, accM = 5.0, fixTimeMs = now - 20_000L)
        val rStale = GeoRelate.relate(self, peerStale, now)
        assertFalse(rStale.fresh)
        assertEquals(GeoRelate.Mode.SECTOR, rStale.mode)
        assertTrue(rStale.radiusM > 30.0)
        assertTrue(GeoRelate.describeDirection(rStale, 0.0).startsWith("大約"))
    }

    @Test
    fun radarRangeExpandsForTightNearBlurButNeverBlowsOutForHugeIndoorAccOrStaleDrift() {
        // Tight 35 m blur (<= 40 m): dist + radius = 43 -> niceRange = 50 m
        val nearTight = GeoRelate.Relation(
            distM = 8.0,
            radiusM = 35.0,
            fresh = true,
            bearingDeg = 0.0,
            mode = GeoRelate.Mode.NEAR,
            spreadDeg = 180.0,
        )
        assertEquals(50.0, GeoRelate.chooseRadarRange(listOf(nearTight), nearTight, 20.0, acousticClose = false), 0.01)

        // Huge indoor network acc + stale drift (radius = 550 m) while peer is only 12 m away:
        // MUST stay zoomed in at 20 m, NOT blow out to 1 km!
        val nearHugeNoise = GeoRelate.Relation(
            distM = 12.0,
            radiusM = 550.0,
            fresh = false,
            bearingDeg = 45.0,
            mode = GeoRelate.Mode.NEAR,
            spreadDeg = 180.0,
        )
        assertEquals(20.0, GeoRelate.chooseRadarRange(listOf(nearHugeNoise), nearHugeNoise, 1000.0, acousticClose = false), 0.01)

        // Close acoustic hysteresis: stays at 10 m when wanted is 7.5 m (> 35% of 10 m)
        val closeRel = GeoRelate.Relation(
            distM = 6.0,
            radiusM = 2.0,
            fresh = true,
            bearingDeg = 45.0,
            mode = GeoRelate.Mode.ARROW,
            spreadDeg = 15.0,
        )
        assertEquals(10.0, GeoRelate.chooseRadarRange(listOf(closeRel), closeRel, 10.0, acousticClose = true), 0.01)
        assertEquals("10 公尺", GeoRelate.formatScaleLabel(10.0))
        assertEquals("1 公里", GeoRelate.formatScaleLabel(1000.0))
    }
}
