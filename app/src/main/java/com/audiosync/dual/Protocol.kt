package com.audiosync.dual

/**
 * Shared wire-protocol constants for AudioSync.
 *
 * Audio format: 48 kHz, 16-bit signed PCM, stereo (interleaved L/R).
 * Frame size: 240 stereo frames = 5 ms = 960 bytes PCM payload.
 * Header: 20 bytes (magic + type + seq + captureTimeNs + payloadLen).
 * Total UDP datagram: 980 bytes — fits comfortably inside standard 1500-byte MTU.
 */
object Protocol {
    const val AUDIO_PORT = 49152
    const val CONTROL_PORT = 49153
    const val DISCOVERY_PORT = 49154

    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 2
    const val BYTES_PER_SAMPLE = 2
    const val FRAME_BYTES = CHANNELS * BYTES_PER_SAMPLE // 4 bytes per stereo frame
    const val SAMPLES_PER_PACKET = 240 // 5 ms at 48 kHz
    const val PCM_PAYLOAD_BYTES = SAMPLES_PER_PACKET * FRAME_BYTES // 960 bytes
    const val AUDIO_HEADER_BYTES = 20
    const val AUDIO_PACKET_BYTES = AUDIO_HEADER_BYTES + PCM_PAYLOAD_BYTES

    const val MAGIC_AUDIO = 0x41535943 // "ASYC"
    const val MAGIC_FEC = 0x41534643   // "ASFC" (XOR parity frame for FEC group)
    const val MAGIC_CTRL = 0x41534354  // "ASCT"
    const val FEC_GROUP_SIZE = 4       // 1 parity packet per 4 audio packets (+25% overhead)
    const val FEC_HEADER_BYTES = 12    // magic (4) + baseSeq (4) + payloadLen (4)
    const val DISCOVERY_MSG = "AUDIOSYNC_DISCOVER_V1"
    const val DISCOVERY_ACK = "AUDIOSYNC_RECEIVER_V1"

    // Control packet types (byte 4 after magic)
    const val CTRL_PING: Byte = 1         // Sender -> Receiver (t1)
    const val CTRL_PONG: Byte = 2         // Receiver -> Sender (t1, t2, t3)
    const val CTRL_SET_DELAY: Byte = 3    // Sender -> Receiver (targetDelayMs: Int)
    const val CTRL_PLAY_CHIRP: Byte = 4   // Sender -> Receiver (playAtReceiverTimeNs: Long)
    const val CTRL_CHIRP_ACK: Byte = 5    // Receiver -> Sender (playedAtReceiverTimeNs: Long)
    const val CTRL_NACK: Byte = 6         // Receiver -> Sender (missingSeq: Int)

    // Default buffer/delay settings
    const val DEFAULT_DELAY_MS = 90
    const val MIN_DELAY_MS = 15
    const val MAX_DELAY_MS = 500
    const val PREFS_NAME = "audiosync_prefs"
    const val PREF_SAVED_DELAY_MS = "saved_delay_ms"
    const val PREF_LAST_PEER_IP = "last_peer_ip"
    const val PREF_SESSION_KEY = "session_key_b64"
}
