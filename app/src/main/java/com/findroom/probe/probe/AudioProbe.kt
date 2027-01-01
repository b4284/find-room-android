package com.findroom.probe.probe

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import com.findroom.probe.dsp.SignalMath
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Phase 0 Audio Probe for verifying:
 * 1) Whether the phone exposes two genuinely independent physical microphones in stereo capture.
 * 2) Measured acoustic baseline (cm) and channel polarity (which channel is closer to bottom speaker).
 * 3) Audible (2-10 kHz) vs near-ultrasonic (15-19 kHz) self/external frequency response & SNR.
 * 4) Real-time external sound stereo TDOA angle estimation (for testing against an iPhone Web page).
 */
object AudioProbe {
    data class ModeSpec(
        val label: String,
        val audioSource: Int,
        val sampleRate: Int,
    )

    data class ModeResult(
        val label: String,
        val sampleRate: Int,
        val verdict: String, // TRUE_STEREO, DUAL_MIC_ZERO_LAG, FAKE_MONO, MONO_ONLY, INIT_FAILED, ERROR
        val actualChannels: Int,
        val activeMics: List<String>,
        val tdoaLeftSpeaker: SignalMath.StereoTdoaResult?,
        val tdoaRightSpeaker: SignalMath.StereoTdoaResult?,
        val audibleSnrDb: Double,
        val ultraSnrDb: Double,
        val ch0UltraDb: Double,
        val ch1UltraDb: Double,
        val timestampSupported: Boolean,
        val note: String,
    ) {
        val bestTdoa: SignalMath.StereoTdoaResult?
            get() = listOfNotNull(tdoaLeftSpeaker, tdoaRightSpeaker)
                .maxByOrNull { abs(it.lagSamples) * it.peakSharpness }

        private fun tdoaJson(t: SignalMath.StereoTdoaResult): JSONObject = JSONObject().apply {
            put("lagSamples", round2(t.lagSamples))
            put("lagMs", round3(t.lagMs))
            put("pathDiffCm", round2(t.pathDiffCm))
            put("peakSharpness", round2(t.peakSharpness))
            put("zeroLagCorr", round4(t.zeroLagCorr))
            put("likelyFakeMono", t.likelyFakeMono)
            put("ch0RmsDb", round2(t.ch0RmsDb))
            put("ch1RmsDb", round2(t.ch1RmsDb))
            put("diffRmsDb", round2(t.diffRmsDb))
        }

        fun toJson(): JSONObject = JSONObject().apply {
            put("label", label)
            put("sampleRate", sampleRate)
            put("verdict", verdict)
            put("actualChannels", actualChannels)
            put("activeMics", JSONArray(activeMics))
            put("audibleSnrDb", round2(audibleSnrDb))
            put("ultraSnrDb", round2(ultraSnrDb))
            put("ch0UltraDb", round2(ch0UltraDb))
            put("ch1UltraDb", round2(ch1UltraDb))
            put("timestampSupported", timestampSupported)
            put("note", note)
            if (tdoaLeftSpeaker != null) put("tdoaLeftSpeaker", tdoaJson(tdoaLeftSpeaker))
            if (tdoaRightSpeaker != null) put("tdoaRightSpeaker", tdoaJson(tdoaRightSpeaker))
        }
    }

    data class SuiteReport(
        val results: List<ModeResult>,
        val bestTrueStereo: ModeResult?,
        val estimatedBaselineCm: Double,
        val summaryText: String,
        val json: JSONObject,
    )

    val TEST_MODES = listOf(
        ModeSpec("CAMCORDER 48k", MediaRecorder.AudioSource.CAMCORDER, 48000),
        ModeSpec("MIC 48k", MediaRecorder.AudioSource.MIC, 48000),
        ModeSpec("UNPROCESSED 48k", MediaRecorder.AudioSource.UNPROCESSED, 48000),
        ModeSpec("CAMCORDER 96k", MediaRecorder.AudioSource.CAMCORDER, 96000),
    )

    /** Runs the left/right isolated speaker self-chirp probe across all candidate AudioSource modes. */
    fun runSelfChirpSuite(onProgress: (String) -> Unit): SuiteReport {
        val results = mutableListOf<ModeResult>()
        for (spec in TEST_MODES) {
            onProgress("測試中（分開播放左／右喇叭）：${spec.label}…")
            results += probeSingleMode(spec)
            Thread.sleep(220)
        }

        val trueStereos = results.filter { it.verdict == "TRUE_STEREO" && it.bestTdoa != null }
        val dualMics = results.filter { it.verdict == "DUAL_MIC_ZERO_LAG" && it.bestTdoa != null }
        val best = trueStereos.maxByOrNull { abs(it.bestTdoa!!.lagSamples) * it.bestTdoa!!.peakSharpness }
            ?: dualMics.firstOrNull()
        val maxSpanCm = best?.let { r ->
            val l = r.tdoaLeftSpeaker?.pathDiffCm ?: 0.0
            val ri = r.tdoaRightSpeaker?.pathDiffCm ?: 0.0
            maxOf(abs(l), abs(ri), abs(l - ri) / 2.0)
        } ?: 0.0
        val baselineCm = maxSpanCm.takeIf { it in 4.0..25.0 } ?: 15.5

        val sb = StringBuilder()
        sb.appendLine("=== 雙麥克風自測結果（左右喇叭分開激發）===")
        if (trueStereos.isNotEmpty() && best != null) {
            sb.appendLine("結論：確認為【真雙麥立體聲】！最佳模式：${best.label}")
            sb.appendLine("實測聲學基線：約 ${String.format(Locale.US, "%.1f cm", baselineCm)}")
        } else if (dualMics.isNotEmpty() && best != null) {
            sb.appendLine("結論：偵測到【2 顆獨立物理麥克風】（${best.label}），但內建喇叭可能仍同時發聲；請用「3. 即時雙麥測向」對外部拍手／iPhone 實測真實麥距！")
        } else {
            sb.appendLine("結論：未測出真雙麥。")
        }
        sb.appendLine()
        for (r in results) {
            sb.appendLine("• ${r.label} → [${r.verdict}] ch=${r.actualChannels} mics=${r.activeMics.size} ts=${r.timestampSupported}")
            if (r.tdoaLeftSpeaker != null) {
                val t = r.tdoaLeftSpeaker
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "  [左聲道喇叭] lag=%+.2f smp (%+.1f cm) sharp=%.1f corr0=%.3f Ch0=%.1f/Ch1=%.1f dB",
                        t.lagSamples, t.pathDiffCm, t.peakSharpness, t.zeroLagCorr, t.ch0RmsDb, t.ch1RmsDb,
                    ),
                )
            }
            if (r.tdoaRightSpeaker != null) {
                val t = r.tdoaRightSpeaker
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "  [右聲道喇叭] lag=%+.2f smp (%+.1f cm) sharp=%.1f corr0=%.3f Ch0=%.1f/Ch1=%.1f dB",
                        t.lagSamples, t.pathDiffCm, t.peakSharpness, t.zeroLagCorr, t.ch0RmsDb, t.ch1RmsDb,
                    ),
                )
            }
            sb.appendLine(
                String.format(
                    Locale.US,
                    "  SNR 2-10k=%.1f dB | 15-19k=%.1f dB (Ch0=%.1f, Ch1=%.1f)",
                    r.audibleSnrDb, r.ultraSnrDb, r.ch0UltraDb, r.ch1UltraDb,
                ),
            )
            if (r.activeMics.isNotEmpty()) sb.appendLine("  activeMics=${r.activeMics.joinToString("; ")}")
            if (r.note.isNotEmpty()) sb.appendLine("  note=${r.note}")
        }

        val json = JSONObject().apply {
            put("bestMode", best?.label ?: JSONObject.NULL)
            put("estimatedBaselineCm", round2(baselineCm))
            put("modes", JSONArray(results.map { it.toJson() }))
        }
        return SuiteReport(results, best, baselineCm, sb.toString().trimEnd(), json)
    }

    @SuppressLint("MissingPermission")
    private fun probeSingleMode(spec: ModeSpec): ModeResult {
        val rate = spec.sampleRate
        val minBuf = AudioRecord.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            return ModeResult(spec.label, rate, "INIT_FAILED", 0, emptyList(), null, null, 0.0, 0.0, -120.0, -120.0, false, "minBuf=$minBuf")
        }

        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(spec.audioSource)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuf * 4, rate * 2 * 2))
                .build()
        } catch (e: Exception) {
            return ModeResult(spec.label, rate, "INIT_FAILED", 0, emptyList(), null, null, 0.0, 0.0, -120.0, -120.0, false, e.message ?: "build failed")
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return ModeResult(spec.label, rate, "INIT_FAILED", 0, emptyList(), null, null, 0.0, 0.0, -120.0, -120.0, false, "STATE_UNINITIALIZED")
        }

        val actualCh = recorder.channelCount
        // Build stereo probe: 160ms dual-band on LEFT speaker only + 220ms silence + 160ms dual-band on RIGHT speaker only
        val burst = SignalMath.makeDualBandProbe(rate)
        val gapFrames = (0.22 * rate).roundToInt()
        val playFrames = burst.size + gapFrames + burst.size
        val stereoPlayPcm = ShortArray(playFrames * 2)
        for (i in burst.indices) {
            val s = (burst[i] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            stereoPlayPcm[i * 2] = s // Left speaker only
            val rIdx = (burst.size + gapFrames + i) * 2 + 1
            stereoPlayPcm[rIdx] = s // Right speaker only
        }

        val totalFrames = (1.10 * rate).roundToInt() // 150ms ambient + 540ms stereo probe + 410ms tail
        val recorded = ShortArray(totalFrames * 2)
        var written = 0
        var activeMics: List<String> = emptyList()
        var tsOk = false

        var player: AudioTrack? = null
        try {
            val minPlay = AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            player = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minPlay, stereoPlayPcm.size * 2))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            player.write(stereoPlayPcm, 0, stereoPlayPcm.size)

            recorder.startRecording()
            val startAt = System.nanoTime()
            var played = false
            val ts = AudioTimestamp()

            while (written < recorded.size) {
                val n = recorder.read(recorded, written, min(4096, recorded.size - written))
                if (n <= 0) break
                written += n
                if (!tsOk && written > rate / 10) {
                    tsOk = recorder.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                }
                if (activeMics.isEmpty() && written > rate / 10) {
                    activeMics = runCatching {
                        recorder.activeMicrophones.map { m ->
                            "id=${m.id} addr=${m.address} chMap=${m.channelMapping.joinToString { "${it.first}:${it.second}" }}"
                        }
                    }.getOrDefault(emptyList())
                }
                if (!played && (System.nanoTime() - startAt) >= 150_000_000L) {
                    player.play()
                    played = true
                }
            }
        } catch (e: Exception) {
            return ModeResult(spec.label, rate, "ERROR", actualCh, activeMics, null, null, 0.0, 0.0, -120.0, -120.0, tsOk, e.message ?: "error")
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
            runCatching { player?.stop() }
            player?.release()
        }

        if (actualCh < 2) {
            return ModeResult(spec.label, rate, "MONO_ONLY", actualCh, activeMics, null, null, 0.0, 0.0, -120.0, -120.0, tsOk, "channelCount=$actualCh")
        }

        val (ch0, ch1) = SignalMath.deinterleaveStereoPcm16(recorded, written)
        val frames = ch0.size
        val ambEnd = min(frames, (0.14 * rate).roundToInt())
        val leftStart = min(frames, (0.15 * rate).roundToInt())
        val leftEnd = min(frames, (0.48 * rate).roundToInt())
        val rightStart = min(frames, (0.50 * rate).roundToInt())
        val rightEnd = min(frames, (0.95 * rate).roundToInt())
        if (rightEnd - rightStart < (0.15 * rate).roundToInt()) {
            return ModeResult(spec.label, rate, "ERROR", actualCh, activeMics, null, null, 0.0, 0.0, -120.0, -120.0, tsOk, "short capture ($frames frames)")
        }

        val amb0 = SignalMath.measureBands(ch0.copyOfRange(0, ambEnd), rate)
        val maxLag = (0.0010 * rate).roundToInt()

        val l0 = ch0.copyOfRange(leftStart, leftEnd)
        val l1 = ch1.copyOfRange(leftStart, leftEnd)
        val tdoaL = SignalMath.stereoGccPhat(l0, l1, rate, minHz = 2000.0, maxHz = 10000.0, maxLagSamples = maxLag, beta = 0.75)

        val r0 = ch0.copyOfRange(rightStart, rightEnd)
        val r1 = ch1.copyOfRange(rightStart, rightEnd)
        val tdoaR = SignalMath.stereoGccPhat(r0, r1, rate, minHz = 2000.0, maxHz = 10000.0, maxLagSamples = maxLag, beta = 0.75)

        val b0 = SignalMath.measureBands(l0, rate)
        val b1 = SignalMath.measureBands(l1, rate)
        val audibleSnr = maxOf(b0.low2to5kDb, b0.mid5to10kDb) - maxOf(amb0.low2to5kDb, amb0.mid5to10kDb)
        val ultraSnr = maxOf(b0.ultra15to19kDb, b1.ultra15to19kDb) - amb0.ultra15to19kDb

        val anyFake = tdoaL.likelyFakeMono && tdoaR.likelyFakeMono
        val maxAbsCm = maxOf(abs(tdoaL.pathDiffCm), abs(tdoaR.pathDiffCm))
        val bestSharp = maxOf(tdoaL.peakSharpness, tdoaR.peakSharpness)
        val verdict = when {
            anyFake -> "FAKE_MONO"
            maxAbsCm >= 3.0 && bestSharp >= 4.0 -> "TRUE_STEREO"
            activeMics.size >= 2 && !anyFake -> "DUAL_MIC_ZERO_LAG"
            else -> "UNCERTAIN"
        }
        val note = when (verdict) {
            "TRUE_STEREO" -> "左右喇叭分開激發測得明顯物理麥距"
            "DUAL_MIC_ZERO_LAG" -> "已啟用 2 顆獨立物理麥克風，請改用外部聲源（拍手／iPhone）測真實麥距"
            "FAKE_MONO" -> "Ch0 與 Ch1 完全相同（假立體聲）"
            else -> "兩聲道有差異但峰值不夠明顯"
        }

        return ModeResult(
            label = spec.label,
            sampleRate = rate,
            verdict = verdict,
            actualChannels = actualCh,
            activeMics = activeMics,
            tdoaLeftSpeaker = tdoaL,
            tdoaRightSpeaker = tdoaR,
            audibleSnrDb = audibleSnr,
            ultraSnrDb = ultraSnr,
            ch0UltraDb = b0.ultra15to19kDb,
            ch1UltraDb = b1.ultra15to19kDb,
            timestampSupported = tsOk,
            note = note,
        )
    }

    data class LiveReading(
        val lagSamples: Double,
        val pathDiffCm: Double,
        val angleDeg: Double,
        val sharpness: Double,
        val audibleDb: Double,
        val ultraDb: Double,
        val likelyFakeMono: Boolean,
        val signalPresent: Boolean,
    )

    /**
     * Continuously listens in stereo to external sounds (e.g. iPhone Safari playing find-room chirps
     * or hand claps) and emits 4 Hz TDOA angle readings.
     */
    class LiveTdoaMonitor(
        private val audioSource: Int,
        private val sampleRate: Int,
        private val baselineCm: Double,
        private val onReading: (LiveReading) -> Unit,
        private val onError: (String) -> Unit,
    ) {
        private val running = AtomicBoolean(false)
        private var worker: Thread? = null

        @SuppressLint("MissingPermission")
        fun start() {
            if (!running.compareAndSet(false, true)) return
            worker = Thread {
                val windowFrames = (0.25 * sampleRate).roundToInt() // 250 ms rolling window
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                val recorder = try {
                    AudioRecord.Builder()
                        .setAudioSource(audioSource)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(sampleRate)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                                .build(),
                        )
                        .setBufferSizeInBytes(maxOf(minBuf * 4, windowFrames * 4))
                        .build()
                } catch (e: Exception) {
                    running.set(false)
                    onError("啟動錄音失敗：${e.message}")
                    return@Thread
                }

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    running.set(false)
                    onError("AudioRecord 初始化失敗")
                    return@Thread
                }

                val maxLag = ((baselineCm / 100.0 + 0.06) / SignalMath.SPEED_OF_SOUND_MPS * sampleRate).roundToInt()
                val pcm = ShortArray(windowFrames * 2)
                try {
                    recorder.startRecording()
                    while (running.get()) {
                        var offset = 0
                        while (offset < pcm.size && running.get()) {
                            val n = recorder.read(pcm, offset, pcm.size - offset)
                            if (n <= 0) break
                            offset += n
                        }
                        if (!running.get() || offset < pcm.size) break
                        val (ch0, ch1) = SignalMath.deinterleaveStereoPcm16(pcm, offset)
                        val tdoa = SignalMath.stereoGccPhat(
                            ch0,
                            ch1,
                            sampleRate,
                            minHz = 1200.0,
                            maxHz = 10000.0,
                            maxLagSamples = maxLag,
                            beta = 0.75,
                        )
                        val b0 = SignalMath.measureBands(ch0, sampleRate)
                        val audible = maxOf(b0.low2to5kDb, b0.mid5to10kDb)
                        val present = audible > -55.0 && tdoa.peakSharpness >= 4.0 && !tdoa.likelyFakeMono
                        val angle = SignalMath.tdoaAngleDeg(tdoa.pathDiffCm, baselineCm)
                        onReading(
                            LiveReading(
                                lagSamples = tdoa.lagSamples,
                                pathDiffCm = tdoa.pathDiffCm,
                                angleDeg = angle,
                                sharpness = tdoa.peakSharpness,
                                audibleDb = audible,
                                ultraDb = b0.ultra15to19kDb,
                                likelyFakeMono = tdoa.likelyFakeMono,
                                signalPresent = present,
                            ),
                        )
                    }
                } catch (e: Exception) {
                    if (running.get()) onError("錄音中斷：${e.message}")
                } finally {
                    runCatching { recorder.stop() }
                    recorder.release()
                }
            }.apply {
                name = "LiveTdoaMonitor"
                start()
            }
        }

        fun stop() {
            running.set(false)
            worker?.join(600)
            worker = null
        }
    }

    private fun round2(v: Double): Double = if (v.isFinite()) (v * 100.0).roundToInt() / 100.0 else 0.0
    private fun round3(v: Double): Double = if (v.isFinite()) (v * 1000.0).roundToInt() / 1000.0 else 0.0
    private fun round4(v: Double): Double = if (v.isFinite()) (v * 10000.0).roundToInt() / 10000.0 else 0.0
}
