package com.audiosync.dual

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class PeerManagerTest {

    @Test
    fun addsMultiplePeersWithIndependentKeys() {
        val mgr = PeerManager()
        val k1 = SessionCrypto.encodeKey(SessionCrypto.generateKey())
        val k2 = SessionCrypto.encodeKey(SessionCrypto.generateKey())
        val k3 = SessionCrypto.encodeKey(SessionCrypto.generateKey())

        assertNotNull(mgr.addOrReplace("10.0.0.2", k1))
        assertNotNull(mgr.addOrReplace("10.0.0.3", k2))
        assertNotNull(mgr.addOrReplace("10.0.0.4", k3))
        assertEquals(3, mgr.count)

        val p2 = mgr.findByAddress(InetAddress.getByName("10.0.0.2"))
        val p3 = mgr.findByAddress(InetAddress.getByName("10.0.0.3"))
        assertNotNull(p2)
        assertNotNull(p3)
        // Cross-peer key isolation
        val encrypted = p2!!.crypto!!.encrypt(SessionCrypto.DIR_AUDIO_S2R, byteArrayOf(1, 2, 3, 4))
        assertNull(p3!!.crypto!!.decrypt(SessionCrypto.DIR_AUDIO_S2R, encrypted))
    }

    @Test
    fun rejectsUnknownAddressesAndInvalidIps() {
        val mgr = PeerManager()
        assertNull(mgr.addOrReplace("not-an-ip", null))
        mgr.addOrReplace("10.0.0.2", null)
        assertNull(mgr.findByAddress(InetAddress.getByName("10.0.0.99")))
    }

    @Test
    fun enforcesMaxPeerLimitAndAllowsReplace() {
        val mgr = PeerManager(maxPeers = 2)
        assertNotNull(mgr.addOrReplace("10.0.0.2", null))
        assertNotNull(mgr.addOrReplace("10.0.0.3", null))
        assertNull(mgr.addOrReplace("10.0.0.4", null))
        // Replacing existing peer still works even at capacity
        assertNotNull(mgr.addOrReplace("10.0.0.2", null))
        assertEquals(2, mgr.count)
    }

    @Test
    fun removesAndClearsPeersCleanly() {
        val mgr = PeerManager()
        mgr.addOrReplace("10.0.0.2", null)
        mgr.addOrReplace("10.0.0.3", null)
        assertTrue(mgr.remove("10.0.0.2"))
        assertEquals(1, mgr.count)
        mgr.clear()
        assertEquals(0, mgr.count)
    }
}
