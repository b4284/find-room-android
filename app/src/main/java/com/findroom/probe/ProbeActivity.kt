package com.findroom.probe

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.findroom.probe.probe.AudioProbe
import com.findroom.probe.probe.SensorInventory
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/** Phase 0 standalone hardware probe (kept accessible from MainActivity). */
class ProbeActivity : AppCompatActivity() {
    companion object {
        private const val TAG = "FindRoomProbe"
    }

    private lateinit var txtStatus: TextView
    private lateinit var txtOutput: TextView
    private lateinit var panelTdoa: View
    private lateinit var txtTdoaAngle: TextView
    private lateinit var barTdoa: ProgressBar
    private lateinit var txtTdoaDetail: TextView
    private lateinit var btnAudioSelf: Button
    private lateinit var btnLiveTdoa: Button

    private val bg = Executors.newSingleThreadExecutor()
    private var tdoaMonitor: AudioProbe.LiveTdoaMonitor? = null
    private var inventoryReport: SensorInventory.Report? = null
    private var audioSuiteReport: AudioProbe.SuiteReport? = null
    private var pendingAction: (() -> Unit)? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val a = pendingAction
        pendingAction = null
        if (granted) a?.invoke() else txtStatus.text = "權限被拒絕"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_probe)
        txtStatus = findViewById(R.id.txtStatus)
        txtOutput = findViewById(R.id.txtOutput)
        panelTdoa = findViewById(R.id.panelTdoa)
        txtTdoaAngle = findViewById(R.id.txtTdoaAngle)
        barTdoa = findViewById(R.id.barTdoa)
        txtTdoaDetail = findViewById(R.id.txtTdoaDetail)
        btnAudioSelf = findViewById(R.id.btnAudioSelf)
        btnLiveTdoa = findViewById(R.id.btnLiveTdoa)

        findViewById<Button>(R.id.btnInventory).setOnClickListener { showInventory() }
        btnAudioSelf.setOnClickListener { withPermission(Manifest.permission.RECORD_AUDIO) { runAudioSuite() } }
        btnLiveTdoa.setOnClickListener { withPermission(Manifest.permission.RECORD_AUDIO) { toggleLiveTdoa() } }
        findViewById<Button>(R.id.btnCopy).setOnClickListener { copyReport() }

        showInventory()
    }

    override fun onPause() {
        super.onPause()
        stopLiveTdoa()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopLiveTdoa()
        bg.shutdownNow()
    }

    private fun showInventory() {
        stopLiveTdoa()
        val report = SensorInventory.collect(this)
        inventoryReport = report
        txtOutput.text = report.summaryText
        txtStatus.text = "硬體盤點完成。"
    }

    private fun runAudioSuite() {
        stopLiveTdoa()
        btnAudioSelf.isEnabled = false
        txtStatus.text = "雙麥自測中…"
        bg.execute {
            val report = AudioProbe.runSelfChirpSuite { step -> runOnUiThread { txtStatus.text = step } }
            audioSuiteReport = report
            Log.i(TAG, "AUDIO_SUITE=${report.json}")
            runOnUiThread {
                btnAudioSelf.isEnabled = true
                txtOutput.text = report.summaryText
                txtStatus.text = "自測完成：best=${report.bestTrueStereo?.label ?: "none"}"
            }
        }
    }

    private fun toggleLiveTdoa() {
        if (tdoaMonitor != null) {
            stopLiveTdoa()
            return
        }
        val best = audioSuiteReport?.bestTrueStereo
        val source = if (best?.label?.startsWith("MIC") == true) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.CAMCORDER
        val rate = best?.sampleRate ?: 96000
        val baseline = audioSuiteReport?.estimatedBaselineCm ?: 16.8
        panelTdoa.visibility = View.VISIBLE
        btnLiveTdoa.text = "停止"
        val mon = AudioProbe.LiveTdoaMonitor(
            audioSource = source,
            sampleRate = rate,
            baselineCm = baseline,
            onReading = { r ->
                runOnUiThread {
                    if (r.signalPresent) {
                        txtTdoaAngle.text = String.format(Locale.US, "%+.0f°", r.angleDeg)
                        barTdoa.progress = (r.angleDeg + 90.0).toInt().coerceIn(0, 180)
                    } else {
                        txtTdoaAngle.text = "等待聲源…"
                    }
                    txtTdoaDetail.text = String.format(Locale.US, "lag=%+.2f smp (%+.1f cm) sharp=%.1f", r.lagSamples, r.pathDiffCm, r.sharpness)
                }
            },
            onError = { err -> runOnUiThread { stopLiveTdoa(); txtStatus.text = err } },
        )
        tdoaMonitor = mon
        mon.start()
    }

    private fun stopLiveTdoa() {
        tdoaMonitor?.stop()
        tdoaMonitor = null
        panelTdoa.visibility = View.GONE
        btnLiveTdoa.text = "3. 即時測向"
    }

    private fun copyReport() {
        val obj = JSONObject().apply {
            put("inventory", inventoryReport?.json ?: JSONObject.NULL)
            put("audioSuite", audioSuiteReport?.json ?: JSONObject.NULL)
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("probe", obj.toString(2)))
        txtStatus.text = "已複製 JSON"
    }

    private fun withPermission(perm: String, action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingAction = action
            permLauncher.launch(perm)
        }
    }
}
