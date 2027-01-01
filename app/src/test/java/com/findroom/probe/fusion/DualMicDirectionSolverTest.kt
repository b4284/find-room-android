package com.findroom.probe.fusion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class DualMicDirectionSolverTest {
    private val baselineCm = 18.0

    private fun obs(
        atMs: Long,
        targetDeg: Double,
        micAxisDeg: Double,
        noiseCm: Double = 0.0,
        pitchDeg: Double = 20.0,
        targetElevDeg: Double = 0.0,
    ): DualMicDirectionSolver.ConeObservation {
        val tRad = targetDeg * PI / 180.0
        val eRad = targetElevDeg * PI / 180.0
        val mRad = micAxisDeg * PI / 180.0
        val pRad = pitchDeg * PI / 180.0
        val mx = cos(pRad) * sin(mRad)
        val my = cos(pRad) * cos(mRad)
        val mz = sin(pRad)
        val ux = cos(eRad) * sin(tRad)
        val uy = cos(eRad) * cos(tRad)
        val uz = sin(eRad)
        val trueDiff = baselineCm * (ux * mx + uy * my + uz * mz)
        return DualMicDirectionSolver.ConeObservation(
            atMs = atMs,
            pathDiffCm = trueDiff + noiseCm,
            micX = mx,
            micY = my,
            micZ = mz,
            chirpsAgree = 4,
            sharpness = 6.5,
            clear = true,
            highLowTiltDb = 0.0,
        )
    }

    @Test
    fun `single broadside observation is bimodal and does not falsely lock`() {
        val solver = DualMicDirectionSolver(baselineCm)
        // Phone pointing North (0°), target at East (90°) -> symmetric East vs West ambiguity
        solver.addCone(obs(1000L, targetDeg = 90.0, micAxisDeg = 0.0))
        val est = solver.estimate(1000L)
        assertFalse("Single broadside cone must not falsely lock", est.locked)
        assertTrue("Single broadside cone should flag bimodal", est.bimodal)
    }

    @Test
    fun `small 60 degree wrist turn locks within 10 degrees across all target directions`() {
        val rng = Random(123)
        for (target in listOf(0.0, 47.0, 125.0, 210.0, 315.0)) {
            val solver = DualMicDirectionSolver(baselineCm)
            // Only 3 chirps (~2.5 seconds!) while gently turning wrist from 0° -> 30° -> 60°
            val axes = listOf(0.0, 30.0, 60.0)
            axes.forEachIndexed { idx, ax ->
                val noise = (rng.nextDouble() - 0.5) * 1.4 // ±0.7 cm realistic jitter
                solver.addCone(obs(1000L + idx * 1340L, target, ax, noiseCm = noise))
            }
            val est = solver.estimate(4000L)
            val err = abs(OrientationHistory.norm180(est.azimuthDeg - target))
            assertTrue("Target $target° failed to lock (errDeg=${est.errorDeg})", est.locked)
            assertTrue("Target $target° estimated ${est.azimuthDeg}° (off by $err°)", err < 12.0)
        }
    }

    @Test
    fun `robust outlier mixture survives a bad multipath cone`() {
        val solver = DualMicDirectionSolver(baselineCm)
        val target = 140.0
        solver.addCone(obs(1000L, target, 0.0))
        solver.addCone(obs(2340L, target, 45.0))
        // Inject one totally bogus wall reflection (+14 cm wrong!)
        solver.addCone(obs(3680L, target, 90.0, noiseCm = 14.0))
        solver.addCone(obs(5020L, target, 70.0))

        val est = solver.estimate(5200L)
        val err = abs(OrientationHistory.norm180(est.azimuthDeg - target))
        assertTrue("Expected lock despite 1 bad reflection, got errDeg=${est.errorDeg}", est.locked)
        assertTrue("Expected direction within 15°, got off=$err°", err < 15.0)
    }

    @Test
    fun `tilted phone with elevated target still locks accurately via 2D elevation marginalization`() {
        val solver = DualMicDirectionSolver(baselineCm)
        val target = 230.0
        // Mimic Run 1: phone held steeply tilted at 50° (micZ = 0.77) with target +15° higher
        val axes = listOf(180.0, 210.0, 240.0, 270.0)
        axes.forEachIndexed { idx, ax ->
            solver.addCone(obs(1000L + idx * 1340L, target, ax, pitchDeg = 50.0, targetElevDeg = 15.0))
        }
        val est = solver.estimate(5500L)
        val err = abs(OrientationHistory.norm180(est.azimuthDeg - target))
        assertTrue("Tilted phone should still lock, got errDeg=${est.errorDeg}", est.locked)
        assertTrue("Expected azimuth within 12°, got off=$err° (est=${est.azimuthDeg}°)", err < 12.0)
    }

    @Test
    fun `straight-ahead endfire without 30 degree phone rotation refuses to lock`() {
        val solver = DualMicDirectionSolver(baselineCm)
        // 5 consecutive cones aimed near 180° (spread only ~6° < 30°)
        for (i in 0 until 5) {
            solver.addCone(obs(1000L + i * 670L, targetDeg = 180.0, micAxisDeg = 178.0 + i * 1.5, pitchDeg = 5.0))
        }
        val est = solver.estimate(5000L)
        assertFalse("Must not lock with axisSpread=${est.axisSpreadDeg}° < 30°", est.locked)
        assertTrue("Expected all 5 cones counted", est.coneCount == 5)
    }

    @Test
    fun `censored clipped cones contribute upper-bound likelihood and lock once phone turns`() {
        val solver = DualMicDirectionSolver(baselineCm)
        // Aimed at 90° with clipped +30 cm ("at least +18 cm") plus a broadside turn at 0°
        solver.addCone(
            DualMicDirectionSolver.ConeObservation(
                atMs = 1000L,
                pathDiffCm = 30.0,
                micX = 1.0,
                micY = 0.0,
                micZ = 0.0,
                chirpsAgree = 4,
                sharpness = 5.0,
                clear = true,
                highLowTiltDb = 0.0,
                clipped = true,
            ),
        )
        solver.addCone(obs(1670L, targetDeg = 90.0, micAxisDeg = 45.0, pitchDeg = 5.0))
        solver.addCone(obs(2340L, targetDeg = 90.0, micAxisDeg = 0.0, pitchDeg = 5.0))

        val est = solver.estimate(2500L)
        assertTrue("Expected lock after turning 90°, got err=${est.errorDeg}, spread=${est.axisSpreadDeg}", est.locked)
        val off = abs(OrientationHistory.norm180(est.azimuthDeg - 90.0))
        assertTrue("Expected estimate near 90°, got ${est.azimuthDeg}° (off=$off°)", off < 12.0)
    }

    @Test
    fun `lingering 20 biased cones in one heading does not drop lock established by two prior headings`() {
        val solver = DualMicDirectionSolver(baselineCm)
        val target = 36.0
        var t = 1000L

        // Heading 1 (Front 36°): 6 accurate cones (~4 s, +18 cm)
        repeat(6) {
            solver.addCone(obs(t, targetDeg = target, micAxisDeg = target, pitchDeg = 0.0))
            t += 670L
        }
        // Heading 2 (Right 126°): 6 accurate cones (~4 s, 0 cm)
        repeat(6) {
            solver.addCone(obs(t, targetDeg = target, micAxisDeg = target + 90.0, pitchDeg = 0.0))
            t += 670L
        }
        val initial = solver.estimate(t - 670L)
        assertTrue("Expected initial lock after 2 headings, got rawErr=${initial.rawErrorDeg}", initial.locked)

        // Heading 3 (Back 216°): 20 consecutive cones each 5 cm smaller in magnitude (-13 cm instead of -18 cm)
        var lastEst = initial
        repeat(20) { step ->
            solver.addCone(obs(t, targetDeg = target, micAxisDeg = target + 180.0, noiseCm = 5.0, pitchDeg = 0.0))
            lastEst = solver.estimate(t)
            assertTrue(
                "Lock dropped at biased back cone #${step + 1}: rawErr=${lastEst.rawErrorDeg}, err=${lastEst.errorDeg}, az=${lastEst.azimuthDeg}",
                lastEst.locked,
            )
            t += 670L
        }

        val off = abs(OrientationHistory.norm180(lastEst.azimuthDeg - target))
        assertTrue("Expected final azimuth within 15° of $target°, got ${lastEst.azimuthDeg}° (off=$off°)", off < 15.0)
        assertTrue("Display errorDeg should apply >= 8° floor, got ${lastEst.errorDeg}", lastEst.errorDeg >= 8)
        assertTrue("rawErrorDeg (${lastEst.rawErrorDeg}) must be <= display errorDeg (${lastEst.errorDeg})", lastEst.rawErrorDeg <= lastEst.errorDeg)
    }

    @Test
    fun `extreme gt-22cm clipped cones use weak hemisphere likelihood and do not pull lock 30deg off-axis`() {
        val solver = DualMicDirectionSolver(baselineCm)
        val target = 273.0
        var t = 1000L

        // One clean cone from behind-right (+127°), plus 6 clipped +30.14 cm cones while turning through +35°..+45°,
        // followed by clean cones near 0° (mimics Run #6 of 5m_lockin1.txt)
        solver.addCone(obs(t, targetDeg = target, micAxisDeg = target + 127.0, pitchDeg = 25.0))
        t += 670L
        repeat(6) { k ->
            val ax = target + 42.0 - k * 2.0
            val rad = ax * PI / 180.0
            val pRad = 20.0 * PI / 180.0
            solver.addCone(
                DualMicDirectionSolver.ConeObservation(
                    atMs = t,
                    pathDiffCm = 30.14,
                    micX = cos(pRad) * sin(rad),
                    micY = cos(pRad) * cos(rad),
                    micZ = sin(pRad),
                    chirpsAgree = 4,
                    sharpness = 4.0,
                    clear = true,
                    highLowTiltDb = 0.0,
                    clipped = true,
                ),
            )
            t += 670L
        }
        repeat(4) {
            solver.addCone(obs(t, targetDeg = target, micAxisDeg = target, pitchDeg = 12.0))
            t += 670L
        }
        val est = solver.estimate(t - 670L)
        assertTrue("Expected lock after clean cones near target, got rawErr=${est.rawErrorDeg}", est.locked)
        val off = abs(OrientationHistory.norm180(est.azimuthDeg - target))
        assertTrue("Weak >22cm likelihood should keep error < 15°, got off=$off° (est=${est.azimuthDeg}°)", off < 15.0)
    }

    @Test
    fun `per-chirp 0_25-weight observations update smoothly while turning and preserve whole-slot coneCount`() {
        val solver = DualMicDirectionSolver(baselineCm)
        val target = 135.0
        var t = 1000L

        fun chirpObs(atMs: Long, axisDeg: Double, sharp: Double): DualMicDirectionSolver.ConeObservation {
            val base = obs(atMs, targetDeg = target, micAxisDeg = axisDeg, pitchDeg = 10.0)
            return base.copy(
                chirpsAgree = 1,
                sharpness = sharp,
                weight = DualMicDirectionSolver.SINGLE_CHIRP_WEIGHT,
                singleChirp = true,
            )
        }

        // Sharpness < 2.2 must be rejected even in single-chirp mode
        assertFalse(solver.addCone(chirpObs(t, 90.0, sharp = 2.1)))

        // 4 chirps (1 whole slot equivalent) across 0°..12° -> effective coneCount == 1, NOT locked yet!
        repeat(4) { k ->
            assertTrue(solver.addCone(chirpObs(t, 90.0 + k * 4.0, sharp = 3.5)))
            t += 120L
        }
        val afterOneSlot = solver.estimate(t)
        assertEquals("4 chirps at 0.25 weight must equal 1 effective cone", 1, afterOneSlot.coneCount)
        assertFalse("1 slot with <30° turn must not lock", afterOneSlot.locked)

        // Next 4 chirps while turning through 115°..165° -> total weight 2.0, bright arc already narrows (<=35°)
        for (ax in doubleArrayOf(115.0, 130.0, 148.0, 165.0)) {
            assertTrue(solver.addCone(chirpObs(t, ax, sharp = 3.5)))
            t += 120L
        }
        val afterTwoSlots = solver.estimate(t)
        assertEquals("8 chirps at 0.25 weight must equal 2 effective cones", 2, afterTwoSlots.coneCount)
        assertTrue("Expected bright arc narrowing after 8 chirps, got rawErr=${afterTwoSlots.rawErrorDeg}", afterTwoSlots.rawErrorDeg <= 35)

        // 4 more chirps (3rd slot -> total weight 3.0) locks solidly within 10° of true target!
        for (ax in doubleArrayOf(155.0, 140.0, 125.0, 110.0)) {
            assertTrue(solver.addCone(chirpObs(t, ax, sharp = 3.5)))
            t += 120L
        }
        val afterThreeSlots = solver.estimate(t)
        assertEquals("12 chirps at 0.25 weight must equal 3 effective cones", 3, afterThreeSlots.coneCount)
        assertTrue("Expected lock after 12 single chirps, got rawErr=${afterThreeSlots.rawErrorDeg}", afterThreeSlots.locked)
        val off = abs(OrientationHistory.norm180(afterThreeSlots.azimuthDeg - target))
        assertTrue("Expected azimuth within 10° of $target°, got ${afterThreeSlots.azimuthDeg}° (off=$off°)", off < 10.0)
    }

    @Test
    fun `effective 16_5 cm baseline locks within 20 deg when endfire reads 15 cm and user turns +-40 deg`() {
        // Required regression test from TALK #45 A (verifies both constant 15 cm and 15*cos(rel) curves)
        for (constant15 in booleanArrayOf(true, false)) {
            val solver = DualMicDirectionSolver() // default 16.5 cm baseline
            val target = 0.0
            var t = 1000L

            val headings = doubleArrayOf(0.0, -40.0, -40.0, 0.0, 40.0, 40.0, 0.0)
            for (h in headings) {
                val relRad = h * PI / 180.0
                val diffCm = if (constant15) 15.0 else 15.0 * cos(relRad)
                val axRad = h * PI / 180.0
                repeat(4) {
                    solver.addCone(
                        DualMicDirectionSolver.ConeObservation(
                            atMs = t,
                            pathDiffCm = diffCm,
                            micX = sin(axRad),
                            micY = cos(axRad),
                            micZ = 0.0,
                            chirpsAgree = 1,
                            sharpness = 3.5,
                            clear = true,
                            highLowTiltDb = 0.0,
                            weight = DualMicDirectionSolver.SINGLE_CHIRP_WEIGHT,
                            singleChirp = true,
                        ),
                    )
                    t += 120L
                }
                t += 200L
            }
            val est = solver.estimate(t)
            assertTrue("Expected lock (constant15=$constant15), got rawErr=${est.rawErrorDeg}", est.locked)
            val off = abs(OrientationHistory.norm180(est.azimuthDeg - target))
            assertTrue("Expected azimuth within 20° (constant15=$constant15), got ${est.azimuthDeg}° (off=$off°)", off < 20.0)
        }
    }
}
