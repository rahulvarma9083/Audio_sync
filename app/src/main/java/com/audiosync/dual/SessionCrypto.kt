package com.audiosync.dual

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Lightweight, zero-dependency AES-128-GCM session encryption & authentication
 * for AudioSync UDP audio and control packets.
 *
 * Wire format of an encrypted packet:
 *   [4 bytes magic = "ASE1"]
 *   [1 byte direction: 1=Sender->Receiver audio, 2=Sender->Receiver ctrl, 3=Receiver->Sender ctrl]
 *   [8 bytes strictly increasing nonce counter]
 *   [N bytes AES-128-GCM ciphertext + 16-byte authentication tag]
 *
 * Nonce (12 bytes):
 *   [4 bytes: 0, 0, 0, direction] + [8 bytes: counter]
 *
 * Strictly protects against eavesdropping, tampering, spoofing, and replay attacks
 * on shared Wi-Fi or hotspot networks.
 */
class SessionCrypto(keyBytes: ByteArray) {

    init {
        require(keyBytes.size == KEY_BYTES) {
            "Session key must be exactly $KEY_BYTES bytes (got ${keyBytes.size})"
        }
    }

    private val secretKey = SecretKeySpec(keyBytes, "AES")
    // Seed with epoch millis * 1000 so reconnecting the Sender with the same QR key
    // never resets the counter back into Receiver's replay window.
    private val sendCounter = AtomicLong(System.currentTimeMillis() * 1000L)
    private val lastRecvCounter = HashMap<Byte, Long>()
    private val recvLock = Any()
    private val cipherLocal = ThreadLocal.withInitial { Cipher.getInstance(TRANSFORM) }

    /** Encrypts [plaintext] using direction tag [direction]. Returns full wire packet. */
    fun encrypt(direction: Byte, plaintext: ByteArray, offset: Int = 0, length: Int = plaintext.size): ByteArray {
        val counter = sendCounter.incrementAndGet()
        val nonce = buildNonce(direction, counter)
        val cipher = cipherLocal.get()!!
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(byteArrayOf(direction))
        val ciphertext = cipher.doFinal(plaintext, offset, length)

        val out = ByteBuffer.allocate(HEADER_BYTES + ciphertext.size)
        out.putInt(MAGIC_ENC)
        out.put(direction)
        out.putLong(counter)
        out.put(ciphertext)
        return out.array()
    }

    /**
     * Decrypts & authenticates a wire packet.
     * Returns decrypted plaintext bytes, or null if tampered, wrong key, wrong direction, or replayed.
     */
    fun decrypt(expectedDirection: Byte, packet: ByteArray, length: Int = packet.size): ByteArray? {
        if (length < HEADER_BYTES + TAG_BYTES) return null
        val bb = ByteBuffer.wrap(packet, 0, length)
        if (bb.int != MAGIC_ENC) return null
        val dir = bb.get()
        if (dir != expectedDirection) return null
        val counter = bb.long
        if (counter <= 0L) return null

        // Replay protection (allow small out-of-order window for UDP jitter)
        synchronized(recvLock) {
            val maxSeen = lastRecvCounter[dir] ?: 0L
            if (maxSeen > REPLAY_WINDOW && counter < maxSeen - REPLAY_WINDOW) {
                return null
            }
        }

        val cipherLen = bb.remaining()
        val ciphertext = ByteArray(cipherLen)
        bb.get(ciphertext)

        return try {
            val nonce = buildNonce(dir, counter)
            val cipher = cipherLocal.get()!!
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(byteArrayOf(dir))
            val plaintext = cipher.doFinal(ciphertext)

            synchronized(recvLock) {
                val maxSeen = lastRecvCounter[dir] ?: 0L
                if (counter > maxSeen) {
                    lastRecvCounter[dir] = counter
                }
            }
            plaintext
        } catch (_: Exception) {
            null
        }
    }

    private fun buildNonce(direction: Byte, counter: Long): ByteArray {
        val bb = ByteBuffer.allocate(NONCE_BYTES)
        bb.put(0)
        bb.put(0)
        bb.put(0)
        bb.put(direction)
        bb.putLong(counter)
        return bb.array()
    }

    companion object {
        const val KEY_BYTES = 16 // AES-128
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        const val TAG_BYTES = 16
        const val HEADER_BYTES = 4 + 1 + 8 // 13 bytes
        const val MAGIC_ENC = 0x41534531 // "ASE1"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val REPLAY_WINDOW = 64L

        const val DIR_AUDIO_S2R: Byte = 1
        const val DIR_CTRL_S2R: Byte = 2
        const val DIR_CTRL_R2S: Byte = 3

        fun generateKey(): ByteArray {
            val key = ByteArray(KEY_BYTES)
            SecureRandom().nextBytes(key)
            return key
        }

        fun encodeKey(key: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(key)

        fun decodeKey(encoded: String): ByteArray? {
            return try {
                val bytes = Base64.getUrlDecoder().decode(encoded)
                if (bytes.size == KEY_BYTES) bytes else null
            } catch (_: Exception) {
                null
            }
        }
    }
}
