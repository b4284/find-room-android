package com.findroom.probe.fusion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashBeaconControllerTest {
    @Test
    fun outgoingCallLifecycleIgnoresUnrelatedPeerRepliesAndCancelsCleanly() {
        val ctrl = FlashBeaconController()
        val t0 = 10_000L

        ctrl.onOutgoingCallSent("peerA", t0, peerAlreadyFlashing = false)
        assertEquals(FlashBeaconController.OutgoingStatus.SENT, ctrl.outgoingStatus("peerA", t0 + 1_000L))

        // Reply from a different peer MUST be ignored (#40)
        assertFalse(ctrl.onOutgoingCallReply("peerB", "call-ask", null, t0 + 1_500L))
        assertFalse(ctrl.onOutgoingCallReply("peerB", "call-no", "refused", t0 + 1_600L))
        assertEquals(FlashBeaconController.OutgoingStatus.SENT, ctrl.outgoingStatus("peerA", t0 + 2_000L))

        // Valid call-ask transitions to ASKING (waits up to 35 s)
        assertTrue(ctrl.onOutgoingCallReply("peerA", "call-ask", null, t0 + 2_000L))
        assertEquals(FlashBeaconController.OutgoingStatus.ASKING, ctrl.outgoingStatus("peerA", t0 + 20_000L))
        assertEquals(FlashBeaconController.OutgoingStatus.NO_REPLY, ctrl.outgoingStatus("peerA", t0 + 38_000L))

        // Cancel while waiting returns peerA so caller sends `hush { mine: true }`
        ctrl.onOutgoingCallSent("peerA", t0, peerAlreadyFlashing = false)
        ctrl.onOutgoingCallReply("peerA", "call-ask", null, t0 + 500L)
        assertEquals("peerA", ctrl.cancelOutgoingIfWaiting(t0 + 1_000L))
        assertEquals(FlashBeaconController.OutgoingStatus.IDLE, ctrl.outgoingStatus("peerA", t0 + 1_100L))
    }

    @Test
    fun outgoingCallRefusedAndTimeoutWithoutCallAsk() {
        val ctrl = FlashBeaconController()
        val t0 = 50_000L

        ctrl.onOutgoingCallSent("peerA", t0, peerAlreadyFlashing = false)
        // 6 s silence -> NO_REPLY
        assertEquals(FlashBeaconController.OutgoingStatus.NO_REPLY, ctrl.outgoingStatus("peerA", t0 + 6_500L))

        ctrl.onOutgoingCallSent("peerA", t0 + 10_000L, peerAlreadyFlashing = false)
        assertTrue(ctrl.onOutgoingCallReply("peerA", "call-no", "refused", t0 + 11_000L))
        assertEquals(FlashBeaconController.OutgoingStatus.REFUSED, ctrl.outgoingStatus("peerA", t0 + 15_000L))
        // After 10 s cooldown -> back to IDLE
        assertEquals(FlashBeaconController.OutgoingStatus.IDLE, ctrl.outgoingStatus("peerA", t0 + 22_000L))
    }

    @Test
    fun incomingCallConsentRefusalCooldownBusyTimeoutAndHush() {
        val ctrl = FlashBeaconController()
        val t0 = 100_000L

        // Backgrounded -> ignore silently
        assertEquals(
            FlashBeaconController.IncomingCallAction.Ignore,
            ctrl.onIncomingCall("web1", "Alice", more = false, nowMs = t0, inForeground = false),
        )

        // Foreground call -> show prompt + send call-ask
        val a1 = ctrl.onIncomingCall("web1", "Alice", more = false, nowMs = t0, inForeground = true)
        assertTrue(a1 is FlashBeaconController.IncomingCallAction.ShowPromptAndSendCallAsk)
        assertTrue(ctrl.isBusyWithFlashOrPrompt())

        // Second peer calling while prompt is open -> busy
        val aBusy = ctrl.onIncomingCall("web2", "Bob", more = false, nowMs = t0 + 1_000L, inForeground = true)
        assertEquals(FlashBeaconController.IncomingCallAction.ReplyCallNo("web2", "busy"), aBusy)

        // User refuses -> call-no refused, and repeat within 10 s immediately returns refused without prompt
        val ref = ctrl.onUserRefusePrompt(t0 + 2_000L)
        assertEquals(FlashBeaconController.ReplyNo("web1", "refused"), ref)
        val aRepeat = ctrl.onIncomingCall("web1", "Alice", more = false, nowMs = t0 + 8_000L, inForeground = true)
        assertEquals(FlashBeaconController.IncomingCallAction.ReplyCallNo("web1", "refused"), aRepeat)

        // After 10 s cooldown -> prompt opens again; 30 s unanswered -> timeout
        val a2 = ctrl.onIncomingCall("web1", "Alice", more = false, nowMs = t0 + 13_000L, inForeground = true)
        assertTrue(a2 is FlashBeaconController.IncomingCallAction.ShowPromptAndSendCallAsk)
        assertNull(ctrl.checkPromptTimeout(t0 + 40_000L))
        assertEquals(FlashBeaconController.ReplyNo("web1", "timeout"), ctrl.checkPromptTimeout(t0 + 43_000L))

        // Hush withdraws prompt from same peer
        ctrl.onIncomingCall("web1", "Alice", more = false, nowMs = t0 + 50_000L, inForeground = true)
        assertFalse(ctrl.onIncomingHush("web2", mine = true).closedPrompt)
        assertTrue(ctrl.onIncomingHush("web1", mine = true).closedPrompt)
        assertFalse(ctrl.isBusyWithFlashOrPrompt())
    }

    @Test
    fun moreNeverBypassesConsentAndOnlyExtendsAcceptedPeer() {
        val ctrl = FlashBeaconController()
        val t0 = 200_000L

        // `more: true` while not flashing MUST be ignored (cannot bypass prompt!)
        assertEquals(
            FlashBeaconController.IncomingCallAction.Ignore,
            ctrl.onIncomingCall("web1", "Alice", more = true, nowMs = t0, inForeground = true),
        )
        assertFalse(ctrl.isBusyWithFlashOrPrompt())

        // Accept prompt from web1
        ctrl.onIncomingCall("web1", "Alice", more = false, nowMs = t0, inForeground = true)
        val allow = ctrl.onUserAllowPrompt(nowMs = t0 + 1_000L, nowMonoMs = 5_000L)!!
        assertEquals("called", allow.flash.mode)
        assertEquals(t0 + 31_000L, allow.flash.untilMs)

        // `more: true` from web2 ignored
        assertEquals(
            FlashBeaconController.IncomingCallAction.Ignore,
            ctrl.onIncomingCall("web2", "Bob", more = true, nowMs = t0 + 15_000L, inForeground = true),
        )
        assertEquals(t0 + 31_000L, ctrl.activeFlash!!.untilMs)

        // `more: true` from web1 extends 30 s
        val ext = ctrl.onIncomingCall("web1", "Alice", more = true, nowMs = t0 + 15_000L, inForeground = true)
        assertTrue(ext is FlashBeaconController.IncomingCallAction.ExtendedFlash)
        assertEquals(t0 + 45_000L, ctrl.activeFlash!!.untilMs)

        // `tick` returns monotonic elapsed ms; `hush { mine: true }` from web2 cannot stop web1's flash
        assertEquals(750L, ctrl.passedForTick(123.0, nowMonoMs = 5_750L))
        assertFalse(ctrl.onIncomingHush("web2", mine = true).stoppedFlash)
        assertTrue(ctrl.onIncomingHush("web1", mine = true).stoppedFlash)
        assertNull(ctrl.passedForTick(123.0, nowMonoMs = 6_000L))
    }

    @Test
    fun flashPatternMatchesWebFlashCodeAndAutoUltraSuppressedDuringBeacon() {
        // Exact 19-chip sequence from `public/flash-code.js`: 1001011001010100110 at 180 ms
        val expected = "1001011001010100110"
        for (i in expected.indices) {
            val lit = FlashBeaconController.litAt(i * 180L + 10L)
            assertEquals("chip $i", expected[i] == '1', lit)
        }
        // Wraps cleanly on second period
        assertTrue(FlashBeaconController.litAt(19 * 180L + 5L))

        // Section C: AutoBeaconController MUST NOT auto-trigger while peer beacon is active or App is flashing
        val auto = AutoBeaconController()
        assertFalse(
            auto.shouldAutoTrigger(
                peerId = "web1",
                peerOnline = true,
                peerAway = false,
                peerSoundOk = true,
                peerIsApp = false,
                seekIdle = true,
                gpsMeters = 20.0,
                selfAccM = 5.0,
                peerAccM = 5.0,
                nowMs = 1_000L,
                peerBeaconActive = true,
            ),
        )
        assertFalse(
            auto.shouldAutoTrigger(
                peerId = "web1",
                peerOnline = true,
                peerAway = false,
                peerSoundOk = true,
                peerIsApp = false,
                seekIdle = true,
                gpsMeters = 20.0,
                selfAccM = 5.0,
                peerAccM = 5.0,
                nowMs = 2_000L,
                selfBusyWithFlash = true,
            ),
        )
        // Once beacon ends, auto-trigger works immediately without consuming arm!
        assertTrue(
            auto.shouldAutoTrigger(
                peerId = "web1",
                peerOnline = true,
                peerAway = false,
                peerSoundOk = true,
                peerIsApp = false,
                seekIdle = true,
                gpsMeters = 20.0,
                selfAccM = 5.0,
                peerAccM = 5.0,
                nowMs = 3_000L,
                peerBeaconActive = false,
                selfBusyWithFlash = false,
            ),
        )
    }
}
