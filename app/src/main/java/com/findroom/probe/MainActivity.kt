package com.findroom.probe

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.findroom.probe.audio.BeaconReceiver
import com.findroom.probe.audio.DualMicRelay
import com.findroom.probe.crypto.SecureRoom
import com.findroom.probe.dsp.RangingEngine
import com.findroom.probe.fusion.AutoBeaconController
import com.findroom.probe.fusion.CompassOffsetTracker
import com.findroom.probe.fusion.DualMicDirectionSolver
import com.findroom.probe.fusion.FlashBeaconController
import com.findroom.probe.fusion.GeoRelate
import com.findroom.probe.fusion.LocalGpsTracker
import com.findroom.probe.fusion.OrientationHistory
import com.findroom.probe.fusion.SoundLockController
import com.findroom.probe.fusion.StepMonitor
import com.findroom.probe.net.RoomClient
import com.findroom.probe.ui.QrScannerDialog
import com.findroom.probe.ui.RadarView
import com.findroom.probe.ui.TorchFlashEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Main Activity: joins a find-room E2E encrypted room (`app: true`, `soundOk: true`) alongside a web peer.
 *
 * Primary mode (`mode: "beacon"`):
 *  - Web emits one-way chirps (`2-10 kHz` `"v1"` or `15-19 kHz` `"ultra"`, Web's band is authoritative)
 *    with ZERO microphone usage; App listens silently with 96 kHz dual mics, displays the 360° arrow &
 *    live reception rate, stops Web's sound on lock (`limit: 0` + 10 s keepalive), and wakes on walk/tap.
 *
 * Legacy fallback (`mode` omitted by Web v1.5.0):
 *  - Automatically falls back to two-way `DualMicRelay` (`mine = 0` or `mine = 1`).
 */
class MainActivity : AppCompatActivity() {
    companion object {
        private const val TAG = "FindRoomExp"
        private const val APP_VERSION = "1.9.4-rendezvous"
        private const val PREFS = "findroom_prefs"
        private const val KEY_DEVICE = "device_key"
        private const val KEY_LAST_INVITE = "last_invite"
        private const val MY_NAME = "S24 FE"
        private const val BASELINE_CM = 16.5
        private const val MAX_LOG = 3000
        private const val ASK_TIMEOUT_MS = 45_000L
        private const val RELAY_IDLE_TIMEOUT_MS = 30_000L
        private const val ESTIMATE_DECAY_REFRESH_MS = 500L
        private val TEST_DIST_OPTIONS: List<String?> = listOf(null, "1m", "3m", "5m", "7m", "15m", "20m", "25m")
    }

    private data class RunRecord(
        val run: Int,
        val startedAtMs: Long,
        val mode: String,
        val band: String,
        var testDist: String?,
        var firstHeardSec: Double? = null,
        var preFirstMisses: Int = 0,
        var heard: Int = 0,
        var expected: Int = 0,
        var firstLockSec: Double? = null,
        var lockSilenceSec: Double? = null,
        var steps: Int = 0,
        var lastEstAz: Double? = null,
        var lastArrowDeg: Double? = null,
        val aimChecks: MutableList<JSONObject> = mutableListOf(),
    )

    private data class RetainedAcoustic(
        val azimuthDeg: Double?,
        val errorDeg: Int,
        val stoppedAtMs: Long,
        val lastHeardMs: Long,
        val distM: Double?,
        val heatmap: FloatArray?,
        val heardPackets: Int,
        val expectedPackets: Int,
        val bandLabel: String,
    )

    private lateinit var panelJoin: View
    private lateinit var panelRoom: View
    private lateinit var panelDev: View
    private lateinit var panelFlashOverlay: View
    private lateinit var txtFlashTitle: TextView
    private lateinit var txtFlashCountdown: TextView
    private lateinit var btnFlashStop: MaterialButton
    private lateinit var btnLeave: MaterialButton
    private lateinit var cardPeerPicker: View
    private lateinit var editInvite: EditText
    private lateinit var txtRoomState: TextView
    private lateinit var txtPeerAvatar: TextView
    private lateinit var txtPeerInfo: TextView
    private lateinit var txtPeerSub: TextView
    private lateinit var btnNextPeer: MaterialButton
    private lateinit var txtBandBadge: TextView
    private lateinit var btnTestDist: Button
    private lateinit var btnAutoSilence: Button
    private lateinit var txtBigDistance: TextView
    private lateinit var txtBigDirection: TextView
    private lateinit var txtPacketStatus: TextView
    private lateinit var radarView: RadarView
    private lateinit var txtTelemetry: TextView
    private lateinit var btnSoundFind: MaterialButton
    private lateinit var btnResetSolver: MaterialButton
    private lateinit var btnBeacon: MaterialButton
    private lateinit var txtToast: TextView
    private lateinit var txtDevToast: TextView

    private lateinit var orientation: OrientationHistory
    private lateinit var stepMonitor: StepMonitor
    private lateinit var gpsTracker: LocalGpsTracker
    private lateinit var torchFlashEngine: TorchFlashEngine
    private val solver = DualMicDirectionSolver(baselineCm = BASELINE_CM)
    private val lockController = SoundLockController()
    private val autoBeacon = AutoBeaconController()
    private val compassTracker = CompassOffsetTracker()
    private val flashController = FlashBeaconController()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val expLog = ArrayDeque<JSONObject>(MAX_LOG)

    private var flashPromptDialog: BottomSheetDialog? = null
    private var flashPromptPeerId: String? = null
    private var lastBeaconUiKey: String = ""
    private val peerColors = HashMap<String, Int>()
    private val retainedAcousticByPeer = HashMap<String, RetainedAcoustic>()

    private var room: SecureRoom? = null
    private var client: RoomClient? = null
    private var peers: List<RoomClient.Peer> = emptyList()
    private var selectedPeerId: String? = null
    private var userSelectedPeer: Boolean = false
    private var leftSelectedPeerName: String? = null
    private var isActivityResumed = false
    private var roomConnDetail: String = ""
    private var lastRoomStateRefreshMs: Long = 0L

    // User-selectable experiment controls (default band = ultra per Li's decision; Web remains authoritative)
    @Volatile private var selectedBand: RangingEngine.Band = RangingEngine.Band.ULTRA
    @Volatile private var testDistIndex: Int = 0
    @Volatile private var activeRunDistTag: String? = null
    @Volatile private var autoSilenceEnabled: Boolean = true
    private val runRecords = mutableListOf<RunRecord>()
    private var activeRun: RunRecord? = null
    private val peerGpsFixes = HashMap<String, LocalGpsTracker.LocalFix>()
    private val lastLoggedPeerGps = HashMap<String, LocalGpsTracker.LocalFix>()
    private val lastPeerPosTime = HashMap<String, Long>()
    private var askedLocationOnce = false
    @Volatile private var runSteps: Int = 0
    @Volatile private var lastAdoptedConeMs: Long = 0L
    @Volatile private var lastSoundDirShared: Boolean = false

    // Session state (mutated only on UI thread)
    @Volatile private var seekPhase: String = "idle" // idle, asking, waiting_relay, on, locked_hold
    @Volatile private var sessionRole: SoundLockController.Role = SoundLockController.Role.NONE
    @Volatile private var activeMode: String = "beacon" // "beacon" (one-way) or "relay" (v1.5.0 two-way)
    @Volatile private var askId: String? = null
    @Volatile private var seekPartnerId: String? = null
    @Volatile private var pauseRelayId: String? = null
    @Volatile private var isUpdatingBurst: Boolean = false
    private var relay: DualMicRelay? = null
    private var beaconReceiver: BeaconReceiver? = null
    @Volatile private var seekStartedMs: Long = 0L
    @Volatile private var firstHeardMs: Long? = null
    @Volatile private var preFirstMisses: Int = 0
    @Volatile private var firstLockMs: Long? = null
    @Volatile private var heardSlots: Int = 0
    @Volatile private var expectedSlots: Int = 0
    @Volatile private var lastTdoaSummary: String = "等待聲學量測…"
    private var lastHapticMs: Long = 0L
    @Volatile private var lastEstimate: DualMicDirectionSolver.Estimate? = null
    @Volatile private var lastEstimateCalcMs: Long = 0L

    private var pendingPermAction: (() -> Unit)? = null
    private var pendingPermDenied: (() -> Unit)? = null
    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val onGranted = pendingPermAction
        val onDenied = pendingPermDenied
        pendingPermAction = null
        pendingPermDenied = null
        if (granted) {
            onGranted?.invoke()
        } else {
            onDenied?.invoke()
            showToast("權限未授權，無法執行。")
        }
    }

    private val askTimeoutRunnable = Runnable {
        if (seekPhase == "asking") {
            val partnerId = seekPartnerId
            val currentAskId = askId
            val name = peers.firstOrNull { it.id == partnerId }?.name ?: "對方"
            logEvent(
                "ask_timeout",
                JSONObject()
                    .put("partner", name)
                    .put("id", currentAskId ?: JSONObject.NULL),
            )
            if (partnerId != null) autoBeacon.onAskTimeout(partnerId, System.currentTimeMillis())
            stopSeeking(notifyPeer = false, userInitiated = false)
            showToast("$name 沒有回應，請確認對方開著網頁")
        }
    }

    private val waitRelayTimeoutRunnable = Runnable {
        if (sessionRole == SoundLockController.Role.HELP && (seekPhase == "waiting_relay" || seekPhase == "on")) {
            stopSeeking(notifyPeer = true)
            showToast("對方長時間沒有發起聲音量測，已關閉麥克風")
        }
    }

    private val uiTicker = object : Runnable {
        override fun run() {
            refreshRadarFrame()
            mainHandler.postDelayed(this, 33L) // ~30 FPS smooth radar rotation
        }
    }

    private val hideToastRunnable = Runnable {
        txtToast.visibility = View.GONE
        txtDevToast.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        panelJoin = findViewById(R.id.panelJoin)
        panelRoom = findViewById(R.id.panelRoom)
        panelDev = findViewById(R.id.panelDev)
        panelFlashOverlay = findViewById(R.id.panelFlashOverlay)
        txtFlashTitle = findViewById(R.id.txtFlashTitle)
        txtFlashCountdown = findViewById(R.id.txtFlashCountdown)
        btnFlashStop = findViewById(R.id.btnFlashStop)
        btnLeave = findViewById(R.id.btnLeave)
        cardPeerPicker = findViewById(R.id.cardPeerPicker)
        editInvite = findViewById(R.id.editInvite)
        txtRoomState = findViewById(R.id.txtRoomState)
        txtPeerAvatar = findViewById(R.id.txtPeerAvatar)
        txtPeerInfo = findViewById(R.id.txtPeerInfo)
        txtPeerSub = findViewById(R.id.txtPeerSub)
        btnNextPeer = findViewById(R.id.btnNextPeer)
        txtBandBadge = findViewById(R.id.txtBandBadge)
        btnTestDist = findViewById(R.id.btnTestDist)
        btnAutoSilence = findViewById(R.id.btnAutoSilence)
        txtBigDistance = findViewById(R.id.txtBigDistance)
        txtBigDirection = findViewById(R.id.txtBigDirection)
        txtPacketStatus = findViewById(R.id.txtPacketStatus)
        radarView = findViewById(R.id.radarView)
        txtTelemetry = findViewById(R.id.txtTelemetry)
        btnSoundFind = findViewById(R.id.btnSoundFind)
        btnResetSolver = findViewById(R.id.btnResetSolver)
        btnBeacon = findViewById(R.id.btnBeacon)
        txtToast = findViewById(R.id.txtToast)
        txtDevToast = findViewById(R.id.txtDevToast)

        torchFlashEngine = TorchFlashEngine(
            context = this,
            overlayView = panelFlashOverlay,
            titleView = txtFlashTitle,
            countdownView = txtFlashCountdown,
            onAutoExpired = {
                if (flashController.stopFlash()) {
                    client?.setBeacon(null)
                    showToast("閃光發聲 30 秒已自動停止")
                }
            },
        )
        btnFlashStop.setOnClickListener { stopLocalFlash() }
        radarView.onPeerTapped = { tappedId ->
            val chosen = peers.firstOrNull { it.id == tappedId }
            if (chosen != null && chosen.id != selectedPeerId) {
                selectTargetPeer(chosen)
                hapticClick()
            } else if (chosen != null) {
                userSelectedPeer = true
                leftSelectedPeerName = null
                renderPeerBar()
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (panelFlashOverlay.visibility == View.VISIBLE) {
                        stopLocalFlash()
                    } else if (panelDev.visibility == View.VISIBLE) {
                        panelDev.visibility = View.GONE
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            },
        )

        orientation = OrientationHistory(this)
        stepMonitor = StepMonitor(this, orientation) {
            mainHandler.post { handleWalkStep() }
        }
        gpsTracker = LocalGpsTracker(
            context = this,
            onSelfFixLog = { fix ->
                if (room != null) {
                    logEvent(
                        "gps_self",
                        JSONObject().apply {
                            put("provider", fix.provider)
                            put("eastM", round2(fix.eastM))
                            put("northM", round2(fix.northM))
                            put("accM", round1(fix.accM))
                            put("fixTimeMs", fix.fixTimeMs)
                        },
                    )
                }
            },
            onSelfRawFix = { raw ->
                if (room != null && isActivityResumed) {
                    client?.updatePos(raw.lat, raw.lng, raw.accM, raw.fixTimeMs)
                    runOnUiThread { renderRoomState() }
                }
            },
        )

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        editInvite.setText(prefs.getString(KEY_LAST_INVITE, ""))

        findViewById<Button>(R.id.btnDevTools).setOnClickListener {
            panelDev.visibility = View.VISIBLE
        }
        findViewById<Button>(R.id.btnCloseDev).setOnClickListener {
            panelDev.visibility = View.GONE
        }
        findViewById<Button>(R.id.btnProbe).setOnClickListener {
            panelDev.visibility = View.GONE
            stopSeeking(notifyPeer = true)
            startActivity(Intent(this, ProbeActivity::class.java))
        }
        findViewById<Button>(R.id.btnCopyLog).setOnClickListener { copyExperimentLog() }
        findViewById<Button>(R.id.btnShareLog).setOnClickListener { shareExperimentLog() }
        findViewById<Button>(R.id.btnScanQr).setOnClickListener {
            withPermission(Manifest.permission.CAMERA) { openQrScanner() }
        }
        findViewById<Button>(R.id.btnPaste).setOnClickListener { pasteInviteFromClipboard() }
        findViewById<Button>(R.id.btnJoin).setOnClickListener { joinFromInput() }
        btnLeave.setOnClickListener { leaveRoom() }
        btnNextPeer.setOnClickListener { showPeerPickerDialog() }
        cardPeerPicker.setOnClickListener { if (peers.isNotEmpty()) showPeerPickerDialog() }
        txtBigDirection.setOnClickListener {
            val eligibleCount = peers.count { it.online && !it.away && it.soundOk && !it.isApp }
            if (seekPhase == "idle" && ((eligibleCount >= 2 && !userSelectedPeer) || leftSelectedPeerName != null)) {
                showPeerPickerDialog()
            }
        }
        btnTestDist.setOnClickListener {
            testDistIndex = (testDistIndex + 1) % TEST_DIST_OPTIONS.size
            val chosen = TEST_DIST_OPTIONS[testDistIndex]
            activeRunDistTag = chosen
            if (seekPhase != "idle") activeRun?.testDist = chosen
            updateControlButtons()
        }
        btnAutoSilence.setOnClickListener {
            autoSilenceEnabled = !autoSilenceEnabled
            updateControlButtons()
            showToast(if (autoSilenceEnabled) "已開啟：鎖定方向後自動停聲" else "已關閉自動停聲（適合 1/3/5/7m 連續收訊率測試）")
        }
        btnSoundFind.setOnClickListener {
            if (seekPhase != "idle") {
                stopSeeking(notifyPeer = true, userInitiated = true)
            } else {
                val p = selectedPeer()
                if (p?.isApp == true) {
                    showToast("對方也是 App（App 對 App 發聲尚未開放，目前僅支援找網頁端）")
                    return@setOnClickListener
                }
                if (p != null) {
                    userSelectedPeer = true
                    leftSelectedPeerName = null
                }
                withPermission(Manifest.permission.RECORD_AUDIO) { startSeeking(isAuto = false) }
            }
        }
        findViewById<Button>(R.id.btnAimCheck).setOnClickListener { recordAimCheck() }
        btnResetSolver.setOnClickListener {
            if (seekPhase == "locked_hold") {
                wakeFromHold(reason = "manual")
            } else {
                solver.reset()
                if (seekPhase == "on") lockController.beginWakeBurst(sessionRole)
                seekStartedMs = System.currentTimeMillis()
                firstHeardMs = null
                preFirstMisses = 0
                firstLockMs = null
                heardSlots = 0
                expectedSlots = 0
                lastEstimate = if (seekPhase == "idle") null else solver.estimate(seekStartedMs)
                selectedPeerId?.let { retainedAcousticByPeer.remove(it) }
                showToast(if (seekPhase == "idle") "已清除保留的聲音方向。" else "已重置方向與收訊計數，可重新量測。")
            }
        }
        btnBeacon.setOnClickListener { togglePeerBeacon() }
        updateControlButtons()
        styleActionButtons()
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        orientation.start()
        stepMonitor.start()
        if (room != null) {
            client?.setAway(false)
            if (gpsTracker.hasPermission()) {
                gpsTracker.start()
                gpsTracker.bestRawFix()?.let { raw ->
                    client?.updatePos(raw.lat, raw.lng, raw.accM, raw.fixTimeMs)
                }
            }
            renderRoomState()
        }
        mainHandler.post(uiTicker)
    }

    override fun onPause() {
        super.onPause()
        isActivityResumed = false
        mainHandler.removeCallbacks(uiTicker)
        // Re-arm auto-trigger before stopping so returning to foreground within 50 m resumes seamlessly (#30)
        seekPartnerId?.let { if (seekPhase != "idle") autoBeacon.onAppBackgrounded(it) }
        stopSeeking(notifyPeer = true, userInitiated = false)
        // #40: backgrounded mid-prompt -> reply timeout and close; active flash -> stop torch; waiting outgoing -> withdraw
        flashController.cancelOutgoingIfWaiting(System.currentTimeMillis())?.let { waitingId ->
            client?.sendMessage(waitingId, JSONObject().put("kind", "hush").put("mine", true))
        }
        dismissIncomingFlashPrompt(sendTimeout = true)
        stopLocalFlash()
        gpsTracker.stop()
        if (room != null) {
            // Stop sharing location immediately when backgrounded (PR 9 rule)
            client?.setAway(true)
        }
        stepMonitor.stop()
        orientation.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        dismissIncomingFlashPrompt(sendTimeout = false)
        torchFlashEngine.stop()
        stopSeeking(notifyPeer = true)
        client?.leaveAndClose()
    }

    private fun updateControlButtons() {
        val shortBand = if (selectedBand == RangingEngine.Band.ULTRA) "15–19k" else "2–10k"
        txtBandBadge.text = "頻段：$shortBand (${selectedBand.wireName})"
        val distLabel = TEST_DIST_OPTIONS[testDistIndex] ?: "未設"
        btnTestDist.text = "距離：$distLabel"
        btnAutoSilence.text = if (autoSilenceEnabled) "停聲：開" else "停聲：關"
    }

    private fun beginNewRunRecord(mode: String, band: RangingEngine.Band): RunRecord {
        activeRunDistTag = TEST_DIST_OPTIONS[testDistIndex]
        runSteps = 0
        val rec = RunRecord(
            run = runRecords.size + 1,
            startedAtMs = System.currentTimeMillis(),
            mode = mode,
            band = band.wireName,
            testDist = activeRunDistTag,
        )
        synchronized(runRecords) { runRecords.add(rec) }
        activeRun = rec
        return rec
    }

    // ---- Join / Leave Room ----

    private fun openQrScanner() {
        QrScannerDialog(
            context = this,
            onScanned = { text ->
                editInvite.setText(text)
                joinFromInput()
            },
            onError = { err -> showToast(err) },
        ).show()
    }

    private fun pasteInviteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            showToast("剪貼簿是空的")
            return
        }
        editInvite.setText(text)
        if (SecureRoom.parseInviteUrl(text) != null) joinFromInput()
    }

    private fun joinFromInput() {
        val raw = editInvite.text.toString()
        val invite = SecureRoom.parseInviteUrl(raw)
        if (invite == null) {
            showToast("連結格式不正確，需要完整邀請連結（含 /r/代碼#金鑰）")
            return
        }
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LAST_INVITE, "${invite.origin}/r/${invite.code}#${invite.roomKey}").apply()
        val devKey = prefs.getString(KEY_DEVICE, null) ?: SecureRoom.newDeviceKey().also {
            prefs.edit().putString(KEY_DEVICE, it).apply()
        }

        leaveRoom()
        val opened = SecureRoom.open(invite.code, invite.roomKey, devKey)
        room = opened
        solver.reset()
        autoBeacon.reset()
        compassTracker.reset()
        flashController.reset()
        peerColors.clear()
        retainedAcousticByPeer.clear()
        lastBeaconUiKey = ""
        userSelectedPeer = false
        leftSelectedPeerName = null
        lastAdoptedConeMs = 0L
        lastSoundDirShared = false
        gpsTracker.resetOrigin()
        peerGpsFixes.clear()
        lastLoggedPeerGps.clear()
        lastPeerPosTime.clear()
        synchronized(expLog) { expLog.clear() }
        synchronized(runRecords) { runRecords.clear() }
        activeRun = null

        if (gpsTracker.hasPermission()) {
            gpsTracker.start()
        } else if (!askedLocationOnce) {
            askedLocationOnce = true
            withPermission(
                perm = Manifest.permission.ACCESS_FINE_LOCATION,
                onDenied = { showToast("未開啟定位（不影響手動聲音找，但無法顯示 GPS 方向與 50m 自動啟動）") },
            ) {
                if (room != null) {
                    gpsTracker.start()
                    renderRoomState()
                }
            }
        }

        val c = RoomClient(
            wsUrl = invite.wsUrl,
            room = opened,
            myName = MY_NAME,
            listener = object : RoomClient.Listener {
                override fun onConnectionState(connected: Boolean, detail: String) {
                    runOnUiThread {
                        roomConnDetail = detail
                        if (connected && isActivityResumed) {
                            gpsTracker.bestRawFix()?.let { raw ->
                                client?.updatePos(raw.lat, raw.lng, raw.accM, raw.fixTimeMs)
                            }
                        }
                        renderRoomState()
                        renderPeerBar()
                    }
                }

                override fun onPeersChanged(newPeers: List<RoomClient.Peer>) {
                    runOnUiThread {
                        val prevId = selectedPeerId
                        val prevName = peers.firstOrNull { it.id == prevId }?.name
                        peers = newPeers
                        val prevMissing = prevId != null && newPeers.none { it.id == prevId }
                        if (prevId == null || prevMissing) {
                            val wasUserChosen = userSelectedPeer
                            val chosen = newPeers.firstOrNull { it.online && !it.away && it.soundOk && !it.isApp }
                                ?: newPeers.firstOrNull { it.online }
                                ?: newPeers.firstOrNull()
                            selectedPeerId = chosen?.id
                            userSelectedPeer = false
                            // If a user-chosen peer left (#38), pause auto-trigger until user picks a new target
                            if (prevMissing && wasUserChosen && prevName != null) {
                                leftSelectedPeerName = prevName
                            }
                            if (chosen != null || prevMissing) {
                                logEvent(
                                    "peer_switch",
                                    JSONObject()
                                        .put("reason", if (prevMissing) "peer_left" else "auto_initial")
                                        .put("from", prevName ?: JSONObject.NULL)
                                        .put("to", chosen?.name ?: JSONObject.NULL),
                                )
                            }
                        }
                        for (p in newPeers) {
                            autoBeacon.onPeerAwayState(p.id, p.away)
                            flashController.onPeerBeaconUpdated(p.id, p.beacon)
                            colorForPeer(p.id)
                            val pos = p.pos ?: continue
                            if (lastPeerPosTime[p.id] == pos.fixTimeMs) continue
                            val local = gpsTracker.projectPeer(pos.lat, pos.lng, pos.accM, pos.fixTimeMs) ?: continue
                            lastPeerPosTime[p.id] = pos.fixTimeMs
                            peerGpsFixes[p.id] = local
                            if (LocalGpsTracker.LocalOrigin.shouldLogFix(lastLoggedPeerGps[p.id], local)) {
                                lastLoggedPeerGps[p.id] = local
                                logEvent(
                                    "gps_peer",
                                    JSONObject().apply {
                                        put("peer", p.name)
                                        put("eastM", round2(local.eastM))
                                        put("northM", round2(local.northM))
                                        put("accM", round1(local.accM))
                                        put("fixTimeMs", local.fixTimeMs)
                                    },
                                )
                            }
                        }
                        renderPeerBar()
                    }
                }

                override fun onMessage(fromId: String, senderName: String, body: JSONObject) {
                    runOnUiThread { handlePeerMessage(fromId, senderName, body) }
                }

                override fun onPeerGone(peerId: String) {
                    runOnUiThread {
                        peerColors.remove(peerId)
                        retainedAcousticByPeer.remove(peerId)
                        flashController.onPeerGone(peerId)
                        if (flashPromptPeerId == peerId) dismissIncomingFlashPrompt(sendTimeout = false)
                        if (seekPartnerId == peerId) {
                            autoBeacon.onPeerEnded(peerId, System.currentTimeMillis())
                            stopSeeking(notifyPeer = false, userInitiated = false)
                            showToast("對方已離開房間")
                        }
                    }
                }
            },
        )
        client = c
        c.start()

        panelJoin.visibility = View.GONE
        panelRoom.visibility = View.VISIBLE
        txtRoomState.visibility = View.VISIBLE
        btnLeave.visibility = View.VISIBLE
        renderRoomState()
        renderPeerBar()
        showToast("")
    }

    private fun leaveRoom() {
        flashController.cancelOutgoingIfWaiting(System.currentTimeMillis())?.let { waitingId ->
            client?.sendMessage(waitingId, JSONObject().put("kind", "hush").put("mine", true))
        }
        dismissIncomingFlashPrompt(sendTimeout = true)
        stopLocalFlash()
        stopSeeking(notifyPeer = true, userInitiated = false)
        autoBeacon.reset()
        compassTracker.reset()
        flashController.reset()
        peerColors.clear()
        retainedAcousticByPeer.clear()
        lastBeaconUiKey = ""
        userSelectedPeer = false
        leftSelectedPeerName = null
        lastAdoptedConeMs = 0L
        lastSoundDirShared = false
        roomConnDetail = ""
        gpsTracker.stop()
        gpsTracker.resetOrigin()
        peerGpsFixes.clear()
        lastLoggedPeerGps.clear()
        lastPeerPosTime.clear()
        client?.leaveAndClose()
        client = null
        room = null
        peers = emptyList()
        selectedPeerId = null
        userSelectedPeer = false
        panelRoom.visibility = View.GONE
        panelDev.visibility = View.GONE
        txtRoomState.visibility = View.INVISIBLE
        btnLeave.visibility = View.GONE
        panelJoin.visibility = View.VISIBLE
    }

    private fun renderRoomState() {
        val raw = gpsTracker.bestRawFix()
        val locTag = when {
            !isActivityResumed -> "已暫停"
            !gpsTracker.hasPermission() -> "無定位"
            raw != null -> "±${raw.accM.roundToInt()}m"
            else -> "定位中…"
        }
        val connTag = when {
            client?.isConnected() == true -> room?.code?.uppercase() ?: "線上"
            roomConnDetail.isNotEmpty() -> roomConnDetail
            else -> "連線中…"
        }
        txtRoomState.text = "$connTag · $locTag"
    }

    private fun colorForPeer(peerId: String): Int {
        peerColors[peerId]?.let { return it }
        val used = peerColors.values.toSet()
        val picked = GeoRelate.PEER_COLORS.firstOrNull { it !in used }
            ?: GeoRelate.PEER_COLORS[peerColors.size % GeoRelate.PEER_COLORS.size]
        peerColors[peerId] = picked
        return picked
    }

    private fun selectedPeer(): RoomClient.Peer? = peers.firstOrNull { it.id == selectedPeerId }

    private fun peerById(id: String?): RoomClient.Peer? = id?.let { target -> peers.firstOrNull { it.id == target } }

    private fun showPeerPickerDialog() {
        val currentPeers = peers
        if (currentPeers.isEmpty()) {
            showToast("房間裡還沒有其他人")
            return
        }
        val nowMs = System.currentTimeMillis()
        val selfGps = gpsTracker.bestSelfFix(nowMs)
        val sheet = BottomSheetDialog(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(22))
        }

        // Drag handle pill
        val handle = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat()
                setColor(0xFF3A5245.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        }
        root.addView(handle)

        // Sheet header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        headerRow.addView(
            TextView(this).apply {
                text = "選擇要找的對象"
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                setTextColor(0xFFECF5F0.toInt())
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        headerRow.addView(
            TextView(this).apply {
                text = "房內 ${currentPeers.size} 人"
                textSize = 12f
                setTextColor(0xFF9AB3A4.toInt())
            },
        )
        root.addView(headerRow)

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        for (p in currentPeers) {
            val isSelected = p.id == selectedPeerId
            val pColor = colorForPeer(p.id)
            val kind = if (p.isApp) "App" else "網頁"
            val status = when {
                !p.online -> "已斷線"
                p.away -> "螢幕關閉／背景"
                p.beacon != null -> "閃光發聲中"
                p.isApp -> "暫僅支援找網頁"
                p.soundOk -> "支援無聲找"
                else -> "僅 GPS／閃光"
            }
            val peerFix = peerGpsFixes[p.id]
            val distStr = if (selfGps != null && peerFix != null) {
                GeoRelate.describeDistance(GeoRelate.relate(selfGps, peerFix, nowMs))
            } else {
                null
            }

            val card = MaterialCardView(this).apply {
                radius = dp(14).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(if (isSelected) 0xFF123024.toInt() else 0xFF18241E.toInt())
                strokeColor = if (isSelected) pColor else 0xFF24362C.toInt()
                strokeWidth = if (isSelected) dp(1.5f) else dp(1)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    selectTargetPeer(p)
                    sheet.dismiss()
                }
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                setPadding(dp(12), dp(11), dp(12), dp(11))
            }

            val avatar = TextView(this).apply {
                text = p.name.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
                gravity = Gravity.CENTER
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(0xFFFFFFFF.toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(pColor)
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                    marginEnd = dp(12)
                }
            }
            row.addView(avatar)

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(
                TextView(this).apply {
                    text = p.name
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(0xFFECF5F0.toInt())
                    maxLines = 1
                },
            )
            infoCol.addView(
                TextView(this).apply {
                    text = "$kind · $status"
                    textSize = 12f
                    setTextColor(
                        when {
                            !p.online || p.away -> 0xFF7D9085.toInt()
                            p.soundOk && !p.isApp -> 0xFF86EFAC.toInt()
                            else -> 0xFF9AB3A4.toInt()
                        },
                    )
                    maxLines = 1
                },
            )
            row.addView(infoCol)

            val rightCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(8) }
            }
            if (distStr != null) {
                rightCol.addView(
                    TextView(this).apply {
                        text = distStr
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(0xFFFBBF24.toInt())
                    },
                )
            }
            if (isSelected) {
                rightCol.addView(
                    TextView(this).apply {
                        text = "✓ 目前對象"
                        textSize = 11f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(0xFF34D399.toInt())
                    },
                )
            }
            row.addView(rightCol)

            card.addView(row)
            listBox.addView(card)
        }

        val scroll = ScrollView(this).apply {
            addView(listBox)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        root.addView(scroll)

        val cancelBtn = MaterialButton(this).apply {
            text = "關閉"
            textSize = 14f
            isAllCaps = false
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(14)
            setTextColor(0xFF9AB3A4.toInt())
            backgroundTintList = ColorStateList.valueOf(0xFF18241E.toInt())
            strokeColor = ColorStateList.valueOf(0xFF2B4034.toInt())
            strokeWidth = dp(1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46),
            ).apply { topMargin = dp(6) }
            setOnClickListener { sheet.dismiss() }
        }
        root.addView(cancelBtn)

        sheet.setContentView(root)
        sheet.show()
    }

    private fun selectTargetPeer(nextPeer: RoomClient.Peer) {
        val prevPeer = selectedPeer()
        val nowMs = System.currentTimeMillis()
        // #40 A: if we were waiting on an outgoing flash call to the old peer, withdraw it cleanly
        if (prevPeer != null && prevPeer.id != nextPeer.id) {
            flashController.cancelOutgoingIfWaiting(nowMs, onlyForPeerId = prevPeer.id)?.let { oldId ->
                client?.sendMessage(oldId, JSONObject().put("kind", "hush").put("mine", true))
            }
        }
        val toStop = autoBeacon.planPeerSwitch(seekPhase, seekPartnerId, askId, nextPeer.id, compassTracker)
        if (toStop != null) {
            // Stop previous peer's sound session cleanly so displayed peer and active sound peer always match (#36)
            stopSeeking(notifyPeer = true, userInitiated = false)
        }
        selectedPeerId = nextPeer.id
        userSelectedPeer = true
        leftSelectedPeerName = null
        logEvent(
            "peer_switch",
            JSONObject()
                .put("reason", "user")
                .put("from", prevPeer?.name ?: JSONObject.NULL)
                .put("to", nextPeer.name),
        )
        renderPeerBar()
    }

    private fun renderPeerBar() {
        val p = selectedPeer()
        btnNextPeer.visibility = if (peers.isNotEmpty()) View.VISIBLE else View.GONE
        btnNextPeer.text = if (peers.size > 1) "切換 (${peers.size}) ▾" else "對象 ▾"
        if (p == null) {
            txtPeerAvatar.text = "?"
            txtPeerAvatar.setTextColor(0xFF34D399.toInt())
            txtPeerAvatar.setBackgroundResource(R.drawable.bg_avatar_circle)
            txtPeerInfo.text = "等待對方加入…"
            txtPeerSub.text = ""
            btnSoundFind.isEnabled = seekPhase != "idle"
            btnBeacon.isEnabled = false
            updateBeaconButtonState(System.currentTimeMillis(), force = true)
            styleActionButtons()
            return
        }
        val kindTag = if (p.isApp) "App" else "網頁"
        val stateText = when {
            !p.online -> "斷線"
            p.away -> "背景"
            p.beacon != null -> "閃光中"
            p.isApp -> "App"
            else -> kindTag
        }
        val eligibleCount = peers.count { it.online && !it.away && it.soundOk && !it.isApp }
        if (eligibleCount >= 2 && !userSelectedPeer && seekPhase == "idle") {
            txtPeerAvatar.text = "${peers.size}"
            txtPeerAvatar.setTextColor(0xFF34D399.toInt())
            txtPeerAvatar.setBackgroundResource(R.drawable.bg_avatar_circle)
            txtPeerInfo.text = "選擇對象"
            txtPeerSub.text = "房內 ${peers.size} 人"
        } else {
            val pColor = colorForPeer(p.id)
            txtPeerAvatar.text = p.name.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            txtPeerAvatar.setTextColor(0xFFFFFFFF.toInt())
            txtPeerAvatar.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pColor)
            }
            txtPeerInfo.text = p.name
            txtPeerSub.text = stateText
        }
        val canTalk = p.online && !p.away && (client?.isConnected() == true)
        btnSoundFind.isEnabled = seekPhase != "idle" || (canTalk && p.soundOk && !p.isApp)
        updateBeaconButtonState(System.currentTimeMillis(), force = true)
        styleActionButtons()
    }

    private fun updateBeaconButtonState(nowMs: Long, force: Boolean = false) {
        val p = selectedPeer()
        val canTalk = p != null && p.online && !p.away && (client?.isConnected() == true)
        val outStatus = if (p != null) flashController.outgoingStatus(p.id, nowMs) else FlashBeaconController.OutgoingStatus.IDLE
        val label: String
        val enabled: Boolean
        when {
            p == null || !canTalk -> {
                label = "閃光叫"
                enabled = false
            }
            p.beacon == "called" -> {
                label = "停閃光"
                enabled = true
            }
            p.beacon == "self" -> {
                label = "對方閃光中"
                enabled = false
            }
            outStatus == FlashBeaconController.OutgoingStatus.SENT -> {
                label = "已送出…"
                enabled = false
            }
            outStatus == FlashBeaconController.OutgoingStatus.ASKING -> {
                label = "等對方允許"
                enabled = false
            }
            outStatus == FlashBeaconController.OutgoingStatus.REFUSED -> {
                label = "對方拒絕了"
                enabled = false
            }
            outStatus == FlashBeaconController.OutgoingStatus.BUSY -> {
                label = "對方正在忙"
                enabled = true
            }
            outStatus == FlashBeaconController.OutgoingStatus.NO_REPLY -> {
                label = "沒回應再試"
                enabled = true
            }
            else -> {
                label = "閃光叫"
                enabled = true
            }
        }
        val key = "$label|$enabled|${p?.beacon}|$outStatus"
        if (!force && key == lastBeaconUiKey) return
        lastBeaconUiKey = key
        btnBeacon.text = label
        btnBeacon.isEnabled = enabled
        styleActionButtons()
    }

    private fun styleActionButtons() {
        val activeSound = seekPhase != "idle"
        if (activeSound) {
            btnSoundFind.backgroundTintList = ColorStateList.valueOf(0xFFDC2626.toInt())
            btnSoundFind.setTextColor(0xFFFFFFFF.toInt())
        } else if (btnSoundFind.isEnabled) {
            btnSoundFind.backgroundTintList = ColorStateList.valueOf(0xFF10B981.toInt())
            btnSoundFind.setTextColor(0xFF042115.toInt())
        } else {
            btnSoundFind.backgroundTintList = ColorStateList.valueOf(0xFF1A2620.toInt())
            btnSoundFind.setTextColor(0xFF60786B.toInt())
        }

        if (seekPhase == "locked_hold") {
            btnResetSolver.backgroundTintList = ColorStateList.valueOf(0xFF123426.toInt())
            btnResetSolver.strokeColor = ColorStateList.valueOf(0xFF10B981.toInt())
            btnResetSolver.setTextColor(0xFFA7F3D0.toInt())
        } else {
            btnResetSolver.backgroundTintList = ColorStateList.valueOf(0xFF18241E.toInt())
            btnResetSolver.strokeColor = ColorStateList.valueOf(0xFF324A3C.toInt())
            btnResetSolver.setTextColor(0xFFECF5F0.toInt())
        }

        val callingBeacon = selectedPeer()?.beacon == "called"
        when {
            callingBeacon -> {
                btnBeacon.backgroundTintList = ColorStateList.valueOf(0xFFD97706.toInt())
                btnBeacon.strokeColor = ColorStateList.valueOf(0xFFF59E0B.toInt())
                btnBeacon.setTextColor(0xFF1A1002.toInt())
            }
            !btnBeacon.isEnabled -> {
                btnBeacon.backgroundTintList = ColorStateList.valueOf(0xFF131C17.toInt())
                btnBeacon.strokeColor = ColorStateList.valueOf(0xFF1F2D25.toInt())
                btnBeacon.setTextColor(0xFF566B5F.toInt())
            }
            else -> {
                btnBeacon.backgroundTintList = ColorStateList.valueOf(0xFF18241E.toInt())
                btnBeacon.strokeColor = ColorStateList.valueOf(0xFF324A3C.toInt())
                btnBeacon.setTextColor(0xFFECF5F0.toInt())
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()

    // ---- Sound Session Control (One-Way Beacon + v1.5.0 Two-Way Fallback) ----

    private fun startSeeking(preserveHeldEstimate: Boolean = false, isAuto: Boolean = false) {
        val peer = (if (preserveHeldEstimate) peerById(seekPartnerId) else null) ?: selectedPeer() ?: return
        val c = client ?: return
        if (!peer.online || peer.away) {
            if (!isAuto) showToast("對方不在線上或已關閉螢幕")
            return
        }
        if (peer.isApp) {
            if (!isAuto) showToast("對方也是 App（App 對 App 發聲尚未開放，目前僅支援找網頁端）")
            return
        }
        if (!isAuto) autoBeacon.onManualStart(peer.id)
        if (!preserveHeldEstimate) {
            stopSeeking(notifyPeer = false, userInitiated = false)
            solver.reset()
            lockController.startSession(SoundLockController.Role.BEACON)
            lastEstimate = null
            isUpdatingBurst = false
        } else {
            cancelSessionTimers()
            stopAudioEngines()
            solver.resetCones()
            lockController.beginWakeBurst(SoundLockController.Role.BEACON)
            isUpdatingBurst = true
        }

        firstHeardMs = null
        preFirstMisses = 0
        firstLockMs = null
        lastAdoptedConeMs = 0L
        lastSoundDirShared = false
        compassTracker.resetSendThrottle()
        heardSlots = 0
        expectedSlots = 0
        seekStartedMs = System.currentTimeMillis()
        sessionRole = SoundLockController.Role.BEACON
        activeMode = "beacon"
        seekPartnerId = peer.id
        selectedPeerId = peer.id
        askId = SecureRoom.newRoomKey()
        pauseRelayId = null
        seekPhase = "asking"

        btnSoundFind.text = "取消等待"
        btnResetSolver.text = "重置"
        setFloatingHint(if (isAuto) "自動連線中…" else "等待 ${peer.name} 回應…", 0xFF7DD3FC.toInt())
        lastTdoaSummary = if (isAuto) "自動觸發單向無聲定位…" else "等待對方同意並開始單向發聲…"
        txtTelemetry.text = lastTdoaSummary
        renderPeerBar()

        c.sendMessage(
            peer.id,
            JSONObject().apply {
                put("kind", "sound-ask")
                put("id", askId)
                put("mode", "beacon")
                if (isAuto) put("auto", true)
            },
        )
        mainHandler.removeCallbacks(askTimeoutRunnable)
        mainHandler.postDelayed(askTimeoutRunnable, ASK_TIMEOUT_MS)
        logEvent(
            "seek_ask",
            JSONObject()
                .put("partner", peer.name)
                .put("askId", askId)
                .put("mode", "beacon")
                .put("auto", isAuto),
        )
    }

    private fun stopAudioEngines() {
        relay?.stop()
        relay = null
        beaconReceiver?.stop()
        beaconReceiver = null
    }

    private fun stopSeeking(
        notifyPeer: Boolean,
        keepDisplayedEstimate: Boolean = false,
        userInitiated: Boolean = false,
    ) {
        cancelSessionTimers()
        val nowMs = System.currentTimeMillis()
        val partner = seekPartnerId
        val id = askId
        // Retain last known acoustic direction, bright arc & packet counts so stopping never wipes useful info!
        val snapshot = lockController.heldEstimate
            ?: lastEstimate?.takeIf { it.locked || (it.coneCount > 0 && it.axisSpreadDeg >= 30.0 && it.rawErrorDeg <= 45) }
        if (partner != null && (snapshot != null || expectedSlots > 0 || heardSlots > 0)) {
            retainedAcousticByPeer[partner] = RetainedAcoustic(
                azimuthDeg = snapshot?.azimuthDeg,
                errorDeg = snapshot?.errorDeg ?: 90,
                stoppedAtMs = nowMs,
                lastHeardMs = lastAdoptedConeMs.takeIf { it > 0L } ?: nowMs,
                distM = snapshot?.aroundMeters ?: snapshot?.meters,
                heatmap = snapshot?.heatmap?.copyOf(),
                heardPackets = heardSlots,
                expectedPackets = expectedSlots,
                bandLabel = selectedBand.label,
            )
        }
        if (userInitiated && partner != null) {
            autoBeacon.onUserStopped(partner)
        }
        stopAudioEngines()
        if (notifyPeer && partner != null && id != null && seekPhase != "idle") {
            client?.sendMessage(
                partner,
                JSONObject().apply {
                    put("kind", "sound-end")
                    put("id", id)
                },
            )
        }
        seekPhase = "idle"
        sessionRole = SoundLockController.Role.NONE
        seekPartnerId = null
        askId = null
        pauseRelayId = null
        isUpdatingBurst = false
        lastAdoptedConeMs = 0L
        lastSoundDirShared = false
        compassTracker.resetSendThrottle()
        lockController.reset()
        if (!keepDisplayedEstimate) {
            lastEstimate = null
        }
        btnSoundFind.text = "用聲音找"
        btnResetSolver.text = "重置"
        renderPeerBar()
    }

    private fun cancelSessionTimers() {
        mainHandler.removeCallbacks(askTimeoutRunnable)
        mainHandler.removeCallbacks(waitRelayTimeoutRunnable)
    }

    private fun resetHelpIdleWatchdog() {
        mainHandler.removeCallbacks(waitRelayTimeoutRunnable)
        mainHandler.postDelayed(waitRelayTimeoutRunnable, RELAY_IDLE_TIMEOUT_MS)
    }

    private fun handlePeerMessage(fromId: String, senderName: String, body: JSONObject) {
        val kind = body.optString("kind")
        val nowMs = System.currentTimeMillis()
        // #40 A & B: flash beacon messages may arrive from any peer, so handle BEFORE `seekPartnerId` check!
        when (kind) {
            "call" -> {
                handleIncomingFlashCall(fromId, senderName, body.optBoolean("more", false), nowMs)
                return
            }
            "call-ask", "call-no" -> {
                val why = if (kind == "call-no") body.optString("why", "refused") else null
                if (flashController.onOutgoingCallReply(fromId, kind, why, nowMs)) {
                    when {
                        kind == "call-ask" -> showToast("已送出閃光請求，等 $senderName 按「允許」…")
                        why == "refused" -> showToast("$senderName 拒絕了閃光發聲請求")
                        why == "busy" -> showToast("$senderName 目前正在忙，請稍後再試")
                        why == "timeout" -> showToast("$senderName 沒有回應閃光請求")
                    }
                    updateBeaconButtonState(nowMs, force = true)
                }
                return
            }
            "hush" -> {
                val res = flashController.onIncomingHush(fromId, body.optBoolean("mine", false))
                if (res.closedPrompt) dismissIncomingFlashPrompt(sendTimeout = false)
                if (res.stoppedFlash) {
                    torchFlashEngine.stop()
                    client?.setBeacon(null)
                    showToast("$senderName 已停止你的閃光發聲")
                }
                return
            }
            "tick" -> {
                val t = body.optDouble("t", Double.NaN)
                val passed = flashController.passedForTick(t, SystemClock.elapsedRealtime())
                if (passed != null) {
                    client?.sendMessage(
                        fromId,
                        JSONObject().apply {
                            put("kind", "tock")
                            put("t", t)
                            put("passed", passed)
                        },
                    )
                }
                return
            }
            "sound-ask" -> {
                handleIncomingSoundAsk(fromId, senderName, body)
                return
            }
        }
        if (fromId != seekPartnerId) return

        when (kind) {
            "sound-yes" -> {
                if (seekPhase == "asking" && body.optString("id") == askId) {
                    mainHandler.removeCallbacks(askTimeoutRunnable)
                    autoBeacon.onPeerAccepted(fromId)
                    val isBeacon = body.optString("mode") == "beacon"
                    if (isBeacon) {
                        // Authoritative emitter band comes from Web!
                        if (body.has("band")) {
                            selectedBand = RangingEngine.Band.fromWire(body.optString("band"))
                            updateControlButtons()
                        }
                        activeMode = "beacon"
                        sessionRole = SoundLockController.Role.BEACON
                        if (!isUpdatingBurst) lockController.startSession(SoundLockController.Role.BEACON)
                        beginBeaconReceiver(fromId, senderName, selectedBand)
                    } else {
                        // Legacy v1.5.0 Web fallback -> two-way DualMicRelay (2-10 kHz)
                        activeMode = "relay"
                        selectedBand = RangingEngine.Band.V1
                        updateControlButtons()
                        sessionRole = SoundLockController.Role.SEEK
                        if (!isUpdatingBurst) {
                            lockController.startSession(SoundLockController.Role.SEEK)
                        } else {
                            lockController.beginWakeBurst(SoundLockController.Role.SEEK)
                        }
                        beginInitiatorRelay(fromId, senderName)
                    }
                }
            }
            "sound-no" -> {
                if (body.optString("id") == askId) {
                    val why = body.optString("why", "refused")
                    logEvent(
                        "sound_no",
                        JSONObject()
                            .put("partner", senderName)
                            .put("id", askId ?: JSONObject.NULL)
                            .put("why", why),
                    )
                    when (why) {
                        "refused", "web" -> autoBeacon.onPeerRefused(fromId)
                        "busy" -> autoBeacon.onPeerBusy(fromId, System.currentTimeMillis())
                        "speaker" -> autoBeacon.onPeerSpeakerBlocked(fromId)
                    }
                    val reasonText = when (why) {
                        "refused" -> "$senderName 沒有同意"
                        "mic" -> "$senderName 的手機打不開麥克風"
                        "speaker" -> "$senderName 的瀏覽器不准發聲，請對方再點一下"
                        "busy" -> "$senderName 正在和別人用聲音找（30 秒後再試）"
                        "web" -> "$senderName 的裝置尚未支援此模式"
                        else -> "$senderName 無法開始聲音找（$why）"
                    }
                    stopSeeking(notifyPeer = false, userInitiated = false)
                    showToast(reasonText)
                }
            }
            "sound-end" -> {
                if (body.optString("id") == askId) {
                    val peerAway = peerById(fromId)?.away == true
                    logEvent(
                        "sound_end",
                        JSONObject()
                            .put("partner", senderName)
                            .put("id", askId ?: JSONObject.NULL)
                            .put("peerAway", peerAway),
                    )
                    // Treat sound-end like busy (30s retry); if peer explicitly clicked Stop, Web replies `refused` (#28 §1)
                    autoBeacon.onPeerEnded(fromId, System.currentTimeMillis())
                    stopSeeking(notifyPeer = false, userInitiated = false)
                    showToast(if (peerAway) "$senderName 暫時切到背景" else "$senderName 關閉了聲音")
                }
            }
            "relay" -> {
                if (sessionRole == SoundLockController.Role.HELP && (seekPhase == "waiting_relay" || seekPhase == "on")) {
                    handleIncomingRelay(fromId, senderName, body)
                }
            }
            "gap" -> {
                if (seekPhase == "on" && sessionRole == SoundLockController.Role.SEEK) {
                    relay?.onPeerGapMessage(body)
                }
            }
        }
    }

    private fun handleIncomingSoundAsk(fromId: String, senderName: String, body: JSONObject) {
        val incomingAskId = body.optString("id")
        if (incomingAskId.isEmpty() || !isActivityResumed) return
        // App-to-App emitter is not implemented yet (#26 §5): decline so two Apps never listen in silence
        if (peerById(fromId)?.isApp == true) {
            sendSoundNo(fromId, incomingAskId, "web")
            return
        }
        val isBeacon = body.optString("mode") == "beacon"
        val incomingBand = if (body.has("band")) {
            RangingEngine.Band.fromWire(body.optString("band"))
        } else {
            RangingEngine.Band.V1
        }

        // Busy with a different peer -> decline cleanly
        if (seekPhase != "idle" && seekPartnerId != fromId) {
            sendSoundNo(fromId, incomingAskId, "busy")
            return
        }

        // Crossed sound-ask with the same peer:
        //  - Beacon mode (CONTRACT §3): Web always yields to App's askId -> ignore Web's crossed ask.
        //  - Legacy v1.5.0 two-way mode: compare askId lexicographically.
        if (seekPhase == "asking" && seekPartnerId == fromId) {
            if (isBeacon) return
            val myId = askId ?: ""
            if (incomingAskId > myId) {
                return
            }
            mainHandler.removeCallbacks(askTimeoutRunnable)
        } else if (seekPhase != "idle" && seekPartnerId == fromId) {
            cancelSessionTimers()
            stopAudioEngines()
        }

        selectedPeerId = fromId
        renderPeerBar()

        withPermission(
            perm = Manifest.permission.RECORD_AUDIO,
            onDenied = { sendSoundNo(fromId, incomingAskId, "mic") },
        ) {
            if (!isActivityResumed || client == null) {
                sendSoundNo(fromId, incomingAskId, "busy")
                return@withPermission
            }
            if (isBeacon) {
                acceptIncomingBeaconAsk(fromId, senderName, incomingAskId, incomingBand)
            } else {
                acceptIncomingLegacyAsk(fromId, senderName, incomingAskId)
            }
        }
    }

    private fun sendSoundNo(toId: String, id: String, why: String) {
        client?.sendMessage(
            toId,
            JSONObject().apply {
                put("kind", "sound-no")
                put("id", id)
                put("why", why)
            },
        )
    }

    /** Web initiated `mode: "beacon"`: App adopts Web's band, replies `sound-yes`, and immediately drives `relay`. */
    private fun acceptIncomingBeaconAsk(
        fromId: String,
        senderName: String,
        incomingAskId: String,
        webBand: RangingEngine.Band,
    ) {
        cancelSessionTimers()
        stopAudioEngines()

        selectedBand = webBand
        updateControlButtons()

        solver.reset()
        lockController.startSession(SoundLockController.Role.BEACON)
        sessionRole = SoundLockController.Role.BEACON
        activeMode = "beacon"
        seekPartnerId = fromId
        askId = incomingAskId
        pauseRelayId = null
        isUpdatingBurst = false
        firstHeardMs = null
        preFirstMisses = 0
        firstLockMs = null
        lastAdoptedConeMs = 0L
        lastSoundDirShared = false
        compassTracker.resetSendThrottle()
        heardSlots = 0
        expectedSlots = 0
        lastEstimate = null

        client?.sendMessage(
            fromId,
            JSONObject().apply {
                put("kind", "sound-yes")
                put("id", incomingAskId)
                put("mode", "beacon")
            },
        )
        logEvent(
            "beacon_yes",
            JSONObject()
                .put("partner", senderName)
                .put("askId", incomingAskId)
                .put("band", webBand.wireName),
        )
        showToast("$senderName 開啟單向聲音（${webBand.label}），App 雙麥收音中")
        beginBeaconReceiver(fromId, senderName, webBand)
    }

    /** Legacy v1.5.0 Web initiated two-way `sound-ask`: App responds as `mine = 1`. */
    private fun acceptIncomingLegacyAsk(fromId: String, senderName: String, incomingAskId: String) {
        cancelSessionTimers()
        stopAudioEngines()

        selectedBand = RangingEngine.Band.V1
        updateControlButtons()

        solver.reset()
        lockController.startSession(SoundLockController.Role.HELP)
        sessionRole = SoundLockController.Role.HELP
        activeMode = "relay"
        seekPartnerId = fromId
        askId = incomingAskId
        pauseRelayId = null
        seekPhase = "waiting_relay"
        isUpdatingBurst = false
        seekStartedMs = System.currentTimeMillis()
        firstLockMs = null
        heardSlots = 0
        expectedSlots = 0
        lastEstimate = null

        client?.sendMessage(
            fromId,
            JSONObject().apply {
                put("kind", "sound-yes")
                put("id", incomingAskId)
            },
        )
        resetHelpIdleWatchdog()

        btnSoundFind.text = "停止聲音"
        btnResetSolver.text = "重置"
        setFloatingHint("準備接收對方聲音…", 0xFF7DD3FC.toInt())
        lastTdoaSummary = "等待對方發起排程…"
        txtTelemetry.text = lastTdoaSummary
        renderPeerBar()
        showToast("$senderName 發起用聲音找，App 自動開啟雙麥測向")
        logEvent("help_yes", JSONObject().put("partner", senderName).put("askId", incomingAskId))
    }

    private fun handleIncomingRelay(fromId: String, senderName: String, body: JSONObject) {
        val rid = body.optString("id")
        val lim = body.optInt("limit", -1)
        val late = body.optDouble("late", 0.0).takeIf { it.isFinite() } ?: 0.0
        if (rid.isEmpty() || lim < 0) return

        resetHelpIdleWatchdog()
        val current = relay
        if (current != null && current.relayId == rid) {
            current.extendLimit(lim)
            return
        }
        if (lim == 0) {
            current?.stop()
            relay = null
            return
        }
        current?.stop()
        relay = null
        beginResponderRelay(fromId, senderName, rid, late, lim)
    }

    // ---- One-Way Listen-Only Beacon Engine ----

    private fun beginBeaconReceiver(partnerId: String, partnerName: String, band: RangingEngine.Band) {
        val currentRoom = room ?: return
        val c = client ?: return
        stopAudioEngines()
        seekPhase = "on"
        seekStartedMs = System.currentTimeMillis()
        val runRec = beginNewRunRecord("beacon", band)
        btnSoundFind.text = "停止聲音"
        btnResetSolver.text = "重置"
        setFloatingHint(if (isUpdatingBurst) "更新方向中…" else "慢慢轉動手機", 0xFF7DD3FC.toInt())
        renderPeerBar()

        lateinit var created: BeaconReceiver
        created = BeaconReceiver(
            roomKey = currentRoom.roomKey,
            band = band,
            sendRelayMessage = { body -> c.sendMessage(partnerId, body) },
            listener = object : BeaconReceiver.Listener {
                override fun onChirpResult(event: BeaconReceiver.ChirpEvent) {
                    val pose = orientation.poseAt(event.atNano) ?: orientation.latest
                    val nowMs = System.currentTimeMillis()
                    val accepted = if (pose != null) {
                        solver.addCone(
                            DualMicDirectionSolver.ConeObservation(
                                atMs = nowMs,
                                pathDiffCm = event.tdoa.pathDiffCm,
                                micX = pose.micX,
                                micY = pose.micY,
                                micZ = pose.micZ,
                                chirpsAgree = 1,
                                sharpness = event.tdoa.sharpness,
                                clear = event.tdoa.clear,
                                highLowTiltDb = 0.0,
                                clipped = event.tdoa.clipped,
                                weight = DualMicDirectionSolver.SINGLE_CHIRP_WEIGHT,
                                singleChirp = true,
                            ),
                        )
                    } else {
                        false
                    }
                    if (accepted) lastAdoptedConeMs = nowMs
                    val est = solver.estimate(nowMs)
                    if (est.locked && firstLockMs == null) firstLockMs = nowMs - seekStartedMs
                    lastEstimate = est
                    lastEstimateCalcMs = nowMs

                    logEvent(
                        "chirp_tdoa",
                        JSONObject().apply {
                            put("run", runRec.run)
                            put("slot", event.slot)
                            put("k", event.chirpIndex)
                            put("band", event.band.wireName)
                            put("state", event.searchState.name)
                            put("pathDiffCm", round2(event.tdoa.pathDiffCm))
                            put("sharp", round2(event.tdoa.sharpness))
                            put("snrDb", event.tdoa.snrDb)
                            put("clear", event.tdoa.clear)
                            put("clipped", event.tdoa.clipped)
                            put("accepted", accepted)
                            if (pose != null) {
                                put("micX", round3(pose.micX))
                                put("micY", round3(pose.micY))
                                put("micZ", round3(pose.micZ))
                            }
                            put("estAz", round1(est.azimuthDeg))
                            put("estErrRaw", est.rawErrorDeg)
                            put("locked", est.locked)
                            put("axisSpread", round1(est.axisSpreadDeg))
                        },
                    )
                    runOnUiThread {
                        if (beaconReceiver !== created || seekPhase != "on") return@runOnUiThread
                        radarView.pulseChirp(nowMs)
                    }
                }

                override fun onSlotResult(event: BeaconReceiver.SlotEvent) {
                    val pose = orientation.poseAt(event.atNano) ?: orientation.latest
                    val nowMs = System.currentTimeMillis()

                    var est: DualMicDirectionSolver.Estimate? = null
                    if (event.heard && event.tdoa != null) {
                        // Avoid double-counting: VERIFYING/LOCKED already added 4x 0.25-weight single-chirp observations (#42 A)
                        if (!event.streamedPerChirp && pose != null) {
                            val accepted = solver.addCone(
                                DualMicDirectionSolver.ConeObservation(
                                    atMs = nowMs,
                                    pathDiffCm = event.tdoa.pathDiffCm,
                                    micX = pose.micX,
                                    micY = pose.micY,
                                    micZ = pose.micZ,
                                    chirpsAgree = event.tdoa.chirpsAgree,
                                    sharpness = event.tdoa.sharpness,
                                    clear = event.clear,
                                    highLowTiltDb = event.tdoa.highLowTiltDb,
                                    clipped = event.tdoa.clipped,
                                ),
                            )
                            if (accepted) lastAdoptedConeMs = nowMs
                        }
                        est = solver.estimate(nowMs)
                        if (est.locked && firstLockMs == null) firstLockMs = nowMs - seekStartedMs
                        lastEstimate = est
                        lastEstimateCalcMs = nowMs
                    }

                    runOnUiThread {
                        if (beaconReceiver !== created || seekPhase != "on") return@runOnUiThread
                        if (event.heard && !event.streamedPerChirp) radarView.pulseChirp(nowMs)
                        // Count reception rate starting from the first heard slot (exclude initial connection delay)
                        if (event.heard) {
                            if (firstHeardMs == null) firstHeardMs = nowMs - seekStartedMs
                            expectedSlots++
                            heardSlots++
                        } else if (firstHeardMs != null) {
                            expectedSlots++
                        } else {
                            preFirstMisses++
                        }
                        val rxPct = if (expectedSlots > 0) (heardSlots * 100.0 / expectedSlots) else 0.0
                        val fwd = pose?.forwardAzimuthDeg
                        val relArrow = if (est != null && fwd != null && est.coneCount > 0) {
                            OrientationHistory.norm180(est.azimuthDeg - fwd)
                        } else {
                            null
                        }
                        val lockSec = firstLockMs?.let { round2(it / 1000.0) }
                        val firstHeardSec = firstHeardMs?.let { round2(it / 1000.0) }

                        runRec.firstHeardSec = firstHeardSec
                        runRec.preFirstMisses = preFirstMisses
                        runRec.heard = heardSlots
                        runRec.expected = expectedSlots
                        if (lockSec != null && runRec.firstLockSec == null) runRec.firstLockSec = lockSec
                        if (est != null && est.coneCount > 0) {
                            runRec.lastEstAz = round1(est.azimuthDeg)
                            if (relArrow != null) runRec.lastArrowDeg = round1(relArrow)
                        }

                        if (event.heard && event.tdoa != null && est != null) {
                            logEvent(
                                "tdoa",
                                JSONObject().apply {
                                    put("run", runRec.run)
                                    put("mode", "beacon")
                                    put("band", event.band.wireName)
                                    put("testDist", runRec.testDist ?: JSONObject.NULL)
                                    put("slot", event.slot)
                                    put("heard", true)
                                    put("searchState", event.searchState.name)
                                    put("estSlot0Ms", event.estSlot0Ms?.let { round1(it) } ?: JSONObject.NULL)
                                    put("firstHeardSec", firstHeardSec ?: JSONObject.NULL)
                                    put("heardCount", heardSlots)
                                    put("expectedCount", expectedSlots)
                                    put("rxPct", round1(rxPct))
                                    put("lagSmp", round2(event.tdoa.lagSamples))
                                    put("pathDiffCm", round2(event.tdoa.pathDiffCm))
                                    put("clipped", event.tdoa.clipped)
                                    put("agree", event.tdoa.chirpsAgree)
                                    put("sharp", round2(event.tdoa.sharpness))
                                    put("pathDiffOldCm", event.tdoa.pathDiffOldCm?.let { round2(it) } ?: JSONObject.NULL)
                                    put("agreeOld", event.tdoa.chirpsAgreeOld)
                                    put("sharpOld", round2(event.tdoa.sharpnessOld))
                                    put("ch0DirectDb", round1(event.tdoa.ch0DirectDb))
                                    put("ch1DirectDb", round1(event.tdoa.ch1DirectDb))
                                    put("chirpDiffsCm", JSONArray().apply {
                                        for (dCm in event.tdoa.chirpPathDiffsCm) put(round2(dCm))
                                    })
                                    if (event.chirpSharpnesses.isNotEmpty()) {
                                        put("chirpSharps", JSONArray().apply {
                                            for (sVal in event.chirpSharpnesses) put(round2(sVal))
                                        })
                                    }
                                    if (event.earlyWideHit) put("earlyWide", true)
                                    if (event.tdoa.ch0EnvCm.isNotEmpty()) {
                                        put("ch0Env", JSONArray().apply {
                                            for (v in event.tdoa.ch0EnvCm) put(round2(v))
                                        })
                                        put("ch1Env", JSONArray().apply {
                                            for (v in event.tdoa.ch1EnvCm) put(round2(v))
                                        })
                                    }
                                    put("snrDb", event.snrDb)
                                    put("clear", event.clear)
                                    put("speedMps", round2(event.speedMps))
                                    if (pose != null) {
                                        put("micX", round3(pose.micX))
                                        put("micY", round3(pose.micY))
                                        put("micZ", round3(pose.micZ))
                                        put("horizAp", round2(pose.horizAperture))
                                    }
                                    put("estAz", round1(est.azimuthDeg))
                                    put("relArrowDeg", relArrow?.let { round1(it) } ?: JSONObject.NULL)
                                    put("estErr", est.errorDeg)
                                    put("estErrRaw", est.rawErrorDeg)
                                    put("locked", est.locked)
                                    put("lockSec", lockSec ?: JSONObject.NULL)
                                    put("steps", runSteps)
                                    put("cones", est.coneCount)
                                    put("axisSpread", round1(est.axisSpreadDeg))
                                },
                            )
                            val sum = String.format(
                                Locale.US,
                                "[%s] 收訊 %d/%d (%.0f%%) | SNR=%ddB | %d/4音 | sharp=%.1f%s | 錐=%d",
                                event.band.wireName,
                                heardSlots,
                                expectedSlots,
                                rxPct,
                                event.snrDb,
                                event.tdoa.chirpsAgree,
                                event.tdoa.sharpness,
                                if (event.tdoa.clipped) "(邊界)" else "",
                                est.coneCount,
                            )
                            lastTdoaSummary = sum
                            txtTelemetry.text = sum

                            if (autoSilenceEnabled && lockController.onTdoaEstimate(est, nowMs)) {
                                enterLockedHold(est, nowMs, partnerName)
                            }
                        } else {
                            logEvent(
                                "slot_miss",
                                JSONObject().apply {
                                    put("run", runRec.run)
                                    put("mode", "beacon")
                                    put("band", event.band.wireName)
                                    put("testDist", runRec.testDist ?: JSONObject.NULL)
                                    put("slot", event.slot)
                                    put("heard", false)
                                    put("searchState", event.searchState.name)
                                    put("preFirstMisses", preFirstMisses)
                                    put("heardCount", heardSlots)
                                    put("expectedCount", expectedSlots)
                                    put("rxPct", round1(rxPct))
                                    put("snrDb", event.snrDb)
                                    put("error", event.error ?: "other")
                                },
                            )
                            val sum = if (firstHeardMs == null) {
                                String.format(Locale.US, "[%s] 搜尋首段中…（%s, SNR=%ddB）", event.band.wireName, event.searchState.name, event.snrDb)
                            } else {
                                String.format(
                                    Locale.US,
                                    "[%s] 收訊 %d/%d (%.0f%%) | 未聽到 (%s, SNR=%ddB)",
                                    event.band.wireName,
                                    heardSlots,
                                    expectedSlots,
                                    rxPct,
                                    event.searchState.name,
                                    event.snrDb,
                                )
                            }
                            lastTdoaSummary = sum
                            txtTelemetry.text = sum
                        }
                    }
                }

                override fun onStatus(text: String) {
                    runOnUiThread { showToast(text) }
                }

                override fun onError(text: String) {
                    runOnUiThread {
                        if (beaconReceiver !== created) return@runOnUiThread
                        seekPartnerId?.let { autoBeacon.onPeerEnded(it, System.currentTimeMillis()) }
                        showToast(text)
                        stopSeeking(notifyPeer = true, userInitiated = false)
                    }
                }
            },
        )
        beaconReceiver = created
        if (!created.start()) {
            stopSeeking(notifyPeer = true)
        } else {
            logEvent(
                "relay_start",
                JSONObject()
                    .put("run", runRec.run)
                    .put("mode", "beacon")
                    .put("band", band.wireName)
                    .put("testDist", runRec.testDist ?: JSONObject.NULL)
                    .put("partner", partnerName)
                    .put("relayId", created.relayId)
                    .put("update", isUpdatingBurst),
            )
        }
    }

    // ---- Legacy v1.5.0 Two-Way Relay Engines ----

    private fun beginInitiatorRelay(partnerId: String, partnerName: String) {
        val currentRoom = room ?: return
        val c = client ?: return
        stopAudioEngines()
        seekPhase = "on"
        seekStartedMs = System.currentTimeMillis()
        val runRec = beginNewRunRecord("relay", selectedBand)
        btnSoundFind.text = "停止聲音"
        btnResetSolver.text = "重置"
        styleActionButtons()
        setFloatingHint(if (isUpdatingBurst) "更新方向中…" else "慢慢轉動手機", 0xFF7DD3FC.toInt())

        lateinit var created: DualMicRelay
        created = DualMicRelay(
            roomKey = currentRoom.roomKey,
            mine = 0,
            sendRelayMessage = { body -> c.sendMessage(partnerId, body) },
            listener = createRelayListener(
                relayProvider = { created },
                partnerName = partnerName,
                runRec = runRec,
            ),
        )
        relay = created
        if (!created.start()) {
            stopSeeking(notifyPeer = true)
        } else {
            logEvent(
                "relay_start",
                JSONObject()
                    .put("run", runRec.run)
                    .put("mode", "relay")
                    .put("role", "seek")
                    .put("band", selectedBand.wireName)
                    .put("testDist", runRec.testDist ?: JSONObject.NULL)
                    .put("partner", partnerName)
                    .put("relayId", created.relayId)
                    .put("update", isUpdatingBurst),
            )
        }
    }

    private fun beginResponderRelay(
        partnerId: String,
        partnerName: String,
        incomingRelayId: String,
        incomingLateSec: Double,
        incomingLimit: Int,
    ) {
        val currentRoom = room ?: return
        val c = client ?: return
        stopAudioEngines()
        seekPhase = "on"
        if (seekStartedMs == 0L) seekStartedMs = System.currentTimeMillis()
        val runRec = beginNewRunRecord("relay", selectedBand)
        btnSoundFind.text = "停止聲音"
        btnResetSolver.text = "重置"
        styleActionButtons()
        setFloatingHint("慢慢轉動手機", 0xFF7DD3FC.toInt())

        lateinit var created: DualMicRelay
        created = DualMicRelay(
            roomKey = currentRoom.roomKey,
            mine = 1,
            relayId = incomingRelayId,
            incomingLateSec = incomingLateSec,
            incomingLimit = incomingLimit,
            sendRelayMessage = { body -> c.sendMessage(partnerId, body) },
            listener = createRelayListener(
                relayProvider = { created },
                partnerName = partnerName,
                runRec = runRec,
            ),
        )
        relay = created
        if (!created.start()) {
            stopSeeking(notifyPeer = true)
        } else {
            logEvent(
                "relay_start",
                JSONObject()
                    .put("run", runRec.run)
                    .put("mode", "relay")
                    .put("role", "help")
                    .put("band", selectedBand.wireName)
                    .put("testDist", runRec.testDist ?: JSONObject.NULL)
                    .put("partner", partnerName)
                    .put("relayId", created.relayId),
            )
        }
    }

    private fun createRelayListener(
        relayProvider: () -> DualMicRelay,
        partnerName: String,
        runRec: RunRecord,
    ): DualMicRelay.Listener = object : DualMicRelay.Listener {
        override fun onTdoa(event: DualMicRelay.TdoaEvent) {
            val pose = orientation.poseAt(event.atNano) ?: orientation.latest
            val nowMs = System.currentTimeMillis()
            if (pose != null) {
                val accepted = solver.addCone(
                    DualMicDirectionSolver.ConeObservation(
                        atMs = nowMs,
                        pathDiffCm = event.tdoa.pathDiffCm,
                        micX = pose.micX,
                        micY = pose.micY,
                        micZ = pose.micZ,
                        chirpsAgree = event.tdoa.chirpsAgree,
                        sharpness = event.tdoa.sharpness,
                        clear = event.clear,
                        highLowTiltDb = event.tdoa.highLowTiltDb,
                        clipped = event.tdoa.clipped,
                    ),
                )
                if (accepted) lastAdoptedConeMs = nowMs
            }
            val est = solver.estimate(nowMs)
            if (est.locked && firstLockMs == null) firstLockMs = nowMs - seekStartedMs
            lastEstimate = est

            val relArrow = pose?.let { OrientationHistory.norm180(est.azimuthDeg - it.forwardAzimuthDeg) }
            val lockSec = firstLockMs?.let { round2(it / 1000.0) }

            logEvent(
                "tdoa",
                JSONObject().apply {
                    put("run", runRec.run)
                    put("mode", "relay")
                    put("band", selectedBand.wireName)
                    put("testDist", runRec.testDist ?: JSONObject.NULL)
                    put("role", if (sessionRole == SoundLockController.Role.HELP) "help" else "seek")
                    put("slot", event.slot)
                    put("lagSmp", round2(event.tdoa.lagSamples))
                    put("pathDiffCm", round2(event.tdoa.pathDiffCm))
                    put("clipped", event.tdoa.clipped)
                    put("agree", event.tdoa.chirpsAgree)
                    put("sharp", round2(event.tdoa.sharpness))
                    put("snrDb", event.snrDb)
                    put("clear", event.clear)
                    put("tiltDb", round1(event.tdoa.highLowTiltDb))
                    if (pose != null) {
                        put("micX", round3(pose.micX))
                        put("micY", round3(pose.micY))
                        put("micZ", round3(pose.micZ))
                        put("horizAp", round2(pose.horizAperture))
                    }
                    put("estAz", round1(est.azimuthDeg))
                    put("relArrowDeg", relArrow?.let { round1(it) } ?: JSONObject.NULL)
                    put("estErr", est.errorDeg)
                    put("estErrRaw", est.rawErrorDeg)
                    put("locked", est.locked)
                    put("lockSec", lockSec ?: JSONObject.NULL)
                    put("steps", runSteps)
                    put("cones", est.coneCount)
                    put("axisSpread", round1(est.axisSpreadDeg))
                },
            )

            val sum = String.format(
                Locale.US,
                "雙麥 lag=%+.1f smp (%+.1f cm) | %d/4音 | sharp=%.1f | SNR=%ddB | 錐=%d (轉角%.0f°)",
                event.tdoa.lagSamples,
                event.tdoa.pathDiffCm,
                event.tdoa.chirpsAgree,
                event.tdoa.sharpness,
                event.snrDb,
                est.coneCount,
                est.axisSpreadDeg,
            )
            runOnUiThread {
                if (relay !== relayProvider() || seekPhase != "on") return@runOnUiThread
                heardSlots++
                expectedSlots++
                runRec.heard = heardSlots
                runRec.expected = expectedSlots
                if (lockSec != null && runRec.firstLockSec == null) runRec.firstLockSec = lockSec
                if (est.coneCount > 0) {
                    runRec.lastEstAz = round1(est.azimuthDeg)
                    if (relArrow != null) runRec.lastArrowDeg = round1(relArrow)
                }
                lastTdoaSummary = sum
                txtTelemetry.text = sum
                if (autoSilenceEnabled && lockController.onTdoaEstimate(est, nowMs)) {
                    enterLockedHold(est, nowMs, partnerName)
                }
            }
        }

        override fun onPairDistance(event: DualMicRelay.PairDistanceEvent) {
            val nowMs = System.currentTimeMillis()
            var updatedEst: DualMicDirectionSolver.Estimate? = null
            if (event.error == null && event.meters != null) {
                solver.addDistance(
                    DualMicDirectionSolver.DistanceSample(
                        atMs = nowMs,
                        meters = event.meters,
                        blocked = event.blocked,
                        aroundMeters = event.aroundMeters,
                    ),
                )
                updatedEst = solver.estimate(nowMs)
                lastEstimate = updatedEst
            }
            logEvent(
                "dist",
                JSONObject().apply {
                    put("n", event.pairIndex)
                    put("meters", event.meters?.let { round3(it) } ?: JSONObject.NULL)
                    put("blocked", event.blocked)
                    put("around", event.aroundMeters?.let { round2(it) } ?: JSONObject.NULL)
                    put("error", event.error ?: JSONObject.NULL)
                },
            )
            if (updatedEst != null) {
                val estSnapshot = updatedEst
                runOnUiThread {
                    if (relay !== relayProvider() || seekPhase != "on") return@runOnUiThread
                    if (autoSilenceEnabled && lockController.onDistanceEstimate(estSnapshot, nowMs)) {
                        enterLockedHold(estSnapshot, nowMs, partnerName)
                    }
                }
            }
        }

        override fun onStatus(text: String) {
            runOnUiThread { showToast(text) }
        }

        override fun onError(text: String) {
            runOnUiThread {
                if (relay !== relayProvider()) return@runOnUiThread
                showToast(text)
                stopSeeking(notifyPeer = true)
            }
        }

        override fun onFinished() {
            runOnUiThread {
                if (relay !== relayProvider()) return@runOnUiThread
                relay = null
                if (sessionRole == SoundLockController.Role.HELP && seekPhase == "on") {
                    seekPhase = "waiting_relay"
                    txtTelemetry.text = "等待對方下一輪對時…"
                }
            }
        }
    }

    // ---- Lock-and-Silence & Wake-on-Update ----

    private fun enterLockedHold(est: DualMicDirectionSolver.Estimate, nowMs: Long, partnerName: String) {
        if (seekPhase != "on") return
        val partnerId = seekPartnerId ?: return

        stopAudioEngines()
        cancelSessionTimers()

        seekPhase = "locked_hold"
        isUpdatingBurst = false
        lastEstimate = est

        if (sessionRole == SoundLockController.Role.BEACON || sessionRole == SoundLockController.Role.SEEK) {
            // Pause Web silently with limit=0 (re-sent every 10 s to reset Web's 30 s idle timer!)
            val pid = SecureRoom.newRoomKey()
            pauseRelayId = pid
            client?.sendMessage(partnerId, DualMicRelay.buildSilentPauseBody(pid))
        } else if (sessionRole == SoundLockController.Role.HELP) {
            askId?.let { id ->
                client?.sendMessage(
                    partnerId,
                    JSONObject().apply {
                        put("kind", "sound-end")
                        put("id", id)
                    },
                )
            }
            askId = null
        }

        val fwd = orientation.latest?.forwardAzimuthDeg
        val relArrow = fwd?.let { OrientationHistory.norm180(est.azimuthDeg - it) }
        val lockMs = nowMs - seekStartedMs
        val rxPct = if (expectedSlots > 0) (heardSlots * 100.0 / expectedSlots) else 0.0
        activeRun?.let { rec ->
            rec.lockSilenceSec = round2(lockMs / 1000.0)
            rec.lastEstAz = round1(est.azimuthDeg)
            if (relArrow != null) rec.lastArrowDeg = round1(relArrow)
        }

        hapticClick()
        btnSoundFind.text = "停止找人"
        btnResetSolver.text = "更新方向"
        styleActionButtons()
        val stepsNeed = lockController.stepsNeededToWake()
        showToast("已鎖定 $partnerName（${round1(lockMs / 1000.0)}s）並停聲；走動 $stepsNeed 步或按「更新方向」再響")
        logEvent(
            "lock_silence",
            JSONObject().apply {
                put("run", activeRun?.run ?: JSONObject.NULL)
                put("mode", activeMode)
                put("band", selectedBand.wireName)
                put("testDist", activeRun?.testDist ?: activeRunDistTag ?: JSONObject.NULL)
                put("az", round1(est.azimuthDeg))
                put("relArrowDeg", relArrow?.let { round1(it) } ?: JSONObject.NULL)
                put("err", est.errorDeg)
                put("estErrRaw", est.rawErrorDeg)
                put("cones", est.coneCount)
                put("firstHeardSec", firstHeardMs?.let { round2(it / 1000.0) } ?: JSONObject.NULL)
                put("preFirstMisses", preFirstMisses)
                put("lockSec", round2(lockMs / 1000.0))
                put("lockMs", lockMs)
                put("steps", runSteps)
                put("heard", heardSlots)
                put("expected", expectedSlots)
                put("rxPct", round1(rxPct))
                put("meters", est.meters?.let { round2(it) } ?: JSONObject.NULL)
            },
        )
    }

    private fun handleWalkStep() {
        if (seekPhase == "on" || seekPhase == "locked_hold") {
            runSteps++
            activeRun?.steps = runSteps
        }
        if (seekPhase != "locked_hold") return
        if (lockController.onWalkStep()) {
            wakeFromHold(reason = "walk")
        }
    }

    private fun wakeFromHold(reason: String) {
        if (seekPhase != "locked_hold") return
        val partner = peerById(seekPartnerId)
        if (partner == null || !partner.online || partner.away || client?.isConnected() != true) {
            showToast("對方目前不在線上或已關閉螢幕，暫無法更新")
            return
        }

        logEvent(
            "wake_burst",
            JSONObject().apply {
                put("reason", reason)
                put("mode", activeMode)
                put("band", selectedBand.wireName)
                put("steps", lockController.stepsSinceHold)
            },
        )

        when (sessionRole) {
            SoundLockController.Role.BEACON -> {
                solver.resetCones()
                lockController.beginWakeBurst(SoundLockController.Role.BEACON)
                isUpdatingBurst = true
                pauseRelayId = null
                firstHeardMs = null
                preFirstMisses = 0
                firstLockMs = null
                heardSlots = 0
                expectedSlots = 0
                showToast(if (reason == "walk") "偵測到移動，自動重新單向測向…" else "重新量測方向中…")
                beginBeaconReceiver(partner.id, partner.name, selectedBand)
            }
            SoundLockController.Role.SEEK -> {
                solver.resetCones()
                lockController.beginWakeBurst(SoundLockController.Role.SEEK)
                isUpdatingBurst = true
                pauseRelayId = null
                firstLockMs = null
                showToast(if (reason == "walk") "偵測到移動，自動重新測向…" else "重新量測方向中…")
                beginInitiatorRelay(partner.id, partner.name)
            }
            else -> {
                showToast(if (reason == "walk") "偵測到移動，重新連線測向…" else "重新連線測向…")
                startSeeking(preserveHeldEstimate = true)
            }
        }
    }

    private fun recordAimCheck() {
        val pose = orientation.latest
        if (pose == null) {
            showToast("尚無方向感應器資料。")
            return
        }
        val est = if (seekPhase == "locked_hold") lockController.heldEstimate else lastEstimate
        val hasEst = est != null && est.coneCount > 0
        val off = if (hasEst) OrientationHistory.norm180(est!!.azimuthDeg - pose.forwardAzimuthDeg) else null
        val rxPct = if (expectedSlots > 0) (heardSlots * 100.0 / expectedSlots) else 0.0
        val nowMs = System.currentTimeMillis()
        val selfGps = gpsTracker.bestSelfFix(nowMs)
        val peerGps = (seekPartnerId ?: selectedPeerId)?.let { peerGpsFixes[it] }
        val gpsRef = if (selfGps != null && peerGps != null) gpsTracker.origin.computeReference(selfGps, peerGps) else null
        val mag = orientation.latestMagnetic
        val decl = gpsTracker.declinationDeg(nowMs)
        val northAimAz = if (mag != null && decl != null) {
            LocalGpsTracker.LocalOrigin.magneticToTrueNorth(mag.magneticAzimuthDeg, decl)
        } else {
            null
        }
        val estNorthAz = if (northAimAz != null && off != null) {
            OrientationHistory.norm360(northAimAz + off)
        } else {
            null
        }
        val aimObj = JSONObject().apply {
            put("run", activeRun?.run ?: JSONObject.NULL)
            put("mode", activeMode)
            put("band", selectedBand.wireName)
            put("testDist", activeRun?.testDist ?: activeRunDistTag ?: JSONObject.NULL)
            put("actualAimAz", round1(pose.forwardAzimuthDeg))
            put("magAimAz", mag?.let { round1(it.magneticAzimuthDeg) } ?: JSONObject.NULL)
            put("northAimAz", northAimAz?.let { round1(it) } ?: JSONObject.NULL)
            put("estNorthAz", estNorthAz?.let { round1(it) } ?: JSONObject.NULL)
            put("compassAcc", mag?.accuracy ?: JSONObject.NULL)
            put("estAz", if (hasEst) round1(est!!.azimuthDeg) else JSONObject.NULL)
            put("relArrowDeg", off?.let { round1(it) } ?: JSONObject.NULL)
            put("offDeg", off?.let { round1(it) } ?: JSONObject.NULL)
            put("estErr", if (hasEst) est!!.errorDeg else JSONObject.NULL)
            put("estErrRaw", if (hasEst) est!!.rawErrorDeg else JSONObject.NULL)
            put("locked", est?.locked ?: false)
            put("holding", seekPhase == "locked_hold")
            put("lockSec", firstLockMs?.let { round2(it / 1000.0) } ?: JSONObject.NULL)
            put("steps", runSteps)
            put("heard", heardSlots)
            put("expected", expectedSlots)
            put("rxPct", round1(rxPct))
            put("meters", est?.meters?.let { round2(it) } ?: JSONObject.NULL)
            if (gpsRef != null && selfGps != null && peerGps != null) {
                put("gpsMeters", round1(gpsRef.gpsMeters))
                put("gpsBearing", round1(gpsRef.gpsBearingDeg))
                put("gpsBearingErr", round1(gpsRef.gpsBearingErrDeg))
                put("selfGpsProvider", selfGps.provider)
                put("selfGpsAgeSec", round1((nowMs - selfGps.fixTimeMs) / 1000.0))
                put("peerGpsAgeSec", round1((nowMs - peerGps.fixTimeMs) / 1000.0))
            }
        }
        activeRun?.aimChecks?.add(
            JSONObject().apply {
                put("actualAimAz", round1(pose.forwardAzimuthDeg))
                put("northAimAz", northAimAz?.let { round1(it) } ?: JSONObject.NULL)
                put("estNorthAz", estNorthAz?.let { round1(it) } ?: JSONObject.NULL)
                put("compassAcc", mag?.accuracy ?: JSONObject.NULL)
                put("estAz", if (hasEst) round1(est!!.azimuthDeg) else JSONObject.NULL)
                put("offDeg", off?.let { round1(it) } ?: JSONObject.NULL)
                put("estErr", if (hasEst) est!!.errorDeg else JSONObject.NULL)
                put("estErrRaw", if (hasEst) est!!.rawErrorDeg else JSONObject.NULL)
                put("locked", est?.locked ?: false)
                put("steps", runSteps)
                if (gpsRef != null && selfGps != null) {
                    put("gpsMeters", round1(gpsRef.gpsMeters))
                    put("gpsBearing", round1(gpsRef.gpsBearingDeg))
                    put("gpsBearingErr", round1(gpsRef.gpsBearingErrDeg))
                    put("selfGpsProvider", selfGps.provider)
                }
            },
        )
        logEvent("aim_check", aimObj)
        val desc = if (off == null) {
            "已記錄目標方向（${round1(pose.forwardAzimuthDeg)}°，尚無估計箭頭）"
        } else {
            val offInt = off.roundToInt()
            when {
                offInt == 0 -> "實測偏差：0°（完全對準！）"
                offInt > 0 -> "實測偏差：箭頭偏右 ${offInt}°（估計 ±${est!!.errorDeg}°）"
                else -> "實測偏差：箭頭偏左 ${-offInt}°（估計 ±${est!!.errorDeg}°）"
            }
        }
        showToast(desc)
    }

    private fun togglePeerBeacon() {
        val peer = selectedPeer() ?: return
        val nowMs = System.currentTimeMillis()
        if (peer.beacon == "called") {
            client?.sendMessage(peer.id, JSONObject().put("kind", "hush"))
            showToast("已請 ${peer.name} 停止閃光")
            return
        }
        val st = flashController.outgoingStatus(peer.id, nowMs)
        if (st == FlashBeaconController.OutgoingStatus.SENT ||
            st == FlashBeaconController.OutgoingStatus.ASKING ||
            st == FlashBeaconController.OutgoingStatus.REFUSED
        ) {
            return
        }
        val sent = client?.sendMessage(peer.id, JSONObject().put("kind", "call").put("more", false)) == true
        if (sent) {
            flashController.onOutgoingCallSent(peer.id, nowMs, peerAlreadyFlashing = peer.beacon != null)
            updateBeaconButtonState(nowMs, force = true)
            showToast("已請 ${peer.name} 閃光發聲，等待回應…")
        }
    }

    private fun handleIncomingFlashCall(fromId: String, senderName: String, more: Boolean, nowMs: Long) {
        when (val action = flashController.onIncomingCall(fromId, senderName, more, nowMs, isActivityResumed)) {
            FlashBeaconController.IncomingCallAction.Ignore -> Unit
            is FlashBeaconController.IncomingCallAction.ReplyCallNo -> {
                client?.sendMessage(action.toId, JSONObject().put("kind", "call-no").put("why", action.why))
            }
            is FlashBeaconController.IncomingCallAction.ExtendedFlash -> {
                torchFlashEngine.extend(action.title, action.untilMs)
            }
            is FlashBeaconController.IncomingCallAction.ShowPromptAndSendCallAsk -> {
                client?.sendMessage(action.fromId, JSONObject().put("kind", "call-ask"))
                if (!action.alreadyShowing) {
                    showIncomingFlashPrompt(action.fromId, action.fromName)
                }
            }
        }
    }

    private fun showIncomingFlashPrompt(fromId: String, fromName: String) {
        dismissIncomingFlashPrompt(sendTimeout = false)
        hapticClick()
        val sheet = BottomSheetDialog(this)
        flashPromptDialog = sheet
        flashPromptPeerId = fromId
        var decided = false

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(24))
        }
        val handle = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat()
                setColor(0xFF3A5245.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        }
        root.addView(handle)

        root.addView(
            TextView(this).apply {
                text = "${fromName}想請這支手機閃光發聲"
                textSize = 19f
                setTypeface(null, Typeface.BOLD)
                setTextColor(0xFFECF5F0.toInt())
                gravity = Gravity.CENTER
            },
        )
        root.addView(
            TextView(this).apply {
                text = "允許後，螢幕與背面手電筒會依識別節奏每秒閃 2–3 次並發出提示音與震動，讓對方找到你（30 秒自動停止，可隨時關閉）。對閃光敏感者請按「不要」。"
                textSize = 13.5f
                setTextColor(0xFF9AB3A4.toInt())
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10); bottomMargin = dp(18) }
            },
        )

        val btnAllow = MaterialButton(this).apply {
            text = "允許，開始閃光發聲"
            textSize = 15f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(14)
            setTextColor(0xFF042115.toInt())
            backgroundTintList = ColorStateList.valueOf(0xFF10B981.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
            setOnClickListener {
                decided = true
                flashPromptDialog = null
                flashPromptPeerId = null
                sheet.dismiss()
                val res = flashController.onUserAllowPrompt(System.currentTimeMillis(), SystemClock.elapsedRealtime())
                if (res != null) {
                    // #40 B: stop active sound before starting flash beacon
                    stopSeeking(notifyPeer = true, userInitiated = false)
                    panelDev.visibility = View.GONE
                    torchFlashEngine.start(res.flash.title, res.flash.startedAtMonoMs, res.flash.untilMs)
                    client?.setBeacon("called")
                }
            }
        }
        root.addView(btnAllow)

        val btnRefuse = MaterialButton(this).apply {
            text = "不要"
            textSize = 14.5f
            isAllCaps = false
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(14)
            setTextColor(0xFFECF5F0.toInt())
            backgroundTintList = ColorStateList.valueOf(0xFF18241E.toInt())
            strokeColor = ColorStateList.valueOf(0xFF324A3C.toInt())
            strokeWidth = dp(1)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(10)
            }
            setOnClickListener {
                decided = true
                flashPromptDialog = null
                flashPromptPeerId = null
                sheet.dismiss()
                flashController.onUserRefusePrompt(System.currentTimeMillis())?.let { reply ->
                    client?.sendMessage(reply.toId, JSONObject().put("kind", "call-no").put("why", reply.why))
                }
            }
        }
        root.addView(btnRefuse)

        // Back key or tap outside counts as "不要" (#40 B)
        sheet.setOnDismissListener {
            if (!decided) {
                flashPromptDialog = null
                flashPromptPeerId = null
                flashController.onUserRefusePrompt(System.currentTimeMillis())?.let { reply ->
                    client?.sendMessage(reply.toId, JSONObject().put("kind", "call-no").put("why", reply.why))
                }
            }
        }
        sheet.setContentView(root)
        sheet.show()
    }

    private fun dismissIncomingFlashPrompt(sendTimeout: Boolean) {
        val dlg = flashPromptDialog
        flashPromptDialog = null
        flashPromptPeerId = null
        if (dlg != null) {
            dlg.setOnDismissListener(null)
            runCatching { dlg.dismiss() }
        }
        if (sendTimeout) {
            flashController.onPromptTimeoutOrBackground()?.let { reply ->
                client?.sendMessage(reply.toId, JSONObject().put("kind", "call-no").put("why", reply.why))
            }
        }
    }

    private fun stopLocalFlash() {
        torchFlashEngine.stop()
        if (flashController.stopFlash()) {
            client?.setBeacon(null)
        }
    }

    // ---- 30 FPS Unified Multi-Peer Radar + Text + Haptic Feedback ----

    private fun refreshRadarFrame() {
        if (panelRoom.visibility != View.VISIBLE) return
        val pose = orientation.latest
        val fwd = pose?.forwardAzimuthDeg ?: 0.0
        val nowMs = System.currentTimeMillis()
        val targetPeer = peerById(seekPartnerId) ?: selectedPeer()

        // Check incoming flash prompt 30 s timeout & update outgoing flash button states
        flashController.checkPromptTimeout(nowMs)?.let { reply ->
            dismissIncomingFlashPrompt(sendTimeout = false)
            client?.sendMessage(reply.toId, JSONObject().put("kind", "call-no").put("why", reply.why))
        }
        updateBeaconButtonState(nowMs)

        if (nowMs - lastRoomStateRefreshMs >= 1_000L) {
            lastRoomStateRefreshMs = nowMs
            renderRoomState()
        }

        // Update magnetometer-vs-gyro stability tracker for GPS compass & `sound-dir` broadcast
        val mag = orientation.latestMagnetic
        val decl = gpsTracker.declinationDeg(nowMs)
        if (pose != null && mag != null && decl != null) {
            compassTracker.recordSample(nowMs, mag.magneticAzimuthDeg, decl, fwd, mag.accuracy)
        }

        val selfGps = gpsTracker.bestSelfFix(nowMs)
        val phoneNorthDeg = compassTracker.phoneTrueNorthDeg(fwd)
        val compassHeading = phoneNorthDeg ?: mag?.magneticAzimuthDeg
        val compassConfident = (mag?.accuracy ?: 0) >= CompassOffsetTracker.MIN_COMPASS_ACC
        val headingForDesc = if (phoneNorthDeg != null && compassTracker.isStable()) phoneNorthDeg else compassHeading

        val targetPeerGps = targetPeer?.let { peerGpsFixes[it.id] }
        val targetGpsRef = if (selfGps != null && targetPeerGps != null) {
            gpsTracker.origin.computeReference(selfGps, targetPeerGps)
        } else {
            null
        }
        val targetRel = if (selfGps != null && targetPeerGps != null) {
            GeoRelate.relate(selfGps, targetPeerGps, nowMs)
        } else {
            null
        }

        val eligibleCount = peers.count { it.online && !it.away && it.soundOk && !it.isApp }

        // Auto-start acoustic beacon when selected web peer enters 50 m (suppressed when peer or App is flashing per #40 C)
        if (seekPhase == "idle" && isActivityResumed && leftSelectedPeerName == null && targetPeer != null && targetGpsRef != null && selfGps != null && targetPeerGps != null) {
            val freshSelf = nowMs - selfGps.fixTimeMs <= 60_000L
            val freshPeer = nowMs - targetPeerGps.fixTimeMs <= 60_000L
            if (freshSelf && freshPeer && autoBeacon.shouldAutoTrigger(
                    peerId = targetPeer.id,
                    peerOnline = targetPeer.online,
                    peerAway = targetPeer.away,
                    peerSoundOk = targetPeer.soundOk,
                    peerIsApp = targetPeer.isApp,
                    seekIdle = true,
                    gpsMeters = targetGpsRef.gpsMeters,
                    selfAccM = selfGps.accM,
                    peerAccM = targetPeerGps.accM,
                    nowMs = nowMs,
                    eligiblePeerCount = eligibleCount,
                    userExplicitlySelected = userSelectedPeer,
                    peerBeaconActive = targetPeer.beacon != null,
                    selfBusyWithFlash = flashController.isBusyWithFlashOrPrompt(),
                )
            ) {
                logEvent(
                    "auto_sound_trigger",
                    JSONObject()
                        .put("peer", targetPeer.name)
                        .put("gpsMeters", round1(targetGpsRef.gpsMeters))
                        .put("selfAccM", round1(selfGps.accM))
                        .put("peerAccM", round1(targetPeerGps.accM)),
                )
                val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    startSeeking(preserveHeldEstimate = false, isAuto = true)
                } else {
                    withPermission(
                        perm = Manifest.permission.RECORD_AUDIO,
                        onDenied = { autoBeacon.onUserStopped(targetPeer.id) },
                    ) {
                        if (seekPhase == "idle") startSeeking(preserveHeldEstimate = false, isAuto = true)
                    }
                }
            }
        }

        if (seekPhase == "locked_hold") {
            when (lockController.onHoldTick(nowMs)) {
                SoundLockController.HoldTickAction.SEND_KEEPALIVE -> {
                    val partner = peerById(seekPartnerId)
                    val pid = pauseRelayId
                    if (partner != null && partner.online && !partner.away && pid != null) {
                        client?.sendMessage(partner.id, DualMicRelay.buildSilentPauseBody(pid))
                    }
                }
                SoundLockController.HoldTickAction.END_IDLE_TIMEOUT -> {
                    stopSeeking(notifyPeer = true, keepDisplayedEstimate = true, userInitiated = false)
                    showToast("靜音待機逾時，已保留最後聲音方向；按「用聲音找」可再測")
                    return
                }
                SoundLockController.HoldTickAction.NONE -> Unit
            }
        }

        // #44: reuse `lastEstimate` (updated on every chirp/slot) and only recompute for time-decay every 500 ms
        // so the 30 FPS UI loop stays smooth without contending on the solver lock!
        val liveEst = if (seekPhase == "on") {
            val cur = lastEstimate
            if (cur == null || nowMs - lastEstimateCalcMs >= ESTIMATE_DECAY_REFRESH_MS) {
                solver.estimate(nowMs).also {
                    lastEstimate = it
                    lastEstimateCalcMs = nowMs
                }
            } else {
                cur
            }
        } else {
            null
        }
        if (liveEst != null && liveEst.locked) {
            seekPartnerId?.let { retainedAcousticByPeer.remove(it) }
        }
        val displayEst = when {
            seekPhase == "locked_hold" -> lockController.heldEstimate
            seekPhase == "on" && isUpdatingBurst && (liveEst == null || liveEst.coneCount == 0) -> lockController.heldEstimate
            seekPhase == "asking" && isUpdatingBurst -> lockController.heldEstimate
            seekPhase == "on" -> liveEst
            else -> lastEstimate
        }

        // Share locked acoustic direction back to the Web peer (`sound-dir`) when compass is stable
        if ((seekPhase == "on" || seekPhase == "locked_hold") && activeMode == "beacon") {
            val dirEst = if (seekPhase == "locked_hold") lockController.heldEstimate else liveEst
            val partnerId = seekPartnerId
            if (dirEst != null && partnerId != null) {
                val payload = compassTracker.buildSoundDirIfDue(
                    nowMs = nowMs,
                    askId = askId,
                    locked = dirEst.locked,
                    estAzGyroDeg = dirEst.azimuthDeg,
                    estErrorDeg = dirEst.errorDeg,
                    lastConeAtMs = lastAdoptedConeMs,
                    inHold = seekPhase == "locked_hold",
                    stepsSinceHold = lockController.stepsSinceHold,
                )
                if (payload != null) {
                    client?.sendMessage(
                        partnerId,
                        JSONObject().apply {
                            put("kind", "sound-dir")
                            put("id", payload.id)
                            put("bearing", round1(payload.bearingDeg))
                            put("err", payload.errDeg)
                            put("age", payload.ageMs)
                        },
                    )
                    lastSoundDirShared = true
                    logEvent(
                        "sound_dir_tx",
                        JSONObject()
                            .put("id", payload.id)
                            .put("bearing", round1(payload.bearingDeg))
                            .put("err", payload.errDeg)
                            .put("age", payload.ageMs)
                            .put("spread", round1(compassTracker.offsetSpreadDeg()))
                            .put("compassAcc", compassTracker.latestCompassAcc()),
                    )
                }
            }
        }

        // Build unified multi-peer marks for EVERY endpoint in the room simultaneously!
        val focusId = targetPeer?.id
        val peerMarks = peers.map { p ->
            val pFix = peerGpsFixes[p.id]
            val pRel = if (selfGps != null && pFix != null) GeoRelate.relate(selfGps, pFix, nowMs) else null
            val pStale = pFix == null || (nowMs - pFix.fixTimeMs) >= GeoRelate.FRESH_MS || !p.online || p.away
            val isSel = p.id == focusId
            val acGuide = if (isSel) {
                if ((seekPhase == "on" || seekPhase == "locked_hold") && displayEst != null && displayEst.locked) {
                    RadarView.AcousticGuide(
                        azimuthDeg = displayEst.azimuthDeg,
                        errorDeg = displayEst.errorDeg,
                        locked = true,
                        retained = false,
                        ageMs = if (lastAdoptedConeMs > 0L) maxOf(0L, nowMs - lastAdoptedConeMs) else 0L,
                        distM = displayEst.aroundMeters ?: displayEst.meters,
                        heatmap = displayEst.heatmap,
                    )
                } else {
                    retainedAcousticByPeer[p.id]?.takeIf { it.azimuthDeg != null }?.let { ret ->
                        RadarView.AcousticGuide(
                            azimuthDeg = ret.azimuthDeg!!,
                            errorDeg = ret.errorDeg,
                            locked = false,
                            retained = true,
                            ageMs = maxOf(0L, nowMs - ret.lastHeardMs),
                            distM = ret.distM,
                            heatmap = ret.heatmap,
                        )
                    }
                }
            } else {
                null
            }
            RadarView.PeerMark(
                id = p.id,
                letter = p.name.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                color = colorForPeer(p.id),
                selected = isSel,
                rel = pRel,
                stale = pStale,
                acoustic = acGuide,
            )
        }
        radarView.update(
            peerMarks = peerMarks,
            liveHeatmapEstimate = if (seekPhase == "on" || seekPhase == "locked_hold") displayEst else null,
            phoneForwardDeg = fwd,
            compassHeadingDeg = compassHeading,
            compassConfident = compassConfident,
        )
        renderPacketBadge(targetPeer, nowMs)
        renderCornerDistance(displayEst, targetRel, targetPeer?.let { retainedAcousticByPeer[it.id] })

        if (seekPhase == "locked_hold" && displayEst != null) {
            // Direction & freshness are expressed visually on the radar -> keep screen clean!
            setFloatingHint(null)
            val rel = OrientationHistory.norm180(displayEst.azimuthDeg - fwd)

            val ageSec = maxOf(0L, (nowMs - lockController.holdStartedMs) / 1000L)
            val steps = lockController.stepsSinceHold
            val need = lockController.stepsNeededToWake()
            val rxStr = if (expectedSlots > 0) {
                String.format(Locale.US, "收訊 %d/%d (%.0f%%) | ", heardSlots, expectedSlots, heardSlots * 100.0 / expectedSlots)
            } else {
                ""
            }
            txtTelemetry.text = "[${selectedBand.wireName}] ${rxStr}已靜音 ${ageSec}s | 步數 $steps/$need"

            if (abs(rel) <= 12.0 && nowMs - lastHapticMs > 2200L) {
                lastHapticMs = nowMs
                hapticClick()
            }
            return
        }

        if (seekPhase == "idle") {
            val leftName = leftSelectedPeerName
            if (leftName != null) {
                setFloatingHint("$leftName 離開了，點圓點或上方選對象", 0xFFFBBF24.toInt())
                return
            }
            if (eligibleCount >= 2 && !userSelectedPeer) {
                setFloatingHint("點雷達圓點或上方選對象", 0xFFFBBF24.toInt())
                return
            }
            // Radar itself shows all dots, distances, blur circles & fading ghost arrow -> no redundant text!
            setFloatingHint(null)
            return
        }

        if (seekPhase != "on" || liveEst == null) return

        if (liveEst.locked) {
            setFloatingHint(null)
            val rel = OrientationHistory.norm180(liveEst.azimuthDeg - fwd)
            if (abs(rel) <= 12.0 && nowMs - lastHapticMs > 1800L) {
                lastHapticMs = nowMs
                hapticClick()
            }
        } else {
            // Only show concise actionable prompt when user needs to turn/level the phone (#42 C + #45 C)
            val hint = when {
                pose != null && pose.horizAperture < 0.35 -> "請稍微放平手機"
                (heardSlots >= 1 || liveEst.coneCount > 0) && liveEst.axisSpreadDeg < 30.0 -> "再往左右轉一點就能鎖定"
                liveEst.coneCount > 0 && liveEst.axisSpreadDeg >= 30.0 -> "往亮弧的左右兩邊各轉一點"
                heardSlots >= 1 -> "慢慢轉動手機"
                else -> null
            }
            setFloatingHint(hint, 0xFF7DD3FC.toInt())
        }
    }

    private fun setFloatingHint(text: String?, color: Int = 0xFF7DD3FC.toInt()) {
        if (text.isNullOrEmpty() || txtToast.visibility == View.VISIBLE) {
            txtBigDirection.visibility = View.GONE
        } else {
            txtBigDirection.text = text
            txtBigDirection.setTextColor(color)
            txtBigDirection.visibility = View.VISIBLE
        }
    }

    private fun renderCornerDistance(
        est: DualMicDirectionSolver.Estimate?,
        targetRel: GeoRelate.Relation?,
        retained: RetainedAcoustic?,
    ) {
        val text = when {
            est != null && est.aroundMeters != null && est.blocked -> "繞行 ${GeoRelate.formatCompactMeters(est.aroundMeters)}"
            est != null && est.meters != null -> GeoRelate.formatCompactMeters(est.meters)
            targetRel != null -> GeoRelate.formatCompactDistance(targetRel)
            retained?.distM != null -> GeoRelate.formatCompactMeters(retained.distM)
            else -> null
        }
        if (text == null) {
            txtBigDistance.visibility = View.GONE
        } else {
            txtBigDistance.text = text
            txtBigDistance.visibility = View.VISIBLE
        }
    }

    private fun renderPacketBadge(targetPeer: RoomClient.Peer?, nowMs: Long) {
        when (seekPhase) {
            "asking" -> {
                txtPacketStatus.visibility = View.VISIBLE
                txtPacketStatus.text = "連線中…"
                txtPacketStatus.setTextColor(0xFF7DD3FC.toInt())
            }
            "on", "waiting_relay" -> {
                txtPacketStatus.visibility = View.VISIBLE
                if (expectedSlots > 0) {
                    val pct = (heardSlots * 100.0 / expectedSlots).roundToInt()
                    txtPacketStatus.text = "收 $heardSlots/$expectedSlots"
                    txtPacketStatus.setTextColor(
                        when {
                            pct >= 70 -> 0xFFA7F3D0.toInt()
                            pct >= 40 -> 0xFFFBBF24.toInt()
                            else -> 0xFFFCA5A5.toInt()
                        },
                    )
                } else {
                    txtPacketStatus.text = if (preFirstMisses > 0) "搜尋中 $preFirstMisses" else "搜尋封包…"
                    txtPacketStatus.setTextColor(0xFF7DD3FC.toInt())
                }
            }
            "locked_hold" -> {
                txtPacketStatus.visibility = View.VISIBLE
                txtPacketStatus.text = if (expectedSlots > 0) "靜音 · $heardSlots/$expectedSlots" else "已鎖定靜音"
                txtPacketStatus.setTextColor(0xFFA7F3D0.toInt())
            }
            else -> {
                val ret = targetPeer?.let { retainedAcousticByPeer[it.id] }
                if (ret != null && (ret.expectedPackets > 0 || ret.heardPackets > 0)) {
                    txtPacketStatus.visibility = View.VISIBLE
                    txtPacketStatus.text = "上次 ${ret.heardPackets}/${ret.expectedPackets}"
                    txtPacketStatus.setTextColor(0xFF8B9F93.toInt())
                } else {
                    txtPacketStatus.visibility = View.GONE
                }
            }
        }
    }

    private fun relativeWord(relDeg: Double): String {
        val words = arrayOf("正前方", "右前方", "右邊", "右後方", "正後方", "左後方", "左邊", "左前方")
        val idx = (OrientationHistory.norm360(relDeg) / 45.0).roundToInt() % 8
        return words[idx]
    }

    private fun hapticClick() {
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
    }

    // ---- Logging & Helpers ----

    private fun logEvent(type: String, data: JSONObject) {
        val entry = JSONObject().apply {
            put("t", System.currentTimeMillis())
            put("ev", type)
            put("d", data)
        }
        Log.i(TAG, entry.toString())
        synchronized(expLog) {
            expLog.addLast(entry)
            while (expLog.size > MAX_LOG) expLog.removeFirst()
        }
    }

    private fun buildExperimentPayload(): Triple<String, Int, Int> {
        val arr = JSONArray()
        synchronized(expLog) { for (e in expLog) arr.put(e) }
        val runsArr = JSONArray()
        synchronized(runRecords) {
            for (r in runRecords) {
                val rxPct = if (r.expected > 0) round1(r.heard * 100.0 / r.expected) else 0.0
                val aims = JSONArray()
                for (a in r.aimChecks) aims.put(a)
                runsArr.put(
                    JSONObject().apply {
                        put("run", r.run)
                        put("startedAt", r.startedAtMs)
                        put("mode", r.mode)
                        put("band", r.band)
                        put("testDist", r.testDist ?: JSONObject.NULL)
                        put("firstHeardSec", r.firstHeardSec ?: JSONObject.NULL)
                        put("preFirstMisses", r.preFirstMisses)
                        put("heard", r.heard)
                        put("expected", r.expected)
                        put("rxPct", rxPct)
                        put("firstLockSec", r.firstLockSec ?: JSONObject.NULL)
                        put("lockSilenceSec", r.lockSilenceSec ?: JSONObject.NULL)
                        put("steps", r.steps)
                        put("lastEstAz", r.lastEstAz ?: JSONObject.NULL)
                        put("lastArrowDeg", r.lastArrowDeg ?: JSONObject.NULL)
                        put("aimChecks", aims)
                    },
                )
            }
        }
        val payload = JSONObject().apply {
            put("appVersion", APP_VERSION)
            put("baselineCm", BASELINE_CM)
            put("runs", runsArr)
            put("events", arr)
        }.toString(2)
        return Triple(payload, runsArr.length(), arr.length())
    }

    private fun hasAnyAimCheck(): Boolean =
        synchronized(runRecords) { runRecords.any { it.aimChecks.isNotEmpty() } }

    private fun copyExperimentLog() {
        val (payload, runCount, eventCount) = buildExperimentPayload()
        val aimWarn = if (runCount > 0 && !hasAnyAimCheck()) "（提醒：尚未按過「已對準」）" else ""
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("findroom-exp", payload))
            showToast("已複製 $runCount 輪摘要與 $eventCount 筆紀錄$aimWarn")
        }.onFailure {
            showToast("紀錄太大剪貼簿裝不下，請改按「分享檔」")
        }
    }

    private fun shareExperimentLog() {
        val (payload, runCount, eventCount) = buildExperimentPayload()
        val aimWarn = if (runCount > 0 && !hasAnyAimCheck()) "（提醒：尚未按過「已對準」）" else ""
        runCatching {
            val dir = File(cacheDir, "logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "findroom-$stamp.json")
            file.writeText(payload, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "FindRoom 紀錄 ($runCount 輪 / $eventCount 筆)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "分享實驗紀錄檔案"))
            showToast("已產生紀錄檔（$runCount 輪 / $eventCount 筆）$aimWarn")
        }.onFailure { e ->
            showToast("分享紀錄檔失敗：${e.message}")
        }
    }

    private fun withPermission(perm: String, onDenied: (() -> Unit)? = null, action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingPermAction = action
            pendingPermDenied = onDenied
            permLauncher.launch(perm)
        }
    }

    private fun showToast(text: String) {
        mainHandler.removeCallbacks(hideToastRunnable)
        val vis = if (text.isBlank()) View.GONE else View.VISIBLE
        txtToast.text = text
        txtToast.visibility = vis
        txtDevToast.text = text
        txtDevToast.visibility = vis
        if (vis == View.VISIBLE) {
            txtBigDirection.visibility = View.GONE
            mainHandler.postDelayed(hideToastRunnable, 3_500L)
        }
    }

    private fun round1(v: Double): Double = if (v.isFinite()) (v * 10.0).roundToInt() / 10.0 else 0.0
    private fun round2(v: Double): Double = if (v.isFinite()) (v * 100.0).roundToInt() / 100.0 else 0.0
    private fun round3(v: Double): Double = if (v.isFinite()) (v * 1000.0).roundToInt() / 1000.0 else 0.0
}
