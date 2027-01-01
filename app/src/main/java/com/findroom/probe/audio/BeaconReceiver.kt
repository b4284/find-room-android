package com.findroom.probe.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.util.Log
import com.findroom.probe.crypto.SecureRoom
import com.findroom.probe.dsp.RangingEngine
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Listen-only one-way acoustic beacon receiver (`mode: "beacon"`).
 *
 * - App emits ZERO sound (no AudioTrack!) and records `CAMCORDER` 96 kHz stereo dual-mic audio.
 * - Sends `{ kind: "relay", id, limit }` to drive Web's one-way speaker emitter at 0.67 s/slot
 *   (`slot = 0, 1, 2, ...`).
 * - Robust 3-state clock tracker ([ClockTracker]):
 *   1. `WIDE`: searches `[-0.85 s .. +1.35 s]` (expands to `[-1.20 s .. +1.80 s]` and drops stale
 *      base after 2 consecutive wide misses).
 *   2. `VERIFYING`: after hearing 1 slot in wide mode, checks the next slot within `±0.10 s` before
 *      promoting to `LOCKED` (eliminates adjacent-slot false locks!).
 *   3. `LOCKED`: searches `±0.10 s` around expected arrival; after 3 consecutive misses, returns to `WIDE`.
 */
class BeaconReceiver(
    private val roomKey: String,
    val band: RangingEngine.Band = RangingEngine.Band.V1,
    val relayId: String = SecureRoom.newRoomKey(),
    private val sendRelayMessage: (JSONObject) -> Unit,
    private val listener: Listener,
) {
    companion object {
        private const val TAG = "FindRoomBeacon"
        const val REC_RATE = 96000
        const val CLEAR_S = 0.20
        const val SLOT_S = RangingEngine.TRAIN_S + CLEAR_S // 0.67 s
        const val START_S = 0.15
        const val ASK_SLOTS = 12
        const val RING_SECONDS = 16
        const val LOCKED_HALF_S = 0.10
        const val MISSES_TO_UNLOCK = 3
        const val WIDE_MISSES_TO_DROP_BASE = 2
        const val WIDE_PRE_S = 0.85
        val WIDE_EARLY_POSTS_S = doubleArrayOf(0.55, 0.80)
        const val WIDE_POST_S = 1.35
        const val EXTRA_WIDE_PRE_S = 1.20
        const val EXTRA_WIDE_POST_S = 1.80
        private const val CHIRP_SEARCH_LOCKED_S = 0.040
        private const val CHIRP_SEARCH_VERIFY_S = 0.075
        private const val CHIRP_SEARCH_TIGHT_S = 0.025
        private const val CHIRP_POST_PAD_S = 0.025
        private const val SLICE_PRE_PAD_S = 0.06
        private const val SLICE_POST_PAD_S = 0.05

        fun plan(slot: Int): Double = slot * SLOT_S
    }

    /** Pure-Kotlin 3-state acquisition & tracking window planner for unit testing. */
    class ClockTracker(private val sampleRate: Int) {
        enum class State { WIDE, VERIFYING, LOCKED }

        data class SearchWindow(
            val state: State,
            val expectedFrame: Double,
            val searchStartFrame: Long,
            val searchEndFrame: Long,
        )

        var state: State = State.WIDE
            private set
        var lockedBaseFrame: Double? = null
            private set
        private var candidateBaseFrame: Double? = null
        private var lastKnownBaseFrame: Double? = null
        private var consecutiveLockedMisses: Int = 0
        private var consecutiveWideMisses: Int = 0

        fun windowFor(slot: Int, defaultStartFrame: Double): SearchWindow {
            val slotOffset = plan(slot) * sampleRate
            return when (state) {
                State.LOCKED -> {
                    val exp = lockedBaseFrame!! + slotOffset
                    val half = (LOCKED_HALF_S * sampleRate).toLong()
                    SearchWindow(State.LOCKED, exp, max(0L, exp.toLong() - half), exp.toLong() + half)
                }
                State.VERIFYING -> {
                    val exp = candidateBaseFrame!! + slotOffset
                    val half = (LOCKED_HALF_S * sampleRate).toLong()
                    SearchWindow(State.VERIFYING, exp, max(0L, exp.toLong() - half), exp.toLong() + half)
                }
                State.WIDE -> {
                    val base = lastKnownBaseFrame ?: defaultStartFrame
                    val exp = base + slotOffset
                    val extraWide = lastKnownBaseFrame == null && consecutiveWideMisses >= WIDE_MISSES_TO_DROP_BASE
                    val pre = ((if (extraWide) EXTRA_WIDE_PRE_S else WIDE_PRE_S) * sampleRate).toLong()
                    val post = ((if (extraWide) EXTRA_WIDE_POST_S else WIDE_POST_S) * sampleRate).toLong()
                    SearchWindow(State.WIDE, exp, max(0L, exp.toLong() - pre), exp.toLong() + post)
                }
            }
        }

        fun onHeard(slot: Int, absStartFrame: Double) {
            val newBase = absStartFrame - plan(slot) * sampleRate
            when (state) {
                State.WIDE -> {
                    // Require next slot to confirm within ±0.10 s before locking clock!
                    candidateBaseFrame = newBase
                    state = State.VERIFYING
                    consecutiveWideMisses = 0
                }
                State.VERIFYING -> {
                    val prev = candidateBaseFrame ?: newBase
                    val confirmed = prev * 0.3 + newBase * 0.7
                    lockedBaseFrame = confirmed
                    lastKnownBaseFrame = confirmed
                    candidateBaseFrame = null
                    consecutiveLockedMisses = 0
                    consecutiveWideMisses = 0
                    state = State.LOCKED
                }
                State.LOCKED -> {
                    val updated = (lockedBaseFrame ?: newBase) * 0.3 + newBase * 0.7
                    lockedBaseFrame = updated
                    lastKnownBaseFrame = updated
                    consecutiveLockedMisses = 0
                    consecutiveWideMisses = 0
                }
            }
        }

        fun onMissed() {
            when (state) {
                State.VERIFYING -> {
                    // Candidate failed verification -> likely adjacent-slot false match; discard & return to WIDE
                    candidateBaseFrame = null
                    state = State.WIDE
                    consecutiveWideMisses++
                    if (consecutiveWideMisses >= WIDE_MISSES_TO_DROP_BASE) {
                        lastKnownBaseFrame = null
                    }
                }
                State.LOCKED -> {
                    consecutiveLockedMisses++
                    if (consecutiveLockedMisses >= MISSES_TO_UNLOCK) {
                        lockedBaseFrame = null
                        consecutiveLockedMisses = 0
                        consecutiveWideMisses = 0
                        state = State.WIDE
                    }
                }
                State.WIDE -> {
                    consecutiveWideMisses++
                    if (consecutiveWideMisses >= WIDE_MISSES_TO_DROP_BASE) {
                        lastKnownBaseFrame = null
                    }
                }
            }
        }
    }

    data class ChirpEvent(
        val slot: Int,
        val chirpIndex: Int,
        val atNano: Long,
        val band: RangingEngine.Band,
        val searchState: ClockTracker.State,
        val tdoa: RangingEngine.SingleChirpTdoa,
    )

    data class SlotEvent(
        val slot: Int,
        val atNano: Long,
        val band: RangingEngine.Band,
        val heard: Boolean,
        val searchState: ClockTracker.State,
        val estSlot0Ms: Double?,
        val tdoa: RangingEngine.DirectTdoa?,
        val clear: Boolean,
        val snrDb: Int,
        val speedMps: Double,
        val error: String?,
        val streamedPerChirp: Boolean = false,
        val chirpSharpnesses: DoubleArray = DoubleArray(0),
        val earlyWideHit: Boolean = false,
    )

    interface Listener {
        fun onChirpResult(event: ChirpEvent) {}
        fun onSlotResult(event: SlotEvent)
        fun onStatus(text: String)
        fun onError(text: String)
    }

    private val running = AtomicBoolean(false)
    @Volatile private var limit = 0

    // 16-second stereo ring buffer (Ch0 = top/back, Ch1 = bottom)
    private val ringCapacity = REC_RATE * RING_SECONDS
    private val ringCh0 = FloatArray(ringCapacity)
    private val ringCh1 = FloatArray(ringCapacity)
    @Volatile private var totalRecordedFrames = 0L
    @Volatile private var anchorFrame = 0L
    @Volatile private var anchorNano = 0L
    @Volatile private var startNano = 0L
    @Volatile private var activeRecRate = REC_RATE

    private val signalCache = ConcurrentHashMap<Int, Pair<List<RangingEngine.Tone>, List<RangingEngine.Tone>>>()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var renewTask: ScheduledFuture<*>? = null
    private var recordThread: Thread? = null
    private var analyzeThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false

        val recorder = openStereoRecorder(REC_RATE) ?: openStereoRecorder(48000)
        if (recorder == null) {
            running.set(false)
            listener.onError("無法開啟雙麥立體聲錄音（CAMCORDER）")
            return false
        }
        activeRecRate = recorder.sampleRate
        listener.onStatus("單向雙麥收音已啟動（${band.label} · ${activeRecRate / 1000} kHz）")

        val now = System.nanoTime()
        anchorNano = now
        anchorFrame = 0L
        startNano = now + (START_S * 1_000_000_000.0).toLong()

        // Drive Web's one-way emitter (`limit = 24` initially, renew +12 every ~8 s)
        limit = ASK_SLOTS
        sendAsk()
        renewTask = scheduler.scheduleWithFixedDelay(
            ::sendAsk,
            (ASK_SLOTS * SLOT_S * 1000.0).toLong(),
            (ASK_SLOTS * SLOT_S * 1000.0).toLong(),
            TimeUnit.MILLISECONDS,
        )

        recordThread = Thread({ runRecorder(recorder) }, "BeaconRecord").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        analyzeThread = Thread({ runAnalyzer() }, "BeaconAnalyze").apply { start() }
        return true
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        renewTask?.cancel(false)
        scheduler.shutdownNow()
        val cur = Thread.currentThread()
        if (cur !== recordThread) recordThread?.join(500)
        if (cur !== analyzeThread) analyzeThread?.join(700)
        recordThread = null
        analyzeThread = null
    }

    private fun sendAsk() {
        if (!running.get()) return
        limit += ASK_SLOTS
        sendRelayMessage(
            JSONObject().apply {
                put("kind", "relay")
                put("id", relayId)
                put("limit", limit)
            },
        )
    }

    @SuppressLint("MissingPermission")
    private fun openStereoRecorder(rate: Int): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        val rec = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuf * 4, rate / 2 * 4))
                .build()
        }.getOrNull() ?: return null
        if (rec.state != AudioRecord.STATE_INITIALIZED || rec.channelCount < 2) {
            rec.release()
            return null
        }
        return rec
    }

    private fun runRecorder(recorder: AudioRecord) {
        val chunkFrames = 2048
        val pcm = ShortArray(chunkFrames * 2)
        val ts = AudioTimestamp()
        val scale = 1.0f / 32768.0f
        try {
            recorder.startRecording()
            while (running.get()) {
                val n = recorder.read(pcm, 0, pcm.size)
                if (n <= 0) continue
                val frames = n / 2
                var pos = totalRecordedFrames
                for (i in 0 until frames) {
                    val idx = ((pos + i) % ringCapacity).toInt()
                    ringCh0[idx] = pcm[i * 2] * scale
                    ringCh1[idx] = pcm[i * 2 + 1] * scale
                }
                pos += frames
                totalRecordedFrames = pos
                if (recorder.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && ts.framePosition > 0) {
                    anchorFrame = ts.framePosition
                    anchorNano = ts.nanoTime
                } else {
                    anchorFrame = pos
                    anchorNano = System.nanoTime()
                }
            }
        } catch (e: Exception) {
            if (running.get()) listener.onError("錄音中斷：${e.message}")
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private fun runAnalyzer() {
        val rate = activeRecRate
        val trainFrames = (RangingEngine.TRAIN_S * rate).toLong()
        val chirpFrames = (RangingEngine.SWEEP_S * rate).toLong()
        val prePadFrames = (SLICE_PRE_PAD_S * rate).toLong()
        val postPadFrames = (SLICE_POST_PAD_S * rate).toLong()
        val chirpPostPadFrames = (CHIRP_POST_PAD_S * rate).toLong()
        val tracker = ClockTracker(rate)

        var slot = 0
        while (running.get() && slot < limit) {
            val defaultStartFrame = nanoToFrame(startNano, rate).toDouble()
            val win = tracker.windowFor(slot, defaultStartFrame)
            val sig = signalForSlot(slot)
            val sliceStartFrame = max(0L, win.searchStartFrame - prePadFrames)

            var earlyRes: RangingEngine.OneWaySlotResult? = null
            var earlySliceStart = sliceStartFrame
            var earlyWideHit = false
            val streamedPerChirp = (win.state == ClockTracker.State.VERIFYING || win.state == ClockTracker.State.LOCKED)
            val chirpSharpList = mutableListOf<Double>()

            // #45 B: In WIDE state, try staged early passes at +0.55 s and +0.80 s before waiting
            // until +1.35 s / +1.80 s; stop immediately on first hit.
            if (win.state == ClockTracker.State.WIDE) {
                for (earlyPostS in WIDE_EARLY_POSTS_S) {
                    val earlySearchEnd = min(win.searchEndFrame, win.expectedFrame.toLong() + (earlyPostS * rate).toLong())
                    val earlyEndFrame = earlySearchEnd + trainFrames + postPadFrames
                    if (earlySearchEnd >= win.searchEndFrame) break
                    if (!waitRecorded(earlyEndFrame, rate)) break
                    if (totalRecordedFrames - sliceStartFrame < ringCapacity - rate / 4) {
                        val (eCh0, eCh1) = copyStereoSlice(sliceStartFrame, earlyEndFrame)
                        val eLocalFrom = (win.searchStartFrame - sliceStartFrame).toInt()
                        val eLocalTo = (earlySearchEnd - sliceStartFrame).toInt()
                        val cand = RangingEngine.analyzeOneWaySlot(
                            ch0Top = eCh0,
                            ch1Bottom = eCh1,
                            sampleRate = rate,
                            signal = sig,
                            band = band,
                            searchFromSample = eLocalFrom,
                            searchToSample = eLocalTo,
                        )
                        if (cand.other.error == null && cand.other.at != null) {
                            earlyRes = cand
                            earlySliceStart = sliceStartFrame
                            earlyWideHit = true
                            break
                        }
                    }
                }
                if (!running.get()) break
            } else if (streamedPerChirp) {
                // #42 A: In VERIFYING & LOCKED, analyze each of the 4 chirps right as it finishes (~0.25 s latency!)
                var runningSlotStart = win.expectedFrame
                var narrowed = false
                for (k in 0 until RangingEngine.COUNT) {
                    if (!running.get()) break
                    val tone = sig[k]
                    val halfS = when {
                        narrowed -> CHIRP_SEARCH_TIGHT_S
                        win.state == ClockTracker.State.LOCKED -> CHIRP_SEARCH_LOCKED_S
                        else -> CHIRP_SEARCH_VERIFY_S
                    }
                    val halfFrames = (halfS * rate).toLong()
                    val expChirpStart = (runningSlotStart + tone.at * rate).toLong()
                    val cSearchFrom = max(0L, expChirpStart - halfFrames)
                    val cSearchTo = expChirpStart + halfFrames
                    val cSliceStart = max(0L, cSearchFrom - (0.015 * rate).toLong())
                    val cSliceEnd = cSearchTo + chirpFrames + chirpPostPadFrames
                    if (!waitRecorded(cSliceEnd, rate)) break
                    if (totalRecordedFrames - cSliceStart >= ringCapacity - rate / 4) continue

                    val (c0, c1) = copyStereoSlice(cSliceStart, cSliceEnd)
                    val chirpTdoa = RangingEngine.measureSingleChirpStereoTdoa(
                        ch0Top = c0,
                        ch1Bottom = c1,
                        sampleRate = rate,
                        chirpIndex = k,
                        rising = tone.rising,
                        band = band,
                        searchFromSample = (cSearchFrom - cSliceStart).toInt(),
                        searchToSample = (cSearchTo - cSliceStart).toInt(),
                    )
                    if (chirpTdoa != null) {
                        chirpSharpList += chirpTdoa.sharpness
                        val absChirpStart = cSliceStart + chirpTdoa.arrivalSample
                        if (chirpTdoa.sharpness >= 2.2 && chirpTdoa.snrDb >= 14) {
                            runningSlotStart = absChirpStart - tone.at * rate
                            narrowed = true
                        }
                        val chirpMidNano = frameToNano(absChirpStart + 0.5 * RangingEngine.SWEEP_S * rate, rate)
                        listener.onChirpResult(
                            ChirpEvent(
                                slot = slot,
                                chirpIndex = k,
                                atNano = chirpMidNano,
                                band = band,
                                searchState = win.state,
                                tdoa = chirpTdoa,
                            ),
                        )
                    }
                }
                if (!running.get()) break
            }

            val res: RangingEngine.OneWaySlotResult
            val usedSliceStart: Long
            if (earlyRes != null) {
                res = earlyRes
                usedSliceStart = earlySliceStart
            } else {
                val sliceEndFrame = win.searchEndFrame + trainFrames + postPadFrames
                if (!waitRecorded(sliceEndFrame, rate)) break
                if (totalRecordedFrames - sliceStartFrame >= ringCapacity - rate / 4) {
                    tracker.onMissed()
                    listener.onSlotResult(
                        SlotEvent(slot, System.nanoTime(), band, false, win.state, null, null, false, 0, 0.0, "slow", streamedPerChirp, chirpSharpList.toDoubleArray()),
                    )
                    slot++
                    continue
                }
                val (ch0, ch1) = copyStereoSlice(sliceStartFrame, sliceEndFrame)
                val localFrom = (win.searchStartFrame - sliceStartFrame).toInt()
                val localTo = (win.searchEndFrame - sliceStartFrame).toInt()
                res = RangingEngine.analyzeOneWaySlot(
                    ch0Top = ch0,
                    ch1Bottom = ch1,
                    sampleRate = rate,
                    signal = sig,
                    band = band,
                    searchFromSample = localFrom,
                    searchToSample = localTo,
                )
                usedSliceStart = sliceStartFrame
            }
            if (!running.get()) break

            val otherAt = res.other.at
            if (res.other.error == null && otherAt != null) {
                val absStartFrame = usedSliceStart + otherAt
                tracker.onHeard(slot, absStartFrame)

                val estSlot0Ms = ((absStartFrame - plan(slot) * rate) - defaultStartFrame) * 1000.0 / rate
                val burstMidNano = frameToNano(absStartFrame + 0.5 * RangingEngine.TRAIN_S * rate, rate)
                listener.onSlotResult(
                    SlotEvent(
                        slot = slot,
                        atNano = burstMidNano,
                        band = band,
                        heard = true,
                        searchState = win.state,
                        estSlot0Ms = estSlot0Ms,
                        tdoa = res.directTdoa,
                        clear = res.other.clear,
                        snrDb = res.other.snrDb,
                        speedMps = res.other.speedMps,
                        error = null,
                        streamedPerChirp = streamedPerChirp,
                        chirpSharpnesses = chirpSharpList.toDoubleArray(),
                        earlyWideHit = earlyWideHit,
                    ),
                )
                Log.d(
                    TAG,
                    "band=${band.wireName} slot=$slot state=${win.state}->${tracker.state} HEARD${if (earlyWideHit) "(early)" else ""} s0=${"%.0f".format(estSlot0Ms)}ms snr=${res.other.snrDb}dB spd=${res.other.speedMps} tdoa=${res.directTdoa?.pathDiffCm}cm(${res.directTdoa?.chirpsAgree}/4)",
                )
            } else {
                tracker.onMissed()
                listener.onSlotResult(
                    SlotEvent(
                        slot = slot,
                        atNano = System.nanoTime(),
                        band = band,
                        heard = false,
                        searchState = win.state,
                        estSlot0Ms = null,
                        tdoa = null,
                        clear = false,
                        snrDb = res.other.snrDb,
                        speedMps = res.other.speedMps,
                        error = "other${res.other.error ?: ""}",
                        streamedPerChirp = streamedPerChirp,
                        chirpSharpnesses = chirpSharpList.toDoubleArray(),
                    ),
                )
                Log.d(
                    TAG,
                    "band=${band.wireName} slot=$slot state=${win.state}->${tracker.state} MISS snr=${res.other.snrDb}dB err=other${res.other.error ?: ""}",
                )
            }
            slot++
        }
    }

    private fun waitRecorded(targetFrame: Long, rate: Int): Boolean {
        while (running.get() && totalRecordedFrames < targetFrame) {
            val remFrames = targetFrame - totalRecordedFrames
            val remMs = (remFrames * 1000L) / rate
            Thread.sleep(remMs.coerceIn(10L, 50L))
        }
        return running.get()
    }

    private fun signalForSlot(slot: Int): List<RangingEngine.Tone> {
        val pairIdx = slot shr 1
        val pair = signalCache.computeIfAbsent(pairIdx) { n ->
            val code = SecureRoom.deriveCode(roomKey, "find-room sound|$relayId|$n", RangingEngine.CODE_BYTES)
            RangingEngine.makeSignals(code)
        }
        signalCache.remove(pairIdx - 12)
        return if (slot % 2 == 0) pair.first else pair.second
    }

    private fun copyStereoSlice(fromFrame: Long, toFrame: Long): Pair<FloatArray, FloatArray> {
        val len = max(0, (toFrame - fromFrame).toInt())
        val ch0 = FloatArray(len)
        val ch1 = FloatArray(len)
        for (i in 0 until len) {
            val idx = ((fromFrame + i) % ringCapacity).toInt()
            ch0[i] = ringCh0[idx]
            ch1[i] = ringCh1[idx]
        }
        return ch0 to ch1
    }

    private fun nanoToFrame(nano: Long, rate: Int): Long =
        anchorFrame + ((nano - anchorNano).toDouble() / 1_000_000_000.0 * rate).toLong()

    private fun frameToNano(frame: Double, rate: Int): Long =
        anchorNano + ((frame - anchorFrame) / rate * 1_000_000_000.0).toLong()
}
