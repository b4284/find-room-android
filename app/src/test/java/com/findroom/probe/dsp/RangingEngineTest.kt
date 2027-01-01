package com.findroom.probe.dsp

import com.findroom.probe.crypto.SecureRoom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class RangingEngineTest {
    private val rate = 96000

    private fun addShifted(dst: FloatArray, src: FloatArray, offsetSamples: Double, gain: Float) {
        val half = 8
        for (i in src.indices) {
            val pos = i + offsetSamples
            val base = pos.toInt()
            for (k in (base - half)..(base + half)) {
                if (k !in dst.indices) continue
                val u = pos - k
                val sinc = if (abs(u) < 1e-9) 1.0 else sin(PI * u) / (PI * u)
                val win = 0.5 + 0.5 * cos(PI * u / half)
                dst[k] += (gain * src[i] * sinc * win).toFloat()
            }
        }
    }

    @Test
    fun `CIR-gated direct-path TDOA ignores a 2_5x louder opposite-direction wall echo 2_5 ms later`() {
        val code = SecureRoom.deriveCode("AQIDBAUGBwgJCgsMDQ4PEA", "find-room sound|test|0", RangingEngine.CODE_BYTES)
        val (ownSig, otherSig) = RangingEngine.makeSignals(code)
        val ownTrain = RangingEngine.makeTrain(rate, ownSig)
        val otherTrain = RangingEngine.makeTrain(rate, otherSig)

        val totalLen = (1.50 * rate).toInt()
        val ch0 = FloatArray(totalLen) // top/back mic
        val ch1 = FloatArray(totalLen) // bottom mic

        val ownStart = (0.12 * rate)
        val trueGapSec = 0.685
        val otherStartCh0 = ownStart + trueGapSec * rate
        // True direct path: Ch0 hit first, Ch1 delayed by +28.4 samples (+10.19 cm at 96 kHz)
        val trueDirectLag = 28.4

        // S24 FE own train played on bottom speaker -> Ch1 earlier & louder, Ch0 delayed by 44 samples
        addShifted(ch1, ownTrain, ownStart, 0.80f)
        addShifted(ch0, ownTrain, ownStart + 44.0, 0.25f)

        // Direct path from iPhone
        addShifted(ch0, otherTrain, otherStartCh0, 0.08f)
        addShifted(ch1, otherTrain, otherStartCh0 + trueDirectLag, 0.08f)

        // Strong wall reflection arriving 2.5 ms (240 samples) LATER from the OPPOSITE side (-35 samples lag!)
        // AND 2.5x LOUDER than the direct path!
        val echoDelay = 0.0025 * rate
        val echoLag = -35.0
        addShifted(ch0, otherTrain, otherStartCh0 + echoDelay, 0.20f)
        addShifted(ch1, otherTrain, otherStartCh0 + echoDelay + echoLag, 0.20f)

        // Add white background noise
        val rng = Random(7)
        for (i in 0 until totalLen) {
            ch0[i] += ((rng.nextDouble() - 0.5) * 0.004).toFloat()
            ch1[i] += ((rng.nextDouble() - 0.5) * 0.004).toFloat()
        }

        val res = RangingEngine.analyzeStereoSlot(ch0, ch1, rate, ownSig, otherSig, mostSec = 1.2)
        assertNull("Should decode cleanly despite louder wall echo, got ${res.error}", res.error)
        assertNotNull(res.gapSec)
        assertEquals(trueGapSec, res.gapSec!!, 0.001) // < 1 ms (< 17 cm one-way)

        val tdoa = res.directTdoa
        assertNotNull(tdoa)
        // Must lock onto the +28.4 sample DIRECT PATH, NOT the -35 sample louder wall echo!
        assertEquals(trueDirectLag, tdoa!!.lagSamples, 1.5)
        assertTrue("Expected >=3 chirps agreeing, got ${tdoa.chirpsAgree}", tdoa.chirpsAgree >= 3)
        assertTrue("Expected strong sharpness, got ${tdoa.sharpness}", tdoa.sharpness > 4.0)
    }

    @Test
    fun `complex envelope TDOA stays immune to 180-degree mic cavity phase inversion`() {
        val code = SecureRoom.deriveCode("AQIDBAUGBwgJCgsMDQ4PEA", "find-room sound|phase|0", RangingEngine.CODE_BYTES)
        val (ownSig, otherSig) = RangingEngine.makeSignals(code)
        val ownTrain = RangingEngine.makeTrain(rate, ownSig)
        val otherTrain = RangingEngine.makeTrain(rate, otherSig)

        val totalLen = (1.50 * rate).toInt()
        val ch0 = FloatArray(totalLen)
        val ch1 = FloatArray(totalLen)

        val ownStart = 0.12 * rate
        val trueGapSec = 0.675
        val otherStart = ownStart + trueGapSec * rate
        val trueLag = -36.5 // Ch1 hit first by 36.5 samples

        addShifted(ch1, ownTrain, ownStart, 0.80f)
        addShifted(ch0, ownTrain, ownStart + 44.0, 0.25f)

        // Invert polarity (-0.12f on ch1 vs +0.12f on ch0) to simulate 180° carrier phase difference between mics!
        addShifted(ch0, otherTrain, otherStart, +0.12f)
        addShifted(ch1, otherTrain, otherStart + trueLag, -0.12f)

        val res = RangingEngine.analyzeStereoSlot(ch0, ch1, rate, ownSig, otherSig, mostSec = 1.2)
        assertNull(res.error)
        val tdoa = res.directTdoa
        assertNotNull(tdoa)
        assertEquals(trueLag, tdoa!!.lagSamples, 0.6)
        assertEquals("All 4 chirps must agree even with 180° phase flip", 4, tdoa.chirpsAgree)
    }

    @Test
    fun `responder hearFirst (first=false) detects peer slot 0 before loud own slot 1 with accurate gap and TDOA`() {
        val code = SecureRoom.deriveCode("AQIDBAUGBwgJCgsMDQ4PEA", "find-room sound|resp|0", RangingEngine.CODE_BYTES)
        val (peerSlot0Sig, ownSlot1Sig) = RangingEngine.makeSignals(code)
        val peerTrain = RangingEngine.makeTrain(rate, peerSlot0Sig)
        val ownTrain = RangingEngine.makeTrain(rate, ownSlot1Sig)

        val totalLen = (1.60 * rate).toInt()
        val ch0 = FloatArray(totalLen)
        val ch1 = FloatArray(totalLen)

        val peerStartCh0 = 0.18 * rate
        val trueGapSec = 0.682
        val ownStart = peerStartCh0 + trueGapSec * rate
        val trueLag = 24.5 // Ch0 (top mic) hit first by +24.5 samples (+8.79 cm)

        // Quiet peer burst arrives FIRST (slot 0)
        addShifted(ch0, peerTrain, peerStartCh0, 0.06f)
        addShifted(ch1, peerTrain, peerStartCh0 + trueLag, 0.06f)

        // Loud S24 FE own burst arrives SECOND (slot 1)
        addShifted(ch1, ownTrain, ownStart, 0.85f)
        addShifted(ch0, ownTrain, ownStart + 44.0, 0.25f)

        val rng = Random(42)
        for (i in 0 until totalLen) {
            ch0[i] += ((rng.nextDouble() - 0.5) * 0.003).toFloat()
            ch1[i] += ((rng.nextDouble() - 0.5) * 0.003).toFloat()
        }

        val res = RangingEngine.analyzeStereoSlot(
            ch0Top = ch0,
            ch1Bottom = ch1,
            sampleRate = rate,
            ownSignal = ownSlot1Sig,
            otherSignal = peerSlot0Sig,
            first = false,
        )
        assertNull("Expected clean hearFirst decode, got ${res.error}", res.error)
        assertNotNull(res.gapSec)
        assertEquals(trueGapSec, res.gapSec!!, 0.001)
        val tdoa = res.directTdoa
        assertNotNull(tdoa)
        assertEquals(trueLag, tdoa!!.lagSamples, 1.0)
        assertTrue("Expected >=3 chirps agreeing, got ${tdoa.chirpsAgree}", tdoa.chirpsAgree >= 3)
    }

    @Test
    fun `one-way ultra (15-19 kHz, 8 ms fade) detects arrival and direct-path TDOA in locked window despite wall echo`() {
        val code = SecureRoom.deriveCode("AQIDBAUGBwgJCgsMDQ4PEA", "find-room sound|ultra|0", RangingEngine.CODE_BYTES)
        val (sig0, _) = RangingEngine.makeSignals(code)
        val train = RangingEngine.makeTrain(rate, sig0, RangingEngine.Band.ULTRA)

        // Verify 8 ms fade on ultra vs 5 ms on v1: sample at 4 ms should be noticeably softer on ultra
        val v1Train = RangingEngine.makeTrain(rate, sig0, RangingEngine.Band.V1)
        val ms4 = (0.004 * rate).toInt()
        val rmsWindow = (0.001 * rate).toInt()
        var eUltra = 0.0
        var eV1 = 0.0
        for (i in (ms4 - rmsWindow)..(ms4 + rmsWindow)) {
            eUltra += train[i] * train[i]
            eV1 += v1Train[i] * v1Train[i]
        }
        assertTrue("Ultra 8 ms fade should ramp gentler at 4 ms than v1 5 ms fade", eUltra < eV1 * 0.7)

        // Simulate tight locked slice: 0.06s pre-pad + ±0.10s search + 0.47s train + 0.05s post-pad = 0.78 s
        val totalLen = (0.80 * rate).toInt()
        val ch0 = FloatArray(totalLen)
        val ch1 = FloatArray(totalLen)

        val arrivalCh0 = 0.16 * rate // right in the center of [0.06 .. 0.26 s]
        val trueLag = -31.2 // Ch1 hit first by 31.2 samples (-11.2 cm)

        // Direct path (no own burst at all!)
        addShifted(ch0, train, arrivalCh0, 0.07f)
        addShifted(ch1, train, arrivalCh0 + trueLag, 0.07f)

        // 2x louder opposite-direction wall echo 2.5 ms later
        val echoDelay = 0.0025 * rate
        addShifted(ch0, train, arrivalCh0 + echoDelay, 0.14f)
        addShifted(ch1, train, arrivalCh0 + echoDelay + 34.0, 0.14f)

        val rng = Random(99)
        for (i in 0 until totalLen) {
            ch0[i] += ((rng.nextDouble() - 0.5) * 0.003).toFloat()
            ch1[i] += ((rng.nextDouble() - 0.5) * 0.003).toFloat()
        }

        val res = RangingEngine.analyzeOneWaySlot(
            ch0Top = ch0,
            ch1Bottom = ch1,
            sampleRate = rate,
            signal = sig0,
            band = RangingEngine.Band.ULTRA,
            searchFromSample = (0.06 * rate).toInt(),
            searchToSample = (0.26 * rate).toInt(),
        )
        assertNull("Expected clean 15-19 kHz decode, got ${res.other.error}", res.other.error)
        assertNotNull(res.other.at)
        assertEquals(arrivalCh0, res.other.at!!, 0.002 * rate)
        val tdoa = res.directTdoa
        assertNotNull(tdoa)
        assertEquals(trueLag, tdoa!!.lagSamples, 1.8)
        assertTrue("Expected >=3 chirps agreeing at 15-19 kHz, got ${tdoa.chirpsAgree}", tdoa.chirpsAgree >= 3)
        assertTrue("Expected good sharpness at 15-19 kHz, got ${tdoa.sharpness}", tdoa.sharpness > 3.0)
    }

    @Test
    fun `one-way ultra (15-19 kHz) decodes cleanly while walking at 1_0 mps with Doppler compensation`() {
        val code = SecureRoom.deriveCode("AQIDBAUGBwgJCgsMDQ4PEA", "find-room sound|walk|1", RangingEngine.CODE_BYTES)
        val (_, sig1) = RangingEngine.makeSignals(code)
        val train = RangingEngine.makeTrain(rate, sig1, RangingEngine.Band.ULTRA)

        // Simulate walking away at v = +1.0 m/s -> time-dilation factor (1 + v/c)
        val speedMps = 1.0
        val stretch = 1.0 + speedMps / RangingEngine.SPEED
        val warpedLen = (train.size * stretch).toInt() + 2
        val warped = FloatArray(warpedLen) { i ->
            val src = i / stretch
            val idx = src.toInt()
            val frac = (src - idx).toFloat()
            if (idx + 1 < train.size) train[idx] * (1f - frac) + train[idx + 1] * frac else 0f
        }

        // Wide search slice (1.4 s)
        val totalLen = (1.40 * rate).toInt()
        val ch0 = FloatArray(totalLen)
        val ch1 = FloatArray(totalLen)
        val startPos = 0.42 * rate
        val trueLag = 26.0
        addShifted(ch0, warped, startPos, 0.08f)
        addShifted(ch1, warped, startPos + trueLag, 0.08f)

        val rng = Random(123)
        for (i in 0 until totalLen) {
            ch0[i] += ((rng.nextDouble() - 0.5) * 0.002).toFloat()
            ch1[i] += ((rng.nextDouble() - 0.5) * 0.002).toFloat()
        }

        val res = RangingEngine.analyzeOneWaySlot(
            ch0Top = ch0,
            ch1Bottom = ch1,
            sampleRate = rate,
            signal = sig1,
            band = RangingEngine.Band.ULTRA,
        )
        assertNull("Expected Doppler-compensated ultra decode while walking, got ${res.other.error}", res.other.error)
        assertEquals(speedMps, res.other.speedMps, 0.25)
        val tdoa = res.directTdoa
        assertNotNull(tdoa)
        assertEquals(trueLag, tdoa!!.lagSamples, 2.0)
        assertTrue("Expected >=3 chirps agreeing while walking, got ${tdoa.chirpsAgree}", tdoa.chirpsAgree >= 3)
    }

    @Test
    fun `CONTRACT section 5 test vectors match Web 1_6_0 byte-for-byte and to the microsecond`() {
        val roomKey = "AAECAwQFBgcICQoLDA0ODw"
        val relayId = "EBESExQVFhcYGRobHB0eHw"

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        val code0 = SecureRoom.deriveCode(roomKey, "find-room sound|$relayId|0", RangingEngine.CODE_BYTES)
        assertEquals("7818139c6b877fd4a3026a86cc", hex(code0))
        val (sig0, sig1) = RangingEngine.makeSignals(code0)

        val expected0 = listOf(0.000000 to true, 0.103762 to true, 0.228202 to false, 0.349373 to false)
        val expected1 = listOf(0.000000 to false, 0.133224 to false, 0.233602 to true, 0.354664 to true)
        for (k in 0 until RangingEngine.COUNT) {
            assertEquals("n=0 tone $k time", expected0[k].first, sig0[k].at, 1e-6)
            assertEquals("n=0 tone $k rising", expected0[k].second, sig0[k].rising)
            assertEquals("n=1 tone $k time", expected1[k].first, sig1[k].at, 1e-6)
            assertEquals("n=1 tone $k rising", expected1[k].second, sig1[k].rising)
        }

        val code1 = SecureRoom.deriveCode(roomKey, "find-room sound|$relayId|1", RangingEngine.CODE_BYTES)
        assertEquals("8d5c49173739e734eeb01efe08", hex(code1))
        val (sig2, sig3) = RangingEngine.makeSignals(code1)

        val expected2 = listOf(0.000000 to true, 0.114420 to false, 0.218047 to false, 0.327094 to true)
        val expected3 = listOf(0.000000 to false, 0.108270 to true, 0.235789 to true, 0.375481 to false)
        for (k in 0 until RangingEngine.COUNT) {
            assertEquals("n=2 tone $k time", expected2[k].first, sig2[k].at, 1e-6)
            assertEquals("n=2 tone $k rising", expected2[k].second, sig2[k].rising)
            assertEquals("n=3 tone $k time", expected3[k].first, sig3[k].at, 1e-6)
            assertEquals("n=3 tone $k rising", expected3[k].second, sig3[k].rising)
        }
    }

    @Test
    fun `symmetric direct-path window recovers +-18 cm endfire on both sides without boundary clipping`() {
        val code = SecureRoom.deriveCode("AQIDBAUGBwgJCgsMDQ4PEA", "find-room sound|clip|0", RangingEngine.CODE_BYTES)
        val (sig0, _) = RangingEngine.makeSignals(code)
        val v1Train = RangingEngine.makeTrain(rate, sig0, RangingEngine.Band.V1)
        val ultraTrain = RangingEngine.makeTrain(rate, sig0, RangingEngine.Band.ULTRA)

        val totalLen = (0.80 * rate).toInt()
        val start = 0.16 * rate

        // v1 (8 kHz BW): ±50 samples (±17.94 cm) recovered within ±2 samples (<0.8 cm) on both front & back
        for (trueLag in doubleArrayOf(50.0, -50.0)) {
            val ch0 = FloatArray(totalLen)
            val ch1 = FloatArray(totalLen)
            addShifted(ch0, v1Train, start, 0.08f)
            addShifted(ch1, v1Train, start + trueLag, 0.08f)
            val res = RangingEngine.measureDirectStereoTdoa(
                ch0Top = ch0,
                ch1Bottom = ch1,
                sampleRate = rate,
                signal = sig0,
                burstStartSample = start,
                band = RangingEngine.Band.V1,
            )
            assertNotNull(res)
            assertTrue("Expected v1 lag=$trueLag NOT clipped", !res!!.clipped)
            assertEquals("v1 lag=$trueLag", trueLag, res.lagSamples, 2.0)
        }

        // ultra (4 kHz BW): ±36 samples (±12.9 cm) within ±2 samples; ±50 samples (±17.94 cm) unclipped within ~3 cm
        for ((trueLag, tol) in listOf(36.0 to 2.0, -36.0 to 2.0, 50.0 to 9.0, -50.0 to 9.0)) {
            val ch0 = FloatArray(totalLen)
            val ch1 = FloatArray(totalLen)
            addShifted(ch0, ultraTrain, start, 0.08f)
            addShifted(ch1, ultraTrain, start + trueLag, 0.08f)
            val res = RangingEngine.measureDirectStereoTdoa(
                ch0Top = ch0,
                ch1Bottom = ch1,
                sampleRate = rate,
                signal = sig0,
                burstStartSample = start,
                band = RangingEngine.Band.ULTRA,
            )
            assertNotNull(res)
            assertTrue("Expected ultra lag=$trueLag NOT clipped", !res!!.clipped)
            assertEquals("ultra lag=$trueLag", trueLag, res.lagSamples, tol)
        }
    }

    @Test
    fun `symmetric direct-path window rejects 35 cm reflection when bottom mic direct path is 10 dB weaker`() {
        val code = SecureRoom.deriveCode("AQIDBAUGBwgJCgsMDQ4PEA", "find-room sound|symwin|0", RangingEngine.CODE_BYTES)
        val (sig0, _) = RangingEngine.makeSignals(code)
        val train = RangingEngine.makeTrain(rate, sig0, RangingEngine.Band.ULTRA)

        val totalLen = (0.80 * rate).toInt()
        val start = 0.16 * rate
        val trueDiffCm = 12.0
        val trueLagSmp = (trueDiffCm / 100.0 / RangingEngine.SPEED) * rate // +33.44 samples
        val reflOffsetSmp = (0.35 / RangingEngine.SPEED) * rate // +35 cm (+97.53 samples) later

        // Check both reflection strengths: equal to shadowed ch1 direct (0.0316) and equal to unobstructed ch0 (0.10)
        for (reflGain in floatArrayOf(0.0316f, 0.10f)) {
            val ch0 = FloatArray(totalLen)
            val ch1 = FloatArray(totalLen)

            // Top mic (ch0): unobstructed direct arrival at 0 dB ref (0.10)
            addShifted(ch0, train, start, 0.10f)
            // Bottom mic (ch1): direct arrival -10 dB weaker (0.0316) at +12 cm, PLUS reflection +35 cm later
            addShifted(ch1, train, start + trueLagSmp, 0.0316f)
            addShifted(ch1, train, start + reflOffsetSmp, reflGain)

            val rng = Random(2027)
            for (i in 0 until totalLen) {
                ch0[i] += ((rng.nextDouble() - 0.5) * 0.001).toFloat()
                ch1[i] += ((rng.nextDouble() - 0.5) * 0.001).toFloat()
            }

            val tdoa = RangingEngine.measureDirectStereoTdoa(
                ch0Top = ch0,
                ch1Bottom = ch1,
                sampleRate = rate,
                signal = sig0,
                burstStartSample = start,
                band = RangingEngine.Band.ULTRA,
            )
            assertNotNull(tdoa)
            val errCm = abs(tdoa!!.pathDiffCm - trueDiffCm)
            assertTrue(
                "Expected symmetric window error < 3 cm from +12 cm (reflGain=$reflGain), got ${tdoa.pathDiffCm} cm (err=$errCm cm, old=${tdoa.pathDiffOldCm} cm)",
                errCm < 3.0,
            )
            assertEquals("Expected 4 per-chirp diffs", 4, tdoa.chirpPathDiffsCm.size)
            assertEquals("Expected 81 envelope samples (-20..+60 cm)", 81, tdoa.ch0EnvCm.size)
            assertEquals("Expected 81 envelope samples (-20..+60 cm)", 81, tdoa.ch1EnvCm.size)
            assertNotNull("Expected legacy A/B comparison pathDiffOldCm", tdoa.pathDiffOldCm)
        }
    }

    @Test
    fun `measureSingleChirpStereoTdoa measures each individual ultra chirp accurately and ignores pure noise`() {
        val code = SecureRoom.deriveCode("AQIDBAUGBwgJCgsMDQ4PEA", "find-room sound|perchirp|0", RangingEngine.CODE_BYTES)
        val (sig0, _) = RangingEngine.makeSignals(code)
        val train = RangingEngine.makeTrain(rate, sig0, RangingEngine.Band.ULTRA)

        val totalLen = (0.75 * rate).toInt()
        val ch0 = FloatArray(totalLen)
        val ch1 = FloatArray(totalLen)
        val start = 0.14 * rate
        val trueDiffCm = 11.5
        val trueLagSmp = (trueDiffCm / 100.0 / RangingEngine.SPEED) * rate
        addShifted(ch0, train, start, 0.09f)
        addShifted(ch1, train, start + trueLagSmp, 0.09f)

        val rng = Random(42)
        for (i in 0 until totalLen) {
            ch0[i] += ((rng.nextDouble() - 0.5) * 0.002).toFloat()
            ch1[i] += ((rng.nextDouble() - 0.5) * 0.002).toFloat()
        }

        for (k in 0 until RangingEngine.COUNT) {
            val tone = sig0[k]
            val expStart = (start + tone.at * rate).toInt()
            val sliceFrom = expStart - (0.045 * rate).toInt()
            val sliceTo = expStart + (0.045 * rate).toInt() + (0.075 * rate).toInt()
            val res = RangingEngine.measureSingleChirpStereoTdoa(
                ch0Top = ch0.copyOfRange(sliceFrom, sliceTo),
                ch1Bottom = ch1.copyOfRange(sliceFrom, sliceTo),
                sampleRate = rate,
                chirpIndex = k,
                rising = tone.rising,
                band = RangingEngine.Band.ULTRA,
                searchFromSample = (0.010 * rate).toInt(),
                searchToSample = (0.080 * rate).toInt(),
            )
            assertNotNull("Chirp $k should decode cleanly", res)
            assertEquals("Chirp $k pathDiffCm", trueDiffCm, res!!.pathDiffCm, 2.0)
            assertTrue("Chirp $k sharpness should exceed 2.2, got ${res.sharpness}", res.sharpness >= 2.2)
            assertTrue("Chirp $k should not clip", !res.clipped)
        }

        // Pure noise must return null
        val n0 = FloatArray((0.18 * rate).toInt()) { ((rng.nextDouble() - 0.5) * 0.01).toFloat() }
        val n1 = FloatArray((0.18 * rate).toInt()) { ((rng.nextDouble() - 0.5) * 0.01).toFloat() }
        val noiseRes = RangingEngine.measureSingleChirpStereoTdoa(
            ch0Top = n0,
            ch1Bottom = n1,
            sampleRate = rate,
            chirpIndex = 0,
            rising = true,
            band = RangingEngine.Band.ULTRA,
            searchFromSample = (0.02 * rate).toInt(),
            searchToSample = (0.10 * rate).toInt(),
        )
        assertTrue("Noise should either return null or low sharpness", noiseRes == null || noiseRes.sharpness < 2.2)
    }
}
