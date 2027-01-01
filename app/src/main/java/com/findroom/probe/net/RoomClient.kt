package com.findroom.probe.net

import android.util.Log
import com.findroom.probe.crypto.SecureRoom
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WebSocket client compatible with find-room's Cloudflare Durable Object (`src/worker.js`, protocol v2).
 */
class RoomClient(
    private val wsUrl: String,
    private val room: SecureRoom,
    private val myName: String,
    private val listener: Listener,
) {
    companion object {
        private const val TAG = "FindRoomNet"
        private const val PROTOCOL = 2
        private const val PING_MS = 10_000L
        private const val DEAD_MS = 25_000L
        private val RETRY_MS = longArrayOf(500, 1000, 2000, 4000, 8000)
    }

    data class PeerPos(
        val lat: Double,
        val lng: Double,
        val accM: Double,
        val fixTimeMs: Long,
    )

    data class Peer(
        val id: String,
        val name: String,
        val online: Boolean,
        val away: Boolean,
        val beacon: String?, // null, "self", "called"
        val soundOk: Boolean,
        val isApp: Boolean,
        val pos: PeerPos? = null,
        val stateSeq: Long,
        val msgSeq: Long,
        val seenAtMs: Long,
    )

    interface Listener {
        fun onConnectionState(connected: Boolean, detail: String)
        fun onPeersChanged(peers: List<Peer>)
        fun onMessage(fromId: String, senderName: String, body: JSONObject)
        fun onPeerGone(peerId: String)
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val peers = ConcurrentHashMap<String, Peer>()
    private val closed = AtomicBoolean(false)

    @Volatile private var ws: WebSocket? = null
    @Volatile private var connected = false
    @Volatile private var heardAt = 0L
    @Volatile private var currentPos: PeerPos? = null
    @Volatile private var currentAway: Boolean = false
    @Volatile private var currentBeacon: String? = null // null, "called", "self"
    @Volatile private var lastPosSentMs: Long = 0L
    private var retries = 0
    private var pinger: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null

    fun start() {
        pinger = scheduler.scheduleWithFixedDelay(::checkHealth, PING_MS, PING_MS, TimeUnit.MILLISECONDS)
        connectNow()
    }

    fun isConnected(): Boolean = connected

    fun getPeers(): List<Peer> = peers.values.sortedByDescending { it.online }

    /** Update live encrypted position; sends `state` at most once every 2 seconds while in foreground. */
    fun updatePos(lat: Double, lng: Double, accM: Double, fixTimeMs: Long) {
        if (currentAway) return
        if (!lat.isFinite() || !lng.isFinite() || lat !in -90.0..90.0 || lng !in -180.0..180.0) return
        if (!accM.isFinite() || accM < 0.0) return
        currentPos = PeerPos(lat, lng, accM, fixTimeMs)
        val nowMs = System.currentTimeMillis()
        if (connected && nowMs - lastPosSentMs >= 2_000L) {
            lastPosSentMs = nowMs
            sendState(away = currentAway, beacon = currentBeacon)
        }
    }

    /** Immediately mark away/foreground (clears position on background per PR 9 privacy rule). */
    fun setAway(away: Boolean) {
        currentAway = away
        if (away) {
            currentPos = null
            lastPosSentMs = 0L
        }
        sendState(away = away, beacon = currentBeacon)
    }

    /** Update local flash beacon state (`null`, `"called"`, or `"self"`). */
    fun setBeacon(beacon: String?) {
        currentBeacon = beacon
        sendState(away = currentAway, beacon = beacon)
    }

    fun sendState(away: Boolean = currentAway, beacon: String? = currentBeacon) {
        currentAway = away
        currentBeacon = beacon
        val socket = ws ?: return
        if (!connected) return
        scheduler.execute {
            val state = buildStateJson(away, beacon)
            val sealed = room.sealState(state)
            val envelope = JSONObject().apply {
                put("t", "state")
                put("data", sealed)
            }
            socket.send(envelope.toString())
        }
    }

    fun sendMessage(toId: String, body: JSONObject): Boolean {
        val socket = ws ?: return false
        if (!connected) return false
        scheduler.execute {
            val sealed = room.sealMessage(body, toId)
            val envelope = JSONObject().apply {
                put("t", "send")
                put("to", toId)
                put("data", sealed)
            }
            socket.send(envelope.toString())
        }
        return true
    }

    fun leaveAndClose() {
        if (!closed.compareAndSet(false, true)) return
        pinger?.cancel(false)
        reconnectTask?.cancel(false)
        ws?.let {
            runCatching { it.send(JSONObject().put("t", "leave").toString()) }
            runCatching { it.close(1000, "left") }
        }
        ws = null
        connected = false
        scheduler.shutdownNow()
        client.dispatcher.executorService.shutdown()
    }

    private fun buildStateJson(away: Boolean = currentAway, beacon: String? = currentBeacon): JSONObject =
        JSONObject().apply {
            put("name", myName)
            put("away", away)
            put("beacon", beacon ?: false)
            put("flashCode", true)
            put("steady", false)
            put("app", true)
            put("soundOk", true)
            val p = if (away) null else currentPos
            if (p != null && p.lat.isFinite() && p.lng.isFinite() && p.accM.isFinite() && p.accM >= 0.0) {
                val ageMs = maxOf(0L, System.currentTimeMillis() - p.fixTimeMs)
                put(
                    "pos",
                    JSONObject().apply {
                        put("lat", p.lat)
                        put("lng", p.lng)
                        put("acc", p.accM)
                        put("age", ageMs)
                    },
                )
            } else {
                put("pos", JSONObject.NULL)
            }
        }

    private fun checkHealth() {
        if (closed.get()) return
        val socket = ws
        if (socket == null) {
            connectNow()
            return
        }
        if (System.currentTimeMillis() - heardAt > DEAD_MS) {
            socket.cancel()
            return
        }
        if (connected) socket.send("ping")
    }

    private fun connectNow() {
        if (closed.get()) return
        reconnectTask?.cancel(false)
        heardAt = System.currentTimeMillis()
        listener.onConnectionState(false, "連線中…")
        val req = Request.Builder().url(wsUrl).build()
        val socket = client.newWebSocket(req, SocketHandler())
        ws = socket
    }

    private fun scheduleReconnect(reason: String) {
        if (closed.get()) return
        connected = false
        listener.onConnectionState(false, reason)
        val delay = RETRY_MS[minOf(retries++, RETRY_MS.lastIndex)]
        reconnectTask?.cancel(false)
        reconnectTask = scheduler.schedule(::connectNow, delay, TimeUnit.MILLISECONDS)
    }

    private inner class SocketHandler : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== ws || closed.get()) return
            heardAt = System.currentTimeMillis()
            val join = JSONObject().apply {
                put("t", "join")
                put("v", PROTOCOL)
                put("key", room.memberKey)
                put("data", room.sealState(buildStateJson()))
            }
            webSocket.send(join.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws || closed.get()) return
            heardAt = System.currentTimeMillis()
            retries = 0
            if (text == "pong") return
            scheduler.execute { handleEnvelope(text) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== ws || closed.get()) return
            ws = null
            if (code in 4000..4002) {
                connected = false
                val msg = when (code) {
                    4000 -> "此裝置已在其他地方連線"
                    4001 -> "房間已滿（最多 30 人）"
                    else -> "協定版本已過舊"
                }
                listener.onConnectionState(false, msg)
                closed.set(true)
            } else {
                scheduleReconnect("連線中斷（$code），重連中…")
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== ws || closed.get()) return
            ws = null
            Log.w(TAG, "WebSocket failure: ${t.message}")
            scheduleReconnect("連線失敗：${t.message ?: "網路錯誤"}，重連中…")
        }
    }

    private fun handleEnvelope(raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (msg.optString("t")) {
            "welcome" -> {
                connected = true
                // Mark existing peers offline until refreshed
                for ((k, p) in peers) peers[k] = p.copy(online = false)
                val arr = msg.optJSONArray("peers")
                if (arr != null) {
                    for (i in 0 until arr.length()) upsertPeer(arr.getJSONObject(i))
                }
                listener.onConnectionState(true, "已連線（房間 ${room.code.uppercase()}）")
                listener.onPeersChanged(getPeers())
            }
            "peer" -> {
                msg.optJSONObject("peer")?.let { upsertPeer(it) }
                listener.onPeersChanged(getPeers())
            }
            "msg" -> {
                val from = msg.optString("from")
                val data = msg.optString("data")
                val sender = peers[from] ?: return
                val opened = room.openMessage(data, from) ?: return
                val seq = opened.optLong("seq", -1L)
                if (seq <= sender.msgSeq) return
                peers[from] = sender.copy(msgSeq = seq)
                listener.onMessage(from, sender.name, opened)
            }
            "gone" -> {
                val id = msg.optString("id")
                peers.remove(id)
                listener.onPeerGone(id)
                listener.onPeersChanged(getPeers())
            }
        }
    }

    private fun upsertPeer(raw: JSONObject) {
        val id = raw.optString("id")
        if (id.isEmpty()) return
        val online = raw.optBoolean("online", false)
        val data = raw.optString("data")
        val old = peers[id]
        val opened = room.openState(data, id)
        if (opened == null) {
            if (old != null) peers[id] = old.copy(online = false)
            return
        }
        val seq = opened.optLong("seq", 0L)
        if (old != null && seq < old.stateSeq) return
        val beaconVal = opened.opt("beacon")
        val beacon = if (online && (beaconVal == "self" || beaconVal == "called")) beaconVal.toString() else null
        val nowMs = System.currentTimeMillis()
        val serverAgeMs = raw.optLong("age", 0L).coerceAtLeast(0L)
        val parsedPos = opened.optJSONObject("pos")?.let { p ->
            val lat = p.optDouble("lat", Double.NaN)
            val lng = p.optDouble("lng", Double.NaN)
            val acc = p.optDouble("acc", Double.NaN)
            val age = p.optLong("age", 0L).coerceAtLeast(0L)
            if (lat in -90.0..90.0 && lng in -180.0..180.0 && acc.isFinite() && acc >= 0.0) {
                PeerPos(lat = lat, lng = lng, accM = acc, fixTimeMs = nowMs - age - serverAgeMs)
            } else {
                null
            }
        }
        peers[id] = Peer(
            id = id,
            name = opened.optString("name", "訪客").trim().ifEmpty { "訪客" },
            online = online,
            away = opened.optBoolean("away", false),
            beacon = beacon,
            soundOk = opened.optBoolean("soundOk", false),
            isApp = opened.optBoolean("app", false),
            pos = parsedPos ?: old?.pos,
            stateSeq = seq,
            msgSeq = old?.msgSeq ?: 0L,
            seenAtMs = nowMs,
        )
    }
}
