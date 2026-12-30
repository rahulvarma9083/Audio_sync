package com.audiosync.dual

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Robust LAN / Hotspot discovery helper for AudioSync.
 *
 * Handles Android 10–16 quirks where:
 *  - Cellular / CLAT interfaces (e.g. v4-ccmni1 = 192.0.0.4) appear before wlan0/ap0.
 *  - Unbound UDP sockets send broadcasts out mobile data instead of the hotspot (ap0).
 *  - AP firmware drops UDP broadcast packets on hotspot networks.
 *
 * Uses interface-bound directed broadcast + fast parallel-style unicast /24 subnet sweep.
 */
object DiscoveryHelper {

    private val PREFERRED_PREFIXES = listOf("ap", "swlan", "softap", "wlan", "eth", "rndis", "usb")
    private val IGNORED_PREFIXES = listOf("lo", "ccmni", "v4-ccmni", "rmnet", "tun", "tap", "p2p", "dummy", "ifb", "sit", "gre")

    data class LanInterface(
        val name: String,
        val address: Inet4Address,
        val broadcast: Inet4Address?,
        val prefixLength: Short
    )

    private fun isPreferred(name: String): Boolean {
        val lower = name.lowercase()
        return PREFERRED_PREFIXES.any { lower.startsWith(it) }
    }

    private fun isIgnored(name: String): Boolean {
        val lower = name.lowercase()
        return IGNORED_PREFIXES.any { lower.startsWith(it) }
    }

    /** Returns active IPv4 LAN/hotspot interfaces (wlan0, ap0, swlan0, eth0, etc.). */
    fun getLanInterfaces(): List<LanInterface> {
        val preferred = mutableListOf<LanInterface>()
        val fallback = mutableListOf<LanInterface>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name ?: continue
                if (isIgnored(name)) continue
                for (ia in intf.interfaceAddresses) {
                    val addr = ia.address
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val bcast = ia.broadcast as? Inet4Address
                    val info = LanInterface(name, addr, bcast, ia.networkPrefixLength)
                    if (isPreferred(name)) {
                        preferred.add(info)
                    } else {
                        fallback.add(info)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return if (preferred.isNotEmpty()) preferred else fallback
    }

    /** Returns the best local IPv4 address to display (prefers Wi-Fi / hotspot over cellular). */
    fun getLocalIpv4Address(): String? {
        val lans = getLanInterfaces()
        return lans.firstOrNull()?.address?.hostAddress
    }

    /**
     * Finds the local interface IPv4 address that shares a subnet with [peer].
     * Critical on Android when both Wi-Fi (wlan0) and Hotspot (ap0) are active simultaneously:
     * binding UDP sockets to ap0's IP forces traffic out the hotspot instead of the default wlan0 route.
     */
    fun findLocalAddressForPeer(peer: InetAddress): Inet4Address? {
        val peerBytes = peer.address
        if (peerBytes.size != 4) return null
        val lans = getLanInterfaces()
        for (lan in lans) {
            val localBytes = lan.address.address
            if (localBytes.size != 4) continue
            val prefix = lan.prefixLength.toInt().coerceIn(8, 30)
            var match = true
            for (bit in 0 until prefix) {
                val byteIdx = bit / 8
                val mask = 1 shl (7 - (bit % 8))
                if ((localBytes[byteIdx].toInt() and mask) != (peerBytes[byteIdx].toInt() and mask)) {
                    match = false
                    break
                }
            }
            if (match) return lan.address
        }
        return null
    }

    /**
     * Discovers Phone 2 (Receiver) on Wi-Fi or mobile hotspot.
     *
     * Sends discovery probes using:
     *  1. Interface-bound directed broadcast (forces traffic onto ap0 / wlan0, not cellular).
     *  2. Unicast sweep across the /24 subnet (bypasses hotspot AP broadcast filtering).
     *  3. Limited broadcast 255.255.255.255 fallback.
     *
     * Returns the receiver's IPv4 address string, or null if timed out.
     */
    fun discoverReceiver(timeoutMs: Int = 2500): String? {
        val lans = getLanInterfaces()
        val myIps = lans.mapNotNull { it.address.hostAddress }.toSet()
        val msgBytes = Protocol.DISCOVERY_MSG.toByteArray(Charsets.UTF_8)

        // Probe on each active LAN/hotspot interface separately so the OS routes via that interface
        val targets = if (lans.isNotEmpty()) lans else listOf(null)
        val perInterfaceTimeout = (timeoutMs / targets.size).coerceAtLeast(1000)

        for (lan in targets) {
            var socket: DatagramSocket? = null
            try {
                socket = if (lan != null) {
                    DatagramSocket(InetSocketAddress(lan.address, 0))
                } else {
                    DatagramSocket()
                }.apply {
                    broadcast = true
                    reuseAddress = true
                    soTimeout = perInterfaceTimeout
                }

                // 1. Send directed broadcast on this interface
                val bcast = lan?.broadcast
                if (bcast != null) {
                    sendProbeSafe(socket, msgBytes, bcast)
                }

                // 2. Send global broadcast fallback
                try {
                    sendProbeSafe(socket, msgBytes, InetAddress.getByName("255.255.255.255"))
                } catch (_: Exception) {
                }

                // 3. Fast unicast /24 subnet sweep (works even when hotspot drops broadcasts)
                if (lan != null) {
                    val octets = lan.address.address
                    if (octets.size == 4) {
                        val b0 = octets[0].toInt() and 0xFF
                        val b1 = octets[1].toInt() and 0xFF
                        val b2 = octets[2].toInt() and 0xFF
                        val selfHost = octets[3].toInt() and 0xFF
                        for (host in 1..254) {
                            if (host == selfHost) continue
                            try {
                                val targetBytes = byteArrayOf(
                                    b0.toByte(),
                                    b1.toByte(),
                                    b2.toByte(),
                                    host.toByte()
                                )
                                val addr = InetAddress.getByAddress(targetBytes)
                                sendProbeSafe(socket, msgBytes, addr)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }

                // Wait for the first valid ACK (ignore our own IP if echoed back)
                val deadline = System.currentTimeMillis() + perInterfaceTimeout
                val recvBuf = ByteArray(128)
                while (System.currentTimeMillis() < deadline) {
                    val remain = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(100)
                    socket.soTimeout = remain
                    val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
                    try {
                        socket.receive(recvPkt)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val senderIp = recvPkt.address?.hostAddress ?: continue
                    if (senderIp in myIps) continue
                    val text = String(recvPkt.data, 0, recvPkt.length, Charsets.UTF_8)
                    if (text.startsWith(Protocol.DISCOVERY_ACK)) {
                        return senderIp
                    }
                }
            } catch (_: Exception) {
            } finally {
                socket?.close()
            }
        }
        return null
    }

    private fun sendProbeSafe(socket: DatagramSocket, msg: ByteArray, target: InetAddress) {
        try {
            socket.send(DatagramPacket(msg, msg.size, target, Protocol.DISCOVERY_PORT))
        } catch (_: Exception) {
        }
    }

    fun acquireMulticastLock(context: Context): WifiManager.MulticastLock? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock("AudioSyncDiscovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }
    }
}
