package com.findroom.probe.fusion

import kotlin.math.max

/**
 * Pure-Kotlin state machine for TALK #40 (Web 1.10.0 ↔ App 1.8.0) flash-beacon consent,
 * outgoing `call`/`call-ask`/`call-no`/`hush` tracking, incoming consent prompt with 10 s
 * refusal cooldown and 30 s timeout, exact 180 ms 19-chip flash pattern (`public/flash-code.js`),
 * and monotonic `tick`/`tock` timing.
 */
class FlashBeaconController {
    companion object {
        /** WCAG 2.3.1 / ITU-R BT.1702 photosensitive safety floor: 180 ms per chip (<= 3 flashes/s). */
        const val CHIP_MS = 180L
        val CODE = intArrayOf(1, 0, 0, 1, 0, 1, 1, 0, 0, 1, 0, 1, 0, 1, 0, 0, 1, 1, 0)
        val PERIOD_MS: Long = CHIP_MS * CODE.size

        const val OUTGOING_WAIT_MS = 6_000L
        const val OUTGOING_ASK_MS = 35_000L
        const val INCOMING_ASK_TIMEOUT_MS = 30_000L
        const val REFUSED_COOLDOWN_MS = 10_000L
        const val FLASH_DURATION_MS = 30_000L

        /** Whether the flash/torch should be lit at [elapsedMs] since pattern start. */
        fun litAt(elapsedMs: Long): Boolean {
            if (elapsedMs < 0L) return false
            val idx = ((elapsedMs / CHIP_MS) % CODE.size).toInt()
            return CODE[idx] == 1
        }
    }

    enum class OutgoingStatus {
        IDLE,
        SENT,
        ASKING,
        REFUSED,
        BUSY,
        NO_REPLY,
    }

    data class OutgoingCall(
        val peerId: String,
        val sentAtMs: Long,
        var answered: Boolean = false,
        var reply: String? = null, // "asking", "refused", "busy", "timeout"
        var repliedAtMs: Long = 0L,
    )

    data class IncomingPrompt(
        val fromId: String,
        val fromName: String,
        val askedAtMs: Long,
    )

    data class ActiveFlash(
        val mode: String, // "called" or "self"
        val forPeerId: String?,
        val title: String,
        val startedAtMonoMs: Long,
        var untilMs: Long,
    )

    sealed class IncomingCallAction {
        data object Ignore : IncomingCallAction()
        data class ReplyCallNo(val toId: String, val why: String) : IncomingCallAction()
        data class ShowPromptAndSendCallAsk(val fromId: String, val fromName: String, val alreadyShowing: Boolean) : IncomingCallAction()
        data class ExtendedFlash(val title: String, val untilMs: Long) : IncomingCallAction()
    }

    data class AllowResult(
        val fromId: String,
        val fromName: String,
        val flash: ActiveFlash,
    )

    data class ReplyNo(
        val toId: String,
        val why: String,
    )

    data class HushResult(
        val closedPrompt: Boolean,
        val stoppedFlash: Boolean,
    )

    var outgoing: OutgoingCall? = null
        private set
    var incomingPrompt: IncomingPrompt? = null
        private set
    var activeFlash: ActiveFlash? = null
        private set

    private val refusedAtMs = HashMap<String, Long>()

    fun reset() {
        outgoing = null
        incomingPrompt = null
        activeFlash = null
        refusedAtMs.clear()
    }

    /** True when App is either actively flashing or showing a consent prompt (blocks auto-ultra per #40 C). */
    fun isBusyWithFlashOrPrompt(): Boolean = activeFlash != null || incomingPrompt != null

    // ---- Section A: App -> Peer outgoing `call` ----

    fun onOutgoingCallSent(peerId: String, nowMs: Long, peerAlreadyFlashing: Boolean) {
        outgoing = OutgoingCall(peerId = peerId, sentAtMs = nowMs, answered = peerAlreadyFlashing)
    }

    fun onPeerBeaconUpdated(peerId: String, beacon: String?) {
        val cur = outgoing ?: return
        if (cur.peerId == peerId && beacon != null) {
            cur.answered = true
        }
    }

    /**
     * Handle `call-ask` or `call-no` from [fromId].
     * Strictly ignores replies from anyone other than the currently requested peer!
     */
    fun onOutgoingCallReply(fromId: String, kind: String, why: String?, nowMs: Long): Boolean {
        val cur = outgoing ?: return false
        if (cur.peerId != fromId || cur.answered) return false
        return when (kind) {
            "call-ask" -> {
                cur.reply = "asking"
                cur.repliedAtMs = nowMs
                true
            }
            "call-no" -> {
                cur.reply = why?.ifEmpty { "refused" } ?: "refused"
                cur.repliedAtMs = nowMs
                true
            }
            else -> false
        }
    }

    fun outgoingStatus(peerId: String, nowMs: Long): OutgoingStatus {
        val cur = outgoing ?: return OutgoingStatus.IDLE
        if (cur.peerId != peerId || cur.answered) return OutgoingStatus.IDLE
        return when (cur.reply) {
            "asking" -> if (nowMs - cur.repliedAtMs < OUTGOING_ASK_MS) OutgoingStatus.ASKING else OutgoingStatus.NO_REPLY
            "refused" -> if (nowMs - cur.repliedAtMs < REFUSED_COOLDOWN_MS) OutgoingStatus.REFUSED else OutgoingStatus.IDLE
            "busy" -> if (nowMs - cur.repliedAtMs < OUTGOING_WAIT_MS) OutgoingStatus.BUSY else OutgoingStatus.IDLE
            null -> if (nowMs - cur.sentAtMs < OUTGOING_WAIT_MS) OutgoingStatus.SENT else OutgoingStatus.NO_REPLY
            else -> if (nowMs - cur.repliedAtMs < OUTGOING_WAIT_MS) OutgoingStatus.NO_REPLY else OutgoingStatus.IDLE
        }
    }

    /**
     * If we are currently waiting (`SENT` or `ASKING`) for a peer (on cancel, peer switch, or leave),
     * clears outgoing state and returns that peerId so caller sends `hush { mine: true }`.
     */
    fun cancelOutgoingIfWaiting(nowMs: Long, onlyForPeerId: String? = null): String? {
        val cur = outgoing ?: return null
        if (onlyForPeerId != null && cur.peerId != onlyForPeerId) return null
        val st = outgoingStatus(cur.peerId, nowMs)
        val shouldHush = st == OutgoingStatus.SENT || st == OutgoingStatus.ASKING
        val targetId = cur.peerId
        outgoing = null
        return if (shouldHush) targetId else null
    }

    fun onPeerGone(peerId: String) {
        if (outgoing?.peerId == peerId) outgoing = null
        if (incomingPrompt?.fromId == peerId) incomingPrompt = null
    }

    // ---- Section B: Peer -> App incoming `call` / `hush` / `tick` ----

    fun onIncomingCall(
        fromId: String,
        fromName: String,
        more: Boolean,
        nowMs: Long,
        inForeground: Boolean,
    ): IncomingCallAction {
        val flash = activeFlash
        if (flash != null) {
            // Already flashing: only the peer we accepted for may extend by 30 s
            if (flash.forPeerId == fromId) {
                val nextTitle = "${fromName}在找你"
                flash.untilMs = nowMs + FLASH_DURATION_MS
                activeFlash = flash.copy(title = nextTitle, untilMs = flash.untilMs)
                return IncomingCallAction.ExtendedFlash(nextTitle, flash.untilMs)
            }
            return IncomingCallAction.Ignore
        }
        // `more: true` MUST NEVER trigger a new prompt when not actively flashing!
        if (more) return IncomingCallAction.Ignore
        // Backgrounded: stay silent (no reply)
        if (!inForeground) return IncomingCallAction.Ignore

        val lastRefused = refusedAtMs[fromId]
        if (lastRefused != null && nowMs - lastRefused < REFUSED_COOLDOWN_MS) {
            return IncomingCallAction.ReplyCallNo(fromId, "refused")
        }
        val currentPrompt = incomingPrompt
        if (currentPrompt != null && currentPrompt.fromId != fromId) {
            return IncomingCallAction.ReplyCallNo(fromId, "busy")
        }
        val alreadyShowing = currentPrompt != null && currentPrompt.fromId == fromId
        incomingPrompt = IncomingPrompt(fromId = fromId, fromName = fromName, askedAtMs = nowMs)
        return IncomingCallAction.ShowPromptAndSendCallAsk(fromId, fromName, alreadyShowing)
    }

    fun onUserAllowPrompt(nowMs: Long, nowMonoMs: Long): AllowResult? {
        val p = incomingPrompt ?: return null
        incomingPrompt = null
        refusedAtMs.remove(p.fromId)
        val flash = ActiveFlash(
            mode = "called",
            forPeerId = p.fromId,
            title = "${p.fromName}在找你",
            startedAtMonoMs = nowMonoMs,
            untilMs = nowMs + FLASH_DURATION_MS,
        )
        activeFlash = flash
        return AllowResult(p.fromId, p.fromName, flash)
    }

    fun onUserRefusePrompt(nowMs: Long): ReplyNo? {
        val p = incomingPrompt ?: return null
        incomingPrompt = null
        refusedAtMs[p.fromId] = nowMs
        return ReplyNo(p.fromId, "refused")
    }

    /** Called on 30 s prompt timeout or when App goes to background mid-prompt. */
    fun onPromptTimeoutOrBackground(): ReplyNo? {
        val p = incomingPrompt ?: return null
        incomingPrompt = null
        return ReplyNo(p.fromId, "timeout")
    }

    /** Check if current incoming prompt has exceeded 30 s. */
    fun checkPromptTimeout(nowMs: Long): ReplyNo? {
        val p = incomingPrompt ?: return null
        return if (nowMs - p.askedAtMs >= INCOMING_ASK_TIMEOUT_MS) {
            onPromptTimeoutOrBackground()
        } else {
            null
        }
    }

    fun onIncomingHush(fromId: String, mine: Boolean): HushResult {
        var closedPrompt = false
        if (incomingPrompt?.fromId == fromId) {
            incomingPrompt = null
            closedPrompt = true
        }
        var stoppedFlash = false
        val flash = activeFlash
        if (flash != null && flash.mode == "called" && !(mine && flash.forPeerId != fromId)) {
            activeFlash = null
            stoppedFlash = true
        }
        return HushResult(closedPrompt = closedPrompt, stoppedFlash = stoppedFlash)
    }

    fun stopFlash(): Boolean {
        if (activeFlash == null) return false
        activeFlash = null
        return true
    }

    fun isFlashExpired(nowMs: Long): Boolean {
        val flash = activeFlash ?: return false
        return nowMs >= flash.untilMs
    }

    /** Returns `passed` ms (monotonic) to reply in `tock { t, passed }`, or null if not flashing / bad `t`. */
    fun passedForTick(t: Double, nowMonoMs: Long): Long? {
        val flash = activeFlash ?: return null
        if (!t.isFinite()) return null
        return max(0L, nowMonoMs - flash.startedAtMonoMs)
    }
}
