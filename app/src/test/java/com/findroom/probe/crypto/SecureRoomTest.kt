package com.findroom.probe.crypto

import com.findroom.probe.dsp.RangingEngine
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Verifies exact byte-for-byte interoperability against golden vectors generated directly
 * by Node.js running find-room's `public/secure.js` and `public/ranging.js`.
 */
class SecureRoomTest {
    private val code = "abcd2345"
    private val roomKey = "AQIDBAUGBwgJCgsMDQ4PEA"
    private val devA = "00112233445566778899aabbccddeeff"
    private val devB = "ffeeddccbbaa99887766554433221100"

    @Test
    fun `memberKey, publicId, and decryption match JS golden vectors byte-for-byte`() {
        val a = SecureRoom.open(code, roomKey, devA)
        val b = SecureRoom.open(code, roomKey, devB)

        assertEquals("3b4282ca600bd12c7a3ecd069ca5cd51885082e8fdd68c555b94cd4abba76f5c", a.memberKey)
        assertEquals("96be626c7a748f4e", a.id)
        assertEquals("eabd91a83297d3e0d862967a2c86dc40a4743cae64d9f283bae82362963f41ae", b.memberKey)
        assertEquals("cd4acda9a84c178f", b.id)

        // Ciphertexts sealed by Node.js `public/secure.js`
        val jsSealedState =
            "9D/6QDL/aO8097mt340cgYj0ZZv5izf0X0Xcs/0DxQ7vXS0BkqJtFfrMW7808xHqdCZp8x8Tp2X1mOim+JkwSloiob5AfdFEDMRxkC+zfAFqGSVYbAoDaXvaTc537Blpz1VDJVWOwyGJ2TkvPTZcZd+fn4M7lQ=="
        val openedState = b.openState(jsSealedState, a.id)
        assertNotNull("Must decrypt JS-sealed state", openedState)
        assertEquals("S24FE", openedState!!.getString("name"))
        assertEquals(true, openedState.getBoolean("soundOk"))
        assertEquals(1798719467183L, openedState.getLong("seq"))
        // Wrong sender ID must fail AAD check
        assertNull(b.openState(jsSealedState, b.id))

        val jsSealedMsg =
            "XcKVAPTZRbgUAqjm8vffjl2G1CdvdR9YadWHSCMr7Y5IVupI3y3WjGyuWapjE+W82BaKYxdEnFbwOokOeFAHIpcGWe3ILs3iV2SAs9WVSr2MpM6ee9Ds6JE+q3566G57oMo="
        val openedMsg = b.openMessage(jsSealedMsg, a.id)
        assertNotNull("Must decrypt JS-sealed peer message", openedMsg)
        assertEquals("sound-ask", openedMsg!!.getString("kind"))
        assertEquals("testAsk123456789012345", openedMsg.getString("id"))
        assertEquals(1798719467184L, openedMsg.getLong("seq"))

        // Round-trip Kotlin -> Kotlin
        val ktSealed = a.sealMessage(JSONObject().put("kind", "relay").put("limit", 24), b.id)
        val ktOpened = b.openMessage(ktSealed, a.id)
        assertNotNull(ktOpened)
        assertEquals("relay", ktOpened!!.getString("kind"))
        assertEquals(24, ktOpened.getInt("limit"))
    }

    @Test
    fun `deriveCode and makeSignals match JS golden vectors exactly`() {
        val derived = SecureRoom.deriveCode(roomKey, "find-room sound|relay1|0", RangingEngine.CODE_BYTES)
        val expected = byteArrayOf(
            191.toByte(), 212.toByte(), 207.toByte(), 154.toByte(), 42, 39, 109,
            248.toByte(), 133.toByte(), 222.toByte(), 116, 222.toByte(), 29,
        )
        assertArrayEquals(expected, derived)

        val (first, second) = RangingEngine.makeSignals(derived)
        // PR #7: derived[0] = 191, 191 % 6 = 5 -> PATTERNS[5] = 0b1100 (2 down, 2 up)
        assertEquals(listOf(false, false, true, true), first.map { it.rising })
        assertEquals(listOf(true, true, false, false), second.map { it.rising })
        assertEquals(0.1332513427734375, first[1].at, 1e-12)
        assertEquals(0.363499755859375, first[3].at, 1e-12)
        assertEquals(0.1388311767578125, second[1].at, 1e-12)
        assertEquals(0.408294677734375, second[3].at, 1e-12)
    }

    @Test
    fun `parseInviteUrl handles raw links and links inside chat messages`() {
        val inv = SecureRoom.parseInviteUrl("快進來 https://find-room.demo.workers.dev/r/abcd2345?utm=line#AQIDBAUGBwgJCgsMDQ4PEA 這裡")
        assertNotNull(inv)
        assertEquals("wss://find-room.demo.workers.dev/ws/abcd2345", inv!!.wsUrl)
        assertEquals("abcd2345", inv.code)
        assertEquals("AQIDBAUGBwgJCgsMDQ4PEA", inv.roomKey)
        assertNull(SecureRoom.parseInviteUrl("https://find-room.demo.workers.dev/r/abcd2345"))
    }
}
