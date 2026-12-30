package com.audiosync.dual

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Estimates clock offset and RTT between Sender and Receiver using an NTP-style
 * 4-timestamp exchange over UDP (all timestamps use SystemClock.elapsedRealtimeNanos()).
 *
 * Offset definition: receiverTime ≈ senderTime + clockOffsetNs
 */
class ClockSyncEstimator {
    @Volatile
    var rttMs: Double = 0.0
        private set

    @Volatile
    var clockOffsetNs: Long = 0L
        private set

    @Volatile
    var hasSync: Boolean = false
        private set

    private val samples = ArrayDeque<Pair<Long, Long>>() // (rttNs, offsetNs)
    private val maxSamples = 12

    fun reset() {
        synchronized(samples) {
            samples.clear()
        }
        rttMs = 0.0
        clockOffsetNs = 0L
        hasSync = false
    }

    /**
     * Record a completed ping/pong exchange:
     * t1 = sender send time, t2 = receiver recv time,
     * t3 = receiver send time, t4 = sender recv time.
     */
    fun recordSample(t1: Long, t2: Long, t3: Long, t4: Long) {
        val rttNs = (t4 - t1) - (t3 - t2)
        if (rttNs < 0 || rttNs > 500_000_000L) return // ignore impossible/huge spikes

        val offsetNs = ((t2 - t1) + (t3 - t4)) / 2L
        synchronized(samples) {
            samples.addLast(rttNs to offsetNs)
            while (samples.size > maxSamples) {
                samples.removeFirst()
            }
            // Pick the lowest-RTT half of samples (NTP-style best-delay filtering)
            val sorted = samples.sortedBy { it.first }
            val bestCount = ((sorted.size + 1) / 2).coerceAtLeast(1)
            val best = sorted.take(bestCount)
            rttMs = best.map { it.first }.average() / 1_000_000.0
            clockOffsetNs = best.map { it.second }.average().toLong()
            hasSync = true
        }
    }

    /** Converts a sender elapsedRealtimeNanos timestamp to receiver elapsedRealtimeNanos. */
    fun senderToReceiverNs(senderNs: Long): Long = senderNs + clockOffsetNs

    companion object {
        fun nowNs(): Long = SystemClock.elapsedRealtimeNanos()

        fun buildPingPacket(target: InetAddress): DatagramPacket {
            val buf = ByteBuffer.allocate(13)
            buf.putInt(Protocol.MAGIC_CTRL)
            buf.put(Protocol.CTRL_PING)
            buf.putLong(nowNs())
            val bytes = buf.array()
            return DatagramPacket(bytes, bytes.size, target, Protocol.CONTROL_PORT)
        }

        fun buildSetDelayPacket(target: InetAddress, delayMs: Int): DatagramPacket {
            val buf = ByteBuffer.allocate(9)
            buf.putInt(Protocol.MAGIC_CTRL)
            buf.put(Protocol.CTRL_SET_DELAY)
            buf.putInt(delayMs)
            val bytes = buf.array()
            return DatagramPacket(bytes, bytes.size, target, Protocol.CONTROL_PORT)
        }

        fun buildPlayChirpPacket(target: InetAddress, playAtReceiverNs: Long): DatagramPacket {
            val buf = ByteBuffer.allocate(13)
            buf.putInt(Protocol.MAGIC_CTRL)
            buf.put(Protocol.CTRL_PLAY_CHIRP)
            buf.putLong(playAtReceiverNs)
            val bytes = buf.array()
            return DatagramPacket(bytes, bytes.size, target, Protocol.CONTROL_PORT)
        }

        fun sendUdpSafe(socket: DatagramSocket, packet: DatagramPacket) {
            try {
                socket.send(packet)
            } catch (_: Exception) {
            }
        }
    }
}
