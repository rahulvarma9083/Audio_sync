package com.audiosync.dual

import java.nio.ByteBuffer

/**
 * Lightweight, zero-allocation-friendly XOR Forward Erasure Correction (FEC) codec
 * for AudioSync's hybrid UDP + FEC + NACK lossless transport.
 *
 * Every [Protocol.FEC_GROUP_SIZE] (4) consecutive PCM frames share 1 parity frame
 * containing their byte-wise XOR. If any 1 frame in the group is lost on Wi-Fi,
 * it is reconstructed bit-for-bit identically in 0 ms with zero round-trip delay.
 * (If 2+ frames in the same group are lost, the receiver triggers CTRL_NACK.)
 */
object FecCodec {

    fun groupBase(seq: Int): Int =
        Math.floorDiv(seq, Protocol.FEC_GROUP_SIZE) * Protocol.FEC_GROUP_SIZE

    /** Builds a wire-ready FEC plaintext packet: [MAGIC_FEC][baseSeq][payloadLen][xorPayload]. */
    fun buildParityPacket(baseSeq: Int, frames: List<ByteArray>, payloadLen: Int): ByteArray {
        val out = ByteArray(Protocol.FEC_HEADER_BYTES + payloadLen)
        val bb = ByteBuffer.wrap(out)
        bb.putInt(Protocol.MAGIC_FEC)
        bb.putInt(baseSeq)
        bb.putInt(payloadLen)
        for (frame in frames) {
            val n = minOf(frame.size, payloadLen)
            for (i in 0 until n) {
                out[Protocol.FEC_HEADER_BYTES + i] =
                    (out[Protocol.FEC_HEADER_BYTES + i].toInt() xor frame[i].toInt()).toByte()
            }
        }
        return out
    }

    /**
     * Attempts to reconstruct the single missing frame in a group of [Protocol.FEC_GROUP_SIZE].
     *
     * @param baseSeq first sequence number of the group
     * @param parity  XOR payload bytes (length == payloadLen)
     * @param present map containing the available frames in the group (keyed by seq)
     * @return Pair(missingSeq, reconstructedPcmBytes), or null if 0 or 2+ frames are missing
     */
    fun recoverSingleMissing(
        baseSeq: Int,
        parity: ByteArray,
        present: Map<Int, ByteArray>
    ): Pair<Int, ByteArray>? {
        var missingSeq = -1
        for (offset in 0 until Protocol.FEC_GROUP_SIZE) {
            val seq = baseSeq + offset
            if (!present.containsKey(seq)) {
                if (missingSeq != -1) {
                    // 2+ frames missing in this group -> caller should use CTRL_NACK
                    return null
                }
                missingSeq = seq
            }
        }
        if (missingSeq == -1) return null

        val recovered = parity.copyOf()
        for (offset in 0 until Protocol.FEC_GROUP_SIZE) {
            val seq = baseSeq + offset
            if (seq == missingSeq) continue
            val frame = present[seq] ?: return null
            val n = minOf(frame.size, recovered.size)
            for (i in 0 until n) {
                recovered[i] = (recovered[i].toInt() xor frame[i].toInt()).toByte()
            }
        }
        return missingSeq to recovered
    }
}
