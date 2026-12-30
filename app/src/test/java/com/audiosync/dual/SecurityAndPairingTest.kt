package com.audiosync.dual

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndPairingTest {

    @Test
    fun encryptDecryptRoundTrip() {
        val key = SessionCrypto.generateKey()
        val sender = SessionCrypto(key)
        val receiver = SessionCrypto(key)

        val audio = ByteArray(980) { (it * 7 and 0xFF).toByte() }
        val wire = sender.encrypt(SessionCrypto.DIR_AUDIO_S2R, audio)
        val decrypted = receiver.decrypt(SessionCrypto.DIR_AUDIO_S2R, wire)
        assertNotNull(decrypted)
        assertArrayEquals(audio, decrypted)
    }

    @Test
    fun tamperedPacketIsRejected() {
        val key = SessionCrypto.generateKey()
        val sender = SessionCrypto(key)
        val receiver = SessionCrypto(key)

        val plain = "SYNC_PING_PAYLOAD".toByteArray()
        val wire = sender.encrypt(SessionCrypto.DIR_CTRL_S2R, plain)
        // Flip one bit in the ciphertext
        wire[wire.size - 1] = (wire[wire.size - 1].toInt() xor 0x01).toByte()
        assertNull(receiver.decrypt(SessionCrypto.DIR_CTRL_S2R, wire))
    }

    @Test
    fun wrongKeyIsRejected() {
        val sender = SessionCrypto(SessionCrypto.generateKey())
        val wrongReceiver = SessionCrypto(SessionCrypto.generateKey())

        val wire = sender.encrypt(SessionCrypto.DIR_AUDIO_S2R, byteArrayOf(1, 2, 3, 4, 5))
        assertNull(wrongReceiver.decrypt(SessionCrypto.DIR_AUDIO_S2R, wire))
    }

    @Test
    fun wrongDirectionIsRejected() {
        val key = SessionCrypto.generateKey()
        val sender = SessionCrypto(key)
        val receiver = SessionCrypto(key)

        val wire = sender.encrypt(SessionCrypto.DIR_AUDIO_S2R, byteArrayOf(10, 20, 30))
        assertNull(receiver.decrypt(SessionCrypto.DIR_CTRL_S2R, wire))
    }

    @Test
    fun staleReplayIsRejected() {
        val key = SessionCrypto.generateKey()
        val sender = SessionCrypto(key)
        val receiver = SessionCrypto(key)

        val firstPacket = sender.encrypt(SessionCrypto.DIR_AUDIO_S2R, byteArrayOf(1, 2, 3))
        assertNotNull(receiver.decrypt(SessionCrypto.DIR_AUDIO_S2R, firstPacket))

        // Advance receiver past replay window (64 packets)
        repeat(70) {
            val pkt = sender.encrypt(SessionCrypto.DIR_AUDIO_S2R, byteArrayOf(it.toByte()))
            assertNotNull(receiver.decrypt(SessionCrypto.DIR_AUDIO_S2R, pkt))
        }

        // Replaying packet #1 must fail
        assertNull(receiver.decrypt(SessionCrypto.DIR_AUDIO_S2R, firstPacket))
    }

    @Test
    fun qrPairingPayloadRoundTrip() {
        val key = SessionCrypto.generateKey()
        val keyB64 = SessionCrypto.encodeKey(key)
        val orig = PairingPayload(ip = "10.159.145.137", audioPort = 49152, controlPort = 49153, keyBase64 = keyB64)
        val uri = orig.toUriString()
        val parsed = PairingPayload.parse(uri)
        assertNotNull(parsed)
        assertEquals("10.159.145.137", parsed!!.ip)
        assertEquals(49152, parsed.audioPort)
        assertEquals(49153, parsed.controlPort)
        assertArrayEquals(key, parsed.decodeKeyBytes())
    }

    @Test
    fun invalidQrPayloadsAreRejected() {
        val validKey = SessionCrypto.encodeKey(SessionCrypto.generateKey())
        assertNull(PairingPayload.parse("https://evil.example/pair?ip=1.2.3.4&k=$validKey"))
        assertNull(PairingPayload.parse("audiosync://pair?v=1&ip=999.1.1.1&k=$validKey"))
        assertNull(PairingPayload.parse("audiosync://pair?v=1&ip=10.0.0.2&ap=80&k=$validKey"))
        assertNull(PairingPayload.parse("audiosync://pair?v=1&ip=10.0.0.2&k=shortkey"))
        assertTrue(PairingPayload.isValidIpv4("10.159.145.137"))
    }
}
