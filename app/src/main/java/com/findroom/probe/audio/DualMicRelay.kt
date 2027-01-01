package com.findroom.probe.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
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
import kotlin.math.roundToInt

/**
 * Native S24 FE SoundRelay interoperable with find-room web's `public/sound-relay.js`
 * in BOTH roles:
 *  - `mine = 0` (Initiator / SEEK): plays even slots (0, 2, 4...), sends `relay` renewals,
 *    receives peer `gap` messages to compute BeepBeep distance, and emits immediate 96 kHz dual-mic TDOA.
 *  - `mine = 1` (Responder / HELP): joins peer's `relay` schedule, plays odd slots (1, 3, 5...) with
 *    `hearFirst()` + `shift` clock alignment, sends `gap` messages back to peer, AND emits immediate
 *    96 kHz dual-mic TDOA so the Android App still computes and displays the 360° direction arrow!
 *
 * Key native upgrades over web:
 *  - Records in `CAMCORDER` @ 96,000 Hz stereo (verified true ~18 cm dual-mic on S24 FE: Ch0=top/back, Ch1=bottom).
 *  - Plays chirps on RIGHT speaker ONLY (bottom main speaker, 48 kHz) to eliminate dual-speaker comb filtering.
 *  - Waveform and slot schedule remain 100% aligned with Web PR #7 (`2-10 kHz`, `SLOT_S = 0.67 s`, `FIRST_REST_S = 0.3 s`).
 */
class DualMicRelay(
    private val roomKey: String,
    val mine: Int = 0,
    val relayId: String = SecureRoom.newRoomKey(),
    private val incomingLateSec: Double = 0.0,
    private val incomingLimit: Int = 0,
    private val sendRelayMessage: (JSONObject) -> Unit,
    private val listener: Listener,
) {
    companion object {
        private const val TAG = "FindRoomRelay"
        const val REC_RATE = 96000
        const val PLAY_RATE = 48000
        const val CLEAR_S = 0.2
        const val SLOT_S = RangingEngine.TRAIN_S + CLEAR_S // 0.67 s
        const val FIRST_REST_S = 0.3
        const val START_S = 0.15
        const val ASK_SLOTS = 12
        const val RING_SECONDS = 16
        const val MAX_METERS = 60.0
        private const val BEFORE_S = 0.10
        private const val AFTER_S = 0.08
        private const val WIDE_S = 0.35
        private const val EARLY_S = 1.0
        private const val PLAY_LATENCY_EST_S = 0.06

        fun plan(slot: Int): Double = slot * SLOT_S + if (slot >= 2) FIRST_REST_S else 0.0

        /** Format `{ kind: "gap", id, n, mine }` matching `public/sound-link.js` `brief()`. */
        fun buildGapBody(
            relayId: String,
            pairIndex: Int,
            gapSec: Double?,
            error: String?,
            ownSnrDb: Int?,
            otherClear: Boolean?,
            otherRiseMs: Double?,
            otherSnrDb: Int?,
            otherSpeedMps: Double?,
        ): JSONObject {
            val mineObj = JSONObject().apply {
                if (error == null && gapSec != null && gapSec.isFinite()) put("gap", gapSec)
                if (error != null) put("error", error)
                if (ownSnrDb != null) put("own", ownSnrDb)
                if (otherClear != null && otherRiseMs != null && otherSnrDb != null) {
                    put(
                        "other",
                        JSONObject().apply {
                            put("clear", otherClear)
                            put("rise", otherRiseMs)
                            put("snr", otherSnrDb)
                            if (otherSpeedMps != null && otherSpeedMps != 0.0) put("speed", otherSpeedMps)
                        },
                    )
                }
            }
            return JSONObject().apply {
                put("kind", "gap")
                put("id", relayId)
                put("n", pairIndex)
                put("mine", mineObj)
            }
        }

        /** Build a silent pause packet (`limit: 0`) that stops Web's active SoundRelay while keeping AudioContext warm. */
        fun buildSilentPauseBody(pauseId: String): JSONObject =
            JSONObject().apply {
                put("kind", "relay")
                put("id", pauseId)
                put("late", 0)
                put("limit", 0)
            }
    }

    data class LocalGap(
        val gapSec: Double?,
        val error: String?,
        val ownSnrDb: Int?,
        val clear: Boolean,
        val riseMs: Double,
        val otherSnrDb: Int?,
        val otherSpeedMps: Double?,
    )

    data class PeerGap(
        val gapSec: Double?,
        val error: String?,
        val clear: Boolean,
        val riseMs: Double,
    )

    data class PairDistanceEvent(
        val pairIndex: Int,
        val atNano: Long,
        val meters: Double?,
        val blocked: Boolean,
        val aroundMeters: Double?,
        val error: String?,
        val mineGap: Double?,
        val theirsGap: Double?,
    )

    data class TdoaEvent(
        val slot: Int,
        val atNano: Long,
        val tdoa: RangingEngine.DirectTdoa,
        val clear: Boolean,
        val snrDb: Int,
        val speedMps: Double,
    )

    interface Listener {
        fun onTdoa(event: TdoaEvent)
        fun onPairDistance(event: PairDistanceEvent)
        fun onStatus(text: String)
        fun onError(text: String)
        fun onFinished() {}
    }

    private data class SentSlot(val playNano: Long, val shiftSec: Double)

    private val running = AtomicBoolean(false)
    @Volatile private var limit = 0
    @Volatile private var shiftSec = 0.0

    // 16-second stereo ring buffer (Ch0 = top/back, Ch1 = bottom)
    private val ringCapacity = REC_RATE * RING_SECONDS
    private val ringCh0 = FloatArray(ringCapacity)
    private val ringCh1 = FloatArray(ringCapacity)
    @Volatile private var totalRecordedFrames = 0L
    @Volatile private var anchorFrame = 0L
    @Volatile private var anchorNano = 0L

    private val sentTimes = ConcurrentHashMap<Int, SentSlot>() // slot -> (playNano, shiftSec)
    private val waitingLocal = ConcurrentHashMap<Int, Pair<LocalGap, Long>>() // pair n -> (mine, atNano)
    private val earlyPeer = ConcurrentHashMap<Int, PeerGap>() // pair n -> theirs (arrived early)
    private val signalCache = ConcurrentHashMap<Int, Pair<List<RangingEngine.Tone>, List<RangingEngine.Tone>>>()

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var renewTask: ScheduledFuture<*>? = null
    private var recordThread: Thread? = null
    private var playThread: Thread? = null
    private var analyzeThread: Thread? = null

    @Volatile private var startNano = 0L
    @Volatile private var activeRecRate = REC_RATE

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        require(mine == 0 || mine == 1) { "mine must be 0 or 1" }
        if (!running.compareAndSet(false, true)) return false

        val initNano = System.nanoTime()

        // Try 96 kHz CAMCORDER first (verified true ~18 cm dual-mic on S24 FE), fallback to 48 kHz CAMCORDER
        val recorder = openStereoRecorder(REC_RATE) ?: openStereoRecorder(48000)
        if (recorder == null) {
            running.set(false)
            listener.onError("無法開啟雙麥立體聲錄音（CAMCORDER）")
            return false
        }
        activeRecRate = recorder.sampleRate
        val roleTag = if (mine == 0) "主動" else "回應"
        listener.onStatus("雙麥錄音已啟動（$roleTag · CAMCORDER ${activeRecRate / 1000} kHz）")

        val now = System.nanoTime()
        anchorNano = now
        anchorFrame = 0L
        shiftSec = 0.0

        if (mine == 0) {
            startNano = now + (START_S * 1_000_000_000L).toLong()
            // Tell peer web to join this relay schedule and renew every ~8 s
            limit = ASK_SLOTS
            sendAsk()
            renewTask = scheduler.scheduleWithFixedDelay(
                ::sendAsk,
                (ASK_SLOTS * SLOT_S * 1000.0).toLong(),
                (ASK_SLOTS * SLOT_S * 1000.0).toLong(),
                TimeUnit.MILLISECONDS,
            )
        } else {
            val waitSec = incomingLateSec.coerceIn(0.0, 1.0) - PLAY_LATENCY_EST_S
            startNano = initNano + (waitSec * 1_000_000_000.0).toLong()
            limit = min(incomingLimit.coerceAtLeast(0), 4 * ASK_SLOTS)
        }

        recordThread = Thread({ runRecorder(recorder) }, "DualMicRecord").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        playThread = Thread({ runPlayer() }, "DualMicPlay").apply { start() }
        analyzeThread = Thread({ runAnalyzer() }, "DualMicAnalyze").apply { start() }
        return true
    }

    /** Extend responder limit when peer sends a renewal `relay` packet with the same `relayId`. */
    fun extendLimit(newLimit: Int) {
        if (mine != 1 || !running.get()) return
        limit = max(limit, min(newLimit, limit + 4 * ASK_SLOTS))
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        renewTask?.cancel(false)
        scheduler.shutdownNow()
        val cur = Thread.currentThread()
        if (cur !== recordThread) recordThread?.join(500)
        if (cur !== playThread) playThread?.join(500)
        if (cur !== analyzeThread) analyzeThread?.join(700)
        recordThread = null
        playThread = null
        analyzeThread = null
    }

    /** Feed an incoming `{ kind: "gap", id, n, mine }` message from peer (initiator / `mine = 0` only). */
    fun onPeerGapMessage(body: JSONObject) {
        if (mine != 0 || !running.get()) return
        if (body.optString("id") != relayId) return
        val n = body.optInt("n", -1)
        if (n < 0) return
        val mineObj = body.optJSONObject("mine") ?: return
        val err = if (mineObj.has("error") && !mineObj.isNull("error")) mineObj.optString("error") else null
        val gap = if (mineObj.has("gap") && !mineObj.isNull("gap")) {
            mineObj.optDouble("gap", Double.NaN).takeIf { it.isFinite() }
        } else {
            null
        }
        val other = mineObj.optJSONObject("other")
        val peerGap = PeerGap(
            gapSec = gap,
            error = err,
            clear = other?.optBoolean("clear", true) ?: true,
            riseMs = other?.optDouble("rise", 0.0)?.takeIf { it.isFinite() } ?: 0.0,
        )
        val local = waitingLocal.remove(n)
        if (local != null) {
            combineAndEmit(n, local.first, peerGap, local.second)
        } else if (n < limit + ASK_SLOTS) {
            earlyPeer[n] = peerGap
        }
    }

    private fun sendAsk() {
        if (!running.get()) return
        limit += ASK_SLOTS
        sendRelayMessage(
            JSONObject().apply {
                put("kind", "relay")
                put("id", relayId)
                put("late", START_S + PLAY_LATENCY_EST_S)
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

    private fun runPlayer() {
        var slot = mine
        while (running.get() && slot < limit) {
            val sig = signalForSlot(slot)
            val train = RangingEngine.makeTrain(PLAY_RATE, sig)
            // Stereo PCM16 with RIGHT CHANNEL ONLY = S24 FE bottom main speaker (no dual-speaker comb filtering!)
            val stereoPcm = ShortArray(train.size * 2)
            for (i in train.indices) {
                stereoPcm[i * 2] = 0 // Left (earpiece) silent
                stereoPcm[i * 2 + 1] = (train[i] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            }

            while (running.get()) {
                val targetNano = startNano + ((plan(slot) + shiftSec) * 1_000_000_000.0).toLong()
                val remMs = (targetNano - System.nanoTime()) / 1_000_000L
                if (remMs <= 2L) break
                Thread.sleep(min(remMs - 1L, 35L))
            }
            if (!running.get()) break

            val usedShift = shiftSec
            val actualPlayNano = System.nanoTime()
            sentTimes[slot] = SentSlot(actualPlayNano, usedShift)
            sentTimes.remove(slot - 16)
            playStaticStereo(stereoPcm)
            slot += 2
        }
    }

    private fun playStaticStereo(stereoPcm: ShortArray) {
        val minPlay = AudioTrack.getMinBufferSize(PLAY_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(PLAY_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minPlay, stereoPcm.size * 2))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.getOrNull() ?: return
        try {
            track.write(stereoPcm, 0, stereoPcm.size)
            track.play()
            val waitMs = ((RangingEngine.TRAIN_S + 0.12) * 1000.0).toLong()
            val end = System.nanoTime() + waitMs * 1_000_000L
            while (running.get() && System.nanoTime() < end) Thread.sleep(20)
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    private data class PrevPeer(
        val otherFrame: Double?,
        val error: String?,
        val clear: Boolean,
        val riseMs: Double,
        val snrDb: Int?,
        val speedMps: Double?,
    )

    private fun runAnalyzer() {
        val rate = activeRecRate
        var loopSec: Double? = null
        var lastGapSec: Double? = null
        var before: PrevPeer? = null

        // Responder (mine = 1): analyze pair 0 (peer's slot 0 -> our slot 1) first for initial clock alignment
        if (mine == 1 && limit > 1) {
            loopSec = hearFirst(rate)
            if (!running.get()) return
        }

        var slot = mine
        while (running.get() && slot < limit) {
            val sent = waitSent(slot) ?: break
            val apartSec = plan(slot + 1) - plan(slot)
            val mostSec = plan(slot + 2) - plan(slot) - RangingEngine.TRAIN_S - 0.02
            val known = loopSec != null && lastGapSec != null
            val estOwnNano = sent.playNano + ((loopSec ?: PLAY_LATENCY_EST_S) * 1_000_000_000.0).toLong()
            val margin = if (loopSec == null) WIDE_S else 0.0
            val fromSec = -BEFORE_S - margin
            val toSec = RangingEngine.TRAIN_S + (if (known) min(mostSec, lastGapSec!! + AFTER_S) else mostSec) + margin

            val fromNano = estOwnNano + (fromSec * 1_000_000_000.0).toLong()
            val toNano = estOwnNano + (toSec * 1_000_000_000.0).toLong()
            val targetFrame = nanoToFrame(toNano, rate)

            if (!waitRecorded(targetFrame, rate)) break

            val startFrame = max(0L, nanoToFrame(fromNano, rate))
            val endFrame = min(totalRecordedFrames, targetFrame)
            if (totalRecordedFrames - startFrame >= ringCapacity - rate / 4) {
                if (before != null) reportPair(slot - 1, LocalGap(null, "slow", null, false, 0.0, null, null), sent.playNano)
                reportPair(slot, LocalGap(null, "slow", null, false, 0.0, null, null), sent.playNano)
                before = PrevPeer(null, "slow", false, 0.0, null, null)
                slot += 2
                continue
            }

            val (ch0, ch1) = copyStereoSlice(startFrame, endFrame)
            val ownSig = signalForSlot(slot)
            val otherSig = signalForSlot(slot + 1)

            val res = RangingEngine.analyzeStereoSlot(
                ch0Top = ch0,
                ch1Bottom = ch1,
                sampleRate = rate,
                ownSignal = ownSig,
                otherSignal = otherSig,
                first = true,
                mostSec = mostSec,
            )
            if (!running.get()) break

            val ownAbsFrame = res.own.at?.let { startFrame + it }
            loopSec = ownAbsFrame?.let { (frameToNano(it, rate) - sent.playNano) / 1_000_000_000.0 }
            lastGapSec = res.gapSec

            // Clock discipline when responding to Web (exact match to public/sound-relay.js)
            if (mine == 1 && res.gapSec != null) {
                shiftSec = sent.shiftSec + res.gapSec - apartSec
            }

            // 1) IMMEDIATELY emit Dual-Mic Direct-Path TDOA (0 ms WebSocket wait, BOTH mine=0 and mine=1!)
            val tdoa = res.directTdoa
            val otherAbsFrame = res.other?.at?.let { startFrame + it }
            if (tdoa != null && otherAbsFrame != null) {
                val burstMidNano = frameToNano(otherAbsFrame + 0.5 * RangingEngine.TRAIN_S * rate, rate)
                listener.onTdoa(
                    TdoaEvent(
                        slot = slot + 1,
                        atNano = burstMidNano,
                        tdoa = tdoa,
                        clear = res.other.clear,
                        snrDb = res.other.snrDb,
                        speedMps = res.other.speedMps,
                    ),
                )
            }

            // 2) Report pair (slot - 1): peer's previous burst -> our current burst
            if (before != null) {
                val prev = before
                val prevGap = when {
                    ownAbsFrame == null -> LocalGap(null, res.error ?: "own", res.own.snrDb, false, 0.0, null, null)
                    prev.error != null -> LocalGap(
                        gapSec = null,
                        error = if (prev.error.startsWith("own")) "other" else prev.error,
                        ownSnrDb = res.own.snrDb,
                        clear = prev.clear,
                        riseMs = prev.riseMs,
                        otherSnrDb = prev.snrDb,
                        otherSpeedMps = prev.speedMps,
                    )
                    prev.otherFrame != null -> LocalGap(
                        gapSec = (ownAbsFrame - prev.otherFrame) / rate,
                        error = null,
                        ownSnrDb = res.own.snrDb,
                        clear = prev.clear,
                        riseMs = prev.riseMs,
                        otherSnrDb = prev.snrDb,
                        otherSpeedMps = prev.speedMps,
                    )
                    else -> LocalGap(null, "other", res.own.snrDb, false, 0.0, null, null)
                }
                val midNano = if (ownAbsFrame != null && prev.otherFrame != null) {
                    frameToNano(0.5 * (prev.otherFrame + ownAbsFrame + RangingEngine.TRAIN_S * rate), rate)
                } else {
                    sent.playNano
                }
                reportPair(slot - 1, prevGap, midNano)
            }

            // 3) Report pair (slot): our current burst -> peer's next burst
            val curGap = LocalGap(
                gapSec = res.gapSec,
                error = res.error,
                ownSnrDb = res.own.snrDb,
                clear = res.other?.clear ?: false,
                riseMs = res.other?.riseMs ?: 0.0,
                otherSnrDb = res.other?.snrDb,
                otherSpeedMps = res.other?.speedMps,
            )
            val curMidNano = if (ownAbsFrame != null && otherAbsFrame != null) {
                frameToNano(0.5 * (ownAbsFrame + otherAbsFrame + RangingEngine.TRAIN_S * rate), rate)
            } else {
                sent.playNano
            }
            reportPair(slot, curGap, curMidNano)

            before = if (res.gapSec != null && otherAbsFrame != null) {
                PrevPeer(
                    otherFrame = otherAbsFrame,
                    error = null,
                    clear = res.other?.clear ?: false,
                    riseMs = res.other?.riseMs ?: 0.0,
                    snrDb = res.other?.snrDb,
                    speedMps = res.other?.speedMps,
                )
            } else {
                PrevPeer(
                    otherFrame = null,
                    error = res.error ?: "other",
                    clear = res.other?.clear ?: false,
                    riseMs = res.other?.riseMs ?: 0.0,
                    snrDb = res.other?.snrDb,
                    speedMps = res.other?.speedMps,
                )
            }

            Log.d(
                TAG,
                "mine=$mine slot=$slot own=${res.own.snrDb}dB other=${res.other?.snrDb}dB gap=${res.gapSec} shift=$shiftSec err=${res.error} tdoa=${tdoa?.pathDiffCm}cm(${tdoa?.chirpsAgree}/4)",
            )
            slot += 2
        }

        // Natural end (reached limit without explicit stop) -> release recorder and notify listener
        if (running.compareAndSet(true, false)) {
            renewTask?.cancel(false)
            scheduler.shutdownNow()
            listener.onFinished()
        }
    }

    /** Responder (`mine = 1`) initial alignment: hears peer's slot 0 before our slot 1 (mirrors `sound-relay.js`). */
    private fun hearFirst(rate: Int): Double? {
        val sent = waitSent(1) ?: return null
        val toNano = sent.playNano + ((PLAY_LATENCY_EST_S + RangingEngine.TRAIN_S + WIDE_S) * 1_000_000_000.0).toLong()
        val fromNano = startNano - (EARLY_S * 1_000_000_000.0).toLong()
        val targetFrame = nanoToFrame(toNano, rate)
        if (!waitRecorded(targetFrame, rate)) return null

        val startFrame = max(0L, nanoToFrame(fromNano, rate))
        val endFrame = min(totalRecordedFrames, targetFrame)
        if (endFrame <= startFrame) return null

        val (ch0, ch1) = copyStereoSlice(startFrame, endFrame)
        val res = RangingEngine.analyzeStereoSlot(
            ch0Top = ch0,
            ch1Bottom = ch1,
            sampleRate = rate,
            ownSignal = signalForSlot(1),
            otherSignal = signalForSlot(0),
            first = false,
        )
        if (!running.get()) return null

        val ownAbsFrame = res.own.at?.let { startFrame + it }
        val loopSec = ownAbsFrame?.let { (frameToNano(it, rate) - sent.playNano) / 1_000_000_000.0 }
        if (res.gapSec != null) {
            shiftSec = sent.shiftSec + SLOT_S - res.gapSec
        }

        // Emit immediate dual-mic TDOA from peer's very first burst (slot 0)!
        val tdoa = res.directTdoa
        val otherAbsFrame = res.other?.at?.let { startFrame + it }
        if (tdoa != null && otherAbsFrame != null) {
            val burstMidNano = frameToNano(otherAbsFrame + 0.5 * RangingEngine.TRAIN_S * rate, rate)
            listener.onTdoa(
                TdoaEvent(
                    slot = 0,
                    atNano = burstMidNano,
                    tdoa = tdoa,
                    clear = res.other.clear,
                    snrDb = res.other.snrDb,
                    speedMps = res.other.speedMps,
                ),
            )
        }

        val gap0 = LocalGap(
            gapSec = res.gapSec,
            error = res.error,
            ownSnrDb = res.own.snrDb,
            clear = res.other?.clear ?: false,
            riseMs = res.other?.riseMs ?: 0.0,
            otherSnrDb = res.other?.snrDb,
            otherSpeedMps = res.other?.speedMps,
        )
        reportPair(0, gap0, sent.playNano)
        Log.d(TAG, "mine=1 hearFirst own=${res.own.snrDb}dB other=${res.other?.snrDb}dB gap=${res.gapSec} shift=$shiftSec err=${res.error} tdoa=${tdoa?.pathDiffCm}cm")
        return loopSec
    }

    private fun waitSent(slot: Int): SentSlot? {
        var sent = sentTimes[slot]
        while (sent == null && running.get() && slot < limit) {
            Thread.sleep(25)
            sent = sentTimes[slot]
        }
        return if (running.get()) sent else null
    }

    private fun waitRecorded(targetFrame: Long, rate: Int): Boolean {
        while (running.get() && totalRecordedFrames < targetFrame) {
            val remFrames = targetFrame - totalRecordedFrames
            val remMs = (remFrames * 1000L) / rate
            Thread.sleep(remMs.coerceIn(10L, 60L))
        }
        return running.get()
    }

    private fun reportPair(n: Int, mineGap: LocalGap, atNano: Long) {
        if (mine == 0) {
            registerLocalPair(n, mineGap, atNano)
        } else {
            val body = buildGapBody(
                relayId = relayId,
                pairIndex = n,
                gapSec = mineGap.gapSec,
                error = mineGap.error,
                ownSnrDb = mineGap.ownSnrDb,
                otherClear = if (mineGap.otherSnrDb != null) mineGap.clear else null,
                otherRiseMs = if (mineGap.otherSnrDb != null) mineGap.riseMs else null,
                otherSnrDb = mineGap.otherSnrDb,
                otherSpeedMps = mineGap.otherSpeedMps,
            )
            sendRelayMessage(body)
        }
    }

    private fun registerLocalPair(n: Int, mine: LocalGap, atNano: Long) {
        val peer = earlyPeer.remove(n)
        if (peer != null) {
            combineAndEmit(n, mine, peer, atNano)
        } else {
            waitingLocal[n] = mine to atNano
            waitingLocal.keys.filter { it < n - 8 }.forEach { waitingLocal.remove(it) }
        }
    }

    private fun combineAndEmit(n: Int, mine: LocalGap, theirs: PeerGap, atNano: Long) {
        val firstIsMine = (n % 2 == 0)
        val firstErr = if (firstIsMine) mine.error else theirs.error
        val secondErr = if (firstIsMine) theirs.error else mine.error
        val err = when {
            firstErr != null -> "first-$firstErr"
            secondErr != null -> "second-$secondErr"
            mine.gapSec == null -> if (firstIsMine) "first-own" else "second-own"
            theirs.gapSec == null -> if (firstIsMine) "second-own" else "first-own"
            else -> null
        }
        if (err != null) {
            listener.onPairDistance(PairDistanceEvent(n, atNano, null, false, null, err, mine.gapSec, theirs.gapSec))
            return
        }
        val meters = if (firstIsMine) {
            RangingEngine.distance(mine.gapSec!!, theirs.gapSec!!)
        } else {
            RangingEngine.distance(theirs.gapSec!!, mine.gapSec!!)
        }
        if (meters < -0.5 || meters > MAX_METERS) {
            listener.onPairDistance(PairDistanceEvent(n, atNano, null, false, null, "range", mine.gapSec, theirs.gapSec))
            return
        }
        val blocked = !(mine.clear && theirs.clear)
        val around = if (blocked) RangingEngine.pathAround(meters, mine.riseMs, theirs.riseMs) else null
        listener.onPairDistance(
            PairDistanceEvent(
                pairIndex = n,
                atNano = atNano,
                meters = max(0.0, meters),
                blocked = blocked,
                aroundMeters = around,
                error = null,
                mineGap = mine.gapSec,
                theirsGap = theirs.gapSec,
            ),
        )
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
