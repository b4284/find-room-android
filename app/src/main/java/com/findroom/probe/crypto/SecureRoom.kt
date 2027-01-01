package com.findroom.probe.crypto

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Byte-for-byte compatible port of find-room's `public/secure.js`.
 * Uses HKDF-SHA256 + AES-256-GCM with AAD bound to `code|context`.
 */
class SecureRoom private constructor(
    val code: String,
    val roomKey: String,
    val memberKey: String,
    val id: String,
    private val aesKey: SecretKeySpec,
) {
    private var seq: Long = 0L

    @Synchronized
    fun sealState(state: JSONObject): String = seal(state, "state|$id")

    fun openState(data: String, fromId: String): JSONObject? = open(data, "state|$fromId")

    @Synchronized
    fun sealMessage(msg: JSONObject, toId: String): String = seal(msg, "msg|$id|$toId")

    fun openMessage(data: String, fromId: String): JSONObject? = open(data, "msg|$fromId|$id")

    private fun seal(body: JSONObject, context: String): String {
        seq = maxOf(seq + 1L, System.currentTimeMillis())
        val payload = JSONObject(body.toString()).apply { put("seq", seq) }
        val plain = payload.toString().toByteArray(StandardCharsets.UTF_8)
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        cipher.updateAAD("$code|$context".toByteArray(StandardCharsets.UTF_8))
        val sealed = cipher.doFinal(plain)
        val out = ByteArray(iv.size + sealed.size)
        iv.copyInto(out, 0)
        sealed.copyInto(out, iv.size)
        return Base64.getEncoder().encodeToString(out)
    }

    private fun open(data: String, context: String): JSONObject? {
        return try {
            val raw = Base64.getDecoder().decode(data)
            if (raw.size <= 12 + 16) return null
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
            cipher.updateAAD("$code|$context".toByteArray(StandardCharsets.UTF_8))
            val plain = cipher.doFinal(ct)
            JSONObject(String(plain, StandardCharsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val rng = SecureRandom()
        private val ROOM_CODE_RE = Regex("^[2-9a-hjkmnp-z]{8}$")
        private val KEY_RE = Regex("^[A-Za-z0-9_-]{22}$")
        private val INVITE_RE = Regex("(https?://[^\\s/?#]+)/r/([^\\s/?#]+)[^\\s#]*#([A-Za-z0-9_-]{22})")

        data class RoomInvite(
            val origin: String, // e.g. https://find-room.example.workers.dev
            val wsUrl: String, // e.g. wss://find-room.example.workers.dev/ws/abcd2345
            val code: String,
            val roomKey: String,
        )

        fun isRoomCode(code: String): Boolean = ROOM_CODE_RE.matches(code)
        fun isRoomKey(key: String): Boolean = KEY_RE.matches(key)

        /** Parse an invite link (even surrounded by chat message text). */
        fun parseInviteUrl(raw: String): RoomInvite? {
            val m = INVITE_RE.find(raw.trim()) ?: return null
            val origin = m.groupValues[1]
            val code = m.groupValues[2].lowercase()
            val key = m.groupValues[3]
            if (!isRoomCode(code) || !isRoomKey(key)) return null
            val wsOrigin = when {
                origin.startsWith("https://") -> "wss://" + origin.removePrefix("https://")
                origin.startsWith("http://") -> "ws://" + origin.removePrefix("http://")
                else -> return null
            }
            return RoomInvite(origin, "$wsOrigin/ws/$code", code, key)
        }

        fun newRoomKey(): String {
            val bytes = ByteArray(16).also { rng.nextBytes(it) }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun newDeviceKey(): String {
            val bytes = ByteArray(16).also { rng.nextBytes(it) }
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun open(code: String, roomKey: String, deviceKey: String): SecureRoom {
            require(isRoomCode(code)) { "Invalid room code: $code" }
            require(isRoomKey(roomKey)) { "Invalid room key" }
            val memberKey = sha256Hex("$deviceKey:$code")
            val id = sha256Hex(memberKey).substring(0, 16)
            val ikm = decodeRoomKey(roomKey)
            val aesBytes = hkdfSha256(
                ikm = ikm,
                salt = code.toByteArray(StandardCharsets.UTF_8),
                info = "find-room v2".toByteArray(StandardCharsets.UTF_8),
                length = 32,
            )
            return SecureRoom(code, roomKey, memberKey, id, SecretKeySpec(aesBytes, "AES"))
        }

        /** Matches `deriveCode(roomKey, purpose, length)` in `public/secure.js`. */
        fun deriveCode(roomKey: String, purpose: String, length: Int): ByteArray =
            hkdfSha256(
                ikm = decodeRoomKey(roomKey),
                salt = ByteArray(0),
                info = purpose.toByteArray(StandardCharsets.UTF_8),
                length = length,
            )

        private fun decodeRoomKey(roomKey: String): ByteArray =
            Base64.getUrlDecoder().decode(roomKey)

        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        /** RFC 5869 HKDF-SHA256 matching WebCrypto HKDF behavior (empty salt = 32 zero bytes). */
        fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
            val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
            val prk = hmacSha256(actualSalt, ikm)
            val out = ByteArray(length)
            var t = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                val input = ByteArray(t.size + info.size + 1)
                t.copyInto(input, 0)
                info.copyInto(input, t.size)
                input[input.size - 1] = counter.toByte()
                t = hmacSha256(prk, input)
                val take = minOf(t.size, length - offset)
                t.copyInto(out, offset, 0, take)
                offset += take
                counter++
            }
            return out
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }
    }
}
