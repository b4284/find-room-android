package com.findroom.probe.ui

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import android.widget.TextView
import com.findroom.probe.fusion.FlashBeaconController
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

/**
 * Hardware driver for TALK #40 flash beacon:
 *  - Drives full-screen yellow/black flash overlay + rear LED torch via `CameraManager.setTorchMode`
 *    (no CAMERA permission required!) on the exact 180 ms 19-chip pattern (`1001011001010100110`).
 *  - Plays a short 1000->3000 Hz audible sweep + 180 ms vibration on each rising edge so nearby
 *    peers can locate this phone by both sight (camera detector) and sound.
 */
class TorchFlashEngine(
    private val context: Context,
    private val overlayView: View,
    private val titleView: TextView,
    private val countdownView: TextView,
    private val onAutoExpired: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val torchCameraId: String? = findBackTorchCameraId()
    private val chirpPcm: ShortArray = buildChirpPcm()

    private var running = false
    private var startedAtMonoMs = 0L
    private var untilMs = 0L
    private var currentLit = false
    private var audioTrack: AudioTrack? = null

    private val beatRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            val nowMs = System.currentTimeMillis()
            if (nowMs >= untilMs) {
                stop()
                onAutoExpired()
                return
            }
            val remainSec = max(1L, (untilMs - nowMs + 999L) / 1000L)
            countdownView.text = "${remainSec} 秒後自動停止"

            val passed = max(0L, SystemClock.elapsedRealtime() - startedAtMonoMs)
            val wantLit = FlashBeaconController.litAt(passed)
            if (wantLit != currentLit) {
                currentLit = wantLit
                applyVisualAndTorch(wantLit)
                if (wantLit) {
                    playChirp()
                    vibratePulse()
                }
            }
            val delay = FlashBeaconController.CHIP_MS - (passed % FlashBeaconController.CHIP_MS) + 1L
            handler.postDelayed(this, delay)
        }
    }

    fun start(title: String, startedAtMonoMs: Long, untilMs: Long) {
        this.startedAtMonoMs = startedAtMonoMs
        this.untilMs = untilMs
        titleView.text = title
        if (running) return
        running = true
        currentLit = false
        overlayView.visibility = View.VISIBLE
        applyVisualAndTorch(false)
        handler.removeCallbacks(beatRunnable)
        handler.post(beatRunnable)
    }

    fun extend(title: String, newUntilMs: Long) {
        titleView.text = title
        this.untilMs = newUntilMs
    }

    fun stop() {
        handler.removeCallbacks(beatRunnable)
        if (!running && overlayView.visibility != View.VISIBLE) return
        running = false
        currentLit = false
        overlayView.visibility = View.GONE
        overlayView.setBackgroundColor(0xFF000000.toInt())
        setTorch(false)
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        }
        audioTrack = null
    }

    private fun applyVisualAndTorch(lit: Boolean) {
        overlayView.setBackgroundColor(if (lit) 0xFFFFE83D.toInt() else 0xFF000000.toInt())
        setTorch(lit)
    }

    private fun setTorch(lit: Boolean) {
        val id = torchCameraId ?: return
        runCatching { cameraManager?.setTorchMode(id, lit) }
    }

    private fun findBackTorchCameraId(): String? {
        val cm = cameraManager ?: return null
        return runCatching {
            val ids = cm.cameraIdList
            ids.firstOrNull { id ->
                val ch = cm.getCameraCharacteristics(id)
                val hasFlash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val isBack = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                hasFlash && isBack
            } ?: ids.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull()
    }

    private fun playChirp() {
        runCatching {
            val track = audioTrack ?: createChirpTrack().also { audioTrack = it }
            if (track.state != AudioTrack.STATE_INITIALIZED) return
            track.stop()
            track.reloadStaticData()
            track.play()
        }
    }

    private fun createChirpTrack(): AudioTrack {
        val sampleRate = 24_000
        val byteLen = chirpPcm.size * 2
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(byteLen)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(chirpPcm, 0, chirpPcm.size)
        return track
    }

    private fun buildChirpPcm(): ShortArray {
        val fs = 24_000
        val durSec = 0.22
        val n = (fs * durSec).toInt()
        val f0 = 1000.0
        val f1 = 3000.0
        val k = ln(f1 / f0) / durSec
        val out = ShortArray(n)
        val fadeN = (fs * 0.015).toInt()
        for (i in 0 until n) {
            val t = i.toDouble() / fs
            val phase = 2.0 * PI * f0 * (exp(k * t) - 1.0) / k
            val env = when {
                i < fadeN -> i.toDouble() / fadeN
                i >= n - fadeN -> (n - 1 - i).toDouble() / fadeN
                else -> 1.0
            }
            val s = sin(phase) * env * 0.55
            out[i] = (s * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun vibratePulse() {
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vib.vibrate(VibrationEffect.createOneShot(160L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
}
