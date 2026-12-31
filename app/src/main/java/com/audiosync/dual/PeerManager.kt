package com.audiosync.dual

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Thread-safe registry of paired Android receiver phones for Multi-Phone Party Mode.
 *
 * Each peer gets its own independent AES-128-GCM [SessionCrypto] key (from its own QR code)
 * and its own [ClockSyncEstimator]. Unknown/unpaired IPs are strictly ignored.
 */
class PeerManager(val maxPeers: Int = MAX_PEERS) {

    class Peer(
        val ip: String,
        val address: InetAddress,
        val crypto: SessionCrypto?,
        val clockSync: ClockSyncEstimator = ClockSyncEstimator()
    )

    companion object {
        const val MAX_PEERS = 6
    }

    private val peers = CopyOnWriteArrayList<Peer>()

    val count: Int
        get() = peers.size

    fun all(): List<Peer> = peers

    fun ips(): List<String> = peers.map { it.ip }

    fun hasAny(): Boolean = peers.isNotEmpty()

    /**
     * Adds or replaces a paired peer by [ip].
     * Returns the added [Peer], or null if [maxPeers] is reached for a new IP or IP is invalid.
     */
    fun addOrReplace(ip: String, keyBase64: String?): Peer? {
        if (!PairingPayload.isValidIpv4(ip)) return null
        val addr = try {
            InetAddress.getByName(ip)
        } catch (_: Exception) {
            return null
        }
        val crypto = keyBase64?.let { SessionCrypto.decodeKey(it) }?.let { SessionCrypto(it) }
        val existingIdx = peers.indexOfFirst { it.ip == ip }
        val peer = Peer(ip = ip, address = addr, crypto = crypto)
        if (existingIdx >= 0) {
            peers[existingIdx] = peer
            return peer
        }
        if (peers.size >= maxPeers) return null
        peers.add(peer)
        return peer
    }

    fun remove(ip: String): Boolean = peers.removeAll { it.ip == ip }

    fun clear() {
        peers.clear()
    }

    fun findByAddress(address: InetAddress?): Peer? {
        if (address == null) return null
        return peers.firstOrNull { it.address == address }
    }

    /** Returns the best available RTT across all synced peers (0.0 if none synced). */
    fun averageRttMs(): Double {
        val synced = peers.filter { it.clockSync.hasSync }
        if (synced.isEmpty()) return 0.0
        return synced.map { it.clockSync.rttMs }.average()
    }
}
