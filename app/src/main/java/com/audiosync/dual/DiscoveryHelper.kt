package com.audiosync.dual

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Simple UDP broadcast discovery helper so Phone 1 finds Phone 2 automatically
 * over the same Wi-Fi network or Phone 1's mobile hotspot.
 */
object DiscoveryHelper {

    fun getLocalIpv4Address(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    fun getBroadcastAddresses(): List<InetAddress> {
        val result = mutableListOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return listOf(
                InetAddress.getByName("255.255.255.255")
            )
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (ia in intf.interfaceAddresses) {
                    val bcast = ia.broadcast ?: continue
                    if (bcast is Inet4Address) {
                        result.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (result.isEmpty()) {
            try {
                result.add(InetAddress.getByName("255.255.255.255"))
            } catch (_: Exception) {
            }
        }
        return result.distinct()
    }

    /**
     * Broadcasts a discovery probe and waits up to [timeoutMs] for a Receiver reply.
     * Returns the receiver's IP address string, or null if none found.
     */
    fun discoverReceiver(timeoutMs: Int = 2000): String? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = timeoutMs
            }
            val msgBytes = Protocol.DISCOVERY_MSG.toByteArray(Charsets.UTF_8)
            for (bcast in getBroadcastAddresses()) {
                val pkt = DatagramPacket(msgBytes, msgBytes.size, bcast, Protocol.DISCOVERY_PORT)
                try {
                    socket.send(pkt)
                } catch (_: Exception) {
                }
            }
            val recvBuf = ByteArray(128)
            val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
            socket.receive(recvPkt)
            val text = String(recvPkt.data, 0, recvPkt.length, Charsets.UTF_8)
            if (text.startsWith(Protocol.DISCOVERY_ACK)) {
                recvPkt.address.hostAddress
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            socket?.close()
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
