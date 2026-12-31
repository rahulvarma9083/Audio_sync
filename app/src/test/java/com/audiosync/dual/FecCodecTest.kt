package com.audiosync.dual

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

class FecCodecTest {

    private fun sampleFrame(seed: Int): ByteArray {
        val out = ByteArray(Protocol.PCM_PAYLOAD_BYTES)
        for (i in out.indices) {
            out[i] = ((seed * 37 + i * 13) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun recoversAnySingleDroppedFrameBitExact() {
        val baseSeq = 40
        val frames = List(Protocol.FEC_GROUP_SIZE) { idx -> sampleFrame(idx + 1) }
        val packet = FecCodec.buildParityPacket(baseSeq, frames, Protocol.PCM_PAYLOAD_BYTES)

        val bb = ByteBuffer.wrap(packet)
        assertEquals(Protocol.MAGIC_FEC, bb.int)
        assertEquals(baseSeq, bb.int)
        val len = bb.int
        assertEquals(Protocol.PCM_PAYLOAD_BYTES, len)
        val parity = ByteArray(len)
        bb.get(parity)

        for (dropIdx in 0 until Protocol.FEC_GROUP_SIZE) {
            val present = mutableMapOf<Int, ByteArray>()
            for (i in 0 until Protocol.FEC_GROUP_SIZE) {
                if (i != dropIdx) present[baseSeq + i] = frames[i]
            }
            val recovered = FecCodec.recoverSingleMissing(baseSeq, parity, present)
            assertNotNull("Expected recovery for dropIdx=$dropIdx", recovered)
            assertEquals(baseSeq + dropIdx, recovered!!.first)
            assertArrayEquals(frames[dropIdx], recovered.second)
        }
    }

    @Test
    fun returnsNullWhenTwoFramesMissing() {
        val baseSeq = 8
        val frames = List(Protocol.FEC_GROUP_SIZE) { idx -> sampleFrame(idx + 10) }
        val packet = FecCodec.buildParityPacket(baseSeq, frames, Protocol.PCM_PAYLOAD_BYTES)
        val parity = packet.copyOfRange(Protocol.FEC_HEADER_BYTES, packet.size)

        val present = mapOf(
            baseSeq to frames[0],
            baseSeq + 1 to frames[1]
        )
        assertNull(FecCodec.recoverSingleMissing(baseSeq, parity, present))
    }

    @Test
    fun groupBaseAlignsProperly() {
        assertEquals(0, FecCodec.groupBase(0))
        assertEquals(0, FecCodec.groupBase(3))
        assertEquals(4, FecCodec.groupBase(4))
        assertEquals(12, FecCodec.groupBase(15))
    }
}
