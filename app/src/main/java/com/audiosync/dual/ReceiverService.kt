package com.audiosync.dual

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.TreeMap
import kotlin.math.abs

class ReceiverService : Service() {

    companion object {
        const val ACTION_START = "com.audiosync.dual.receiver.START"
        const val ACTION_STOP = "com.audiosync.dual.receiver.STOP"
        const val ACTION_SET_DELAY = "com.audiosync.dual.receiver.SET_DELAY"
        const val EXTRA_DELAY_MS = "delay_ms"

        private const val CHANNEL_ID = "audiosync_receiver"
        private const val NOTIF_ID = 1002

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var currentQrUri: String? = null
            private set

        @Volatile
        var currentLocalIp: String? = null
            private set
    }

    private data class AudioFrame(
        val seq: Int,
        val senderCaptureNs: Long,
        val pcm: ByteArray
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var audioSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var discoverySocket: DatagramSocket? = null
    private var audioTrack: AudioTrack? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private var recvJob: Job? = null
    private var playJob: Job? = null
    private var ctrlJob: Job? = null
    private var discJob: Job? = null

    private val jitterBuffer = TreeMap<Int, AudioFrame>()
    private val fecParityMap = HashMap<Int, ByteArray>()
    private val nackSentMs = HashMap<Int, Long>()
    private val jitterLock = Any()
    @Volatile
    private var senderCtrlAddress: java.net.InetAddress? = null
    @Volatile
    private var senderCtrlPort: Int = 0
    @Volatile
    private var fecRecoveredCount: Long = 0L
    @Volatile
    private var nackSentCount: Long = 0L
    @Volatile
    private var reorderedCount: Long = 0L
    @Volatile
    private var lostCount: Long = 0L
    @Volatile
    private var lastSeqEnqueued: Int = -1
    @Volatile
    private var nextPlaySeq: Int = -1
    private val clockSync = ClockSyncEstimator()

    @Volatile
    private var sessionCrypto: SessionCrypto? = null

    @Volatile
    private var targetDelayMs: Int = Protocol.DEFAULT_DELAY_MS

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val prefs = getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE)
        targetDelayMs = prefs.getInt(Protocol.PREF_SAVED_DELAY_MS, Protocol.DEFAULT_DELAY_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForegroundWithType("Listening for Phone 1...")
                startReceiver()
            }
            ACTION_SET_DELAY -> {
                targetDelayMs = intent.getIntExtra(EXTRA_DELAY_MS, targetDelayMs)
                    .coerceIn(Protocol.MIN_DELAY_MS, Protocol.MAX_DELAY_MS)
                getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
                    .putInt(Protocol.PREF_SAVED_DELAY_MS, targetDelayMs).apply()
                emitStatus("Delay set to $targetDelayMs ms", running = isRunning)
            }
            ACTION_STOP -> {
                stopReceiver()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithType(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startReceiver() {
        stopReceiver()
        isRunning = true
        synchronized(jitterLock) {
            jitterBuffer.clear()
            fecParityMap.clear()
            nackSentMs.clear()
            lastSeqEnqueued = -1
            nextPlaySeq = -1
        }
        fecRecoveredCount = 0L
        nackSentCount = 0L
        reorderedCount = 0L
        lostCount = 0L
        clockSync.reset()

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioSync::Receiver").apply {
            acquire(6 * 60 * 60 * 1000L)
        }
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
        wifiLock = wm?.createWifiLock(
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "AudioSync::ReceiverWifi"
        )?.apply {
            setReferenceCounted(false)
            acquire()
        }
        multicastLock = DiscoveryHelper.acquireMulticastLock(this)

        scope.launch {
            try {
                audioSocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 1024 * 1024
                    bind(InetSocketAddress("0.0.0.0", Protocol.AUDIO_PORT))
                }
                controlSocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", Protocol.CONTROL_PORT))
                }
                discoverySocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress("0.0.0.0", Protocol.DISCOVERY_PORT))
                }

                val minBuf = AudioTrack.getMinBufferSize(
                    Protocol.SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(Protocol.PCM_PAYLOAD_BYTES * 24)

                audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(Protocol.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                    .build()

                audioTrack?.play()

                val myIp = DiscoveryHelper.getLocalIpv4Address() ?: "0.0.0.0"
                val keyBytes = SessionCrypto.generateKey()
                sessionCrypto = SessionCrypto(keyBytes)
                currentLocalIp = myIp
                currentQrUri = if (myIp != "0.0.0.0") {
                    PairingPayload(
                        ip = myIp,
                        audioPort = Protocol.AUDIO_PORT,
                        controlPort = Protocol.CONTROL_PORT,
                        keyBase64 = SessionCrypto.encodeKey(keyBytes)
                    ).toUriString()
                } else {
                    null
                }
                emitStatus("Secure receiver ready at $myIp (scan QR to pair)", running = true)

                startDiscoveryLoop()
                startControlLoop()
                startAudioRecvLoop()
                startAudioPlayLoop()
            } catch (e: Exception) {
                emitStatus("Receiver error: ${e.message}", running = false)
                stopReceiver()
                stopSelf()
            }
        }
    }

    private fun startDiscoveryLoop() {
        discJob = scope.launch {
            val buf = ByteArray(128)
            val pkt = DatagramPacket(buf, buf.size)
            while (isActive && isRunning) {
                val sock = discoverySocket ?: break
                try {
                    sock.receive(pkt)
                    val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    if (text.startsWith(Protocol.DISCOVERY_MSG)) {
                        val reply = Protocol.DISCOVERY_ACK.toByteArray(Charsets.UTF_8)
                        val resp = DatagramPacket(reply, reply.size, pkt.address, pkt.port)
                        sock.send(resp)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startControlLoop() {
        ctrlJob = scope.launch {
            val buf = ByteArray(192)
            val pkt = DatagramPacket(buf, buf.size)
            while (isActive && isRunning) {
                val sock = controlSocket ?: break
                try {
                    sock.receive(pkt)
                    val t2 = ClockSyncEstimator.nowNs()
                    val crypto = sessionCrypto
                    val payload = if (crypto != null) {
                        val dec = crypto.decrypt(SessionCrypto.DIR_CTRL_S2R, pkt.data, pkt.length)
                        if (dec != null) {
                            dec
                        } else {
                            // Allow unencrypted manual-IP fallback ONLY if packet isn't tagged ASE1
                            if (pkt.length >= 4 && ByteBuffer.wrap(pkt.data, 0, 4).int == SessionCrypto.MAGIC_ENC) {
                                continue
                            }
                            pkt.data.copyOf(pkt.length)
                        }
                    } else {
                        pkt.data.copyOf(pkt.length)
                    }
                    val wasEncrypted = pkt.length >= 4 &&
                        ByteBuffer.wrap(pkt.data, 0, 4).int == SessionCrypto.MAGIC_ENC

                    val bb = ByteBuffer.wrap(payload)
                    if (bb.remaining() < 5) continue
                    val magic = bb.int
                    if (magic != Protocol.MAGIC_CTRL) continue
                    when (bb.get()) {
                        Protocol.CTRL_PING -> {
                            senderCtrlAddress = pkt.address
                            senderCtrlPort = pkt.port
                            if (bb.remaining() >= 8) {
                                val t1 = bb.long
                                val t3 = ClockSyncEstimator.nowNs()
                                val respBuf = ByteBuffer.allocate(29)
                                respBuf.putInt(Protocol.MAGIC_CTRL)
                                respBuf.put(Protocol.CTRL_PONG)
                                respBuf.putLong(t1)
                                respBuf.putLong(t2)
                                respBuf.putLong(t3)
                                val plain = respBuf.array()
                                val wire = if (wasEncrypted && crypto != null) {
                                    crypto.encrypt(SessionCrypto.DIR_CTRL_R2S, plain)
                                } else {
                                    plain
                                }
                                sock.send(DatagramPacket(wire, wire.size, pkt.address, pkt.port))
                            }
                        }
                        Protocol.CTRL_SET_DELAY -> {
                            if (bb.remaining() >= 4) {
                                targetDelayMs = bb.int.coerceIn(
                                    Protocol.MIN_DELAY_MS,
                                    Protocol.MAX_DELAY_MS
                                )
                                getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
                                    .putInt(Protocol.PREF_SAVED_DELAY_MS, targetDelayMs).apply()
                                emitStatus("Auto-synced delay: $targetDelayMs ms", running = true)
                            }
                        }
                        Protocol.CTRL_PLAY_CHIRP -> {
                            if (bb.remaining() >= 8) {
                                val playAtNs = bb.long
                                scope.launch {
                                    // Busy-wait/sleep until exact scheduled monotonic timestamp
                                    while (true) {
                                        val remainNs = playAtNs - ClockSyncEstimator.nowNs()
                                        if (remainNs <= 1_000_000L) break
                                        val sleepMs = (remainNs / 1_000_000L) - 1L
                                        if (sleepMs > 0) Thread.sleep(sleepMs)
                                    }
                                    AcousticCalibrator.playChirpBlocking()
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startAudioRecvLoop() {
        recvJob = scope.launch {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ByteArray(Protocol.AUDIO_PACKET_BYTES + 128)
            val pkt = DatagramPacket(buf, buf.size)
            var rxOk = 0L
            var rxFail = 0L
            var peakSample = 0
            var lastStatsMs = System.currentTimeMillis()
            while (isActive && isRunning) {
                val sock = audioSocket ?: break
                try {
                    sock.receive(pkt)
                    val crypto = sessionCrypto
                    val isEnc = pkt.length >= 4 &&
                        ByteBuffer.wrap(pkt.data, 0, 4).int == SessionCrypto.MAGIC_ENC
                    val payload = if (crypto != null && isEnc) {
                        val dec = crypto.decrypt(SessionCrypto.DIR_AUDIO_S2R, pkt.data, pkt.length)
                        if (dec == null) {
                            rxFail++
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastStatsMs > 1200) {
                                val qSize = synchronized(jitterLock) { jitterBuffer.size }
                                emitStatus(
                                    "RX: $rxOk pkts | fail: $rxFail (re-scan QR?)\nQueue: $qSize | Delay: $targetDelayMs ms",
                                    running = true
                                )
                                lastStatsMs = nowMs
                            }
                            continue
                        }
                        dec
                    } else {
                        pkt.data.copyOf(pkt.length)
                    }
                    if (payload.size < Protocol.FEC_HEADER_BYTES) continue
                    val bb = ByteBuffer.wrap(payload)
                    val pktMagic = bb.int
                    if (pktMagic == Protocol.MAGIC_FEC) {
                        val baseSeq = bb.int
                        val payloadLen = bb.int
                        if (payloadLen <= 0 || bb.remaining() < payloadLen) continue
                        val parity = ByteArray(payloadLen)
                        bb.get(parity)
                        tryRecoverWithFecLocked(baseSeq, parity)
                        continue
                    }
                    if (pktMagic != Protocol.MAGIC_AUDIO || payload.size < Protocol.AUDIO_HEADER_BYTES) continue
                    val seq = bb.int
                    val captureNs = bb.long
                    val payloadLen = bb.int
                    if (payloadLen <= 0 || bb.remaining() < payloadLen) continue
                    val alignedLen = payloadLen - (payloadLen % Protocol.FRAME_BYTES)
                    if (alignedLen <= 0) continue
                    val pcm = ByteArray(alignedLen)
                    bb.get(pcm)
                    rxOk++
                    // Sample peak amplitude for live diagnostics
                    var i = 0
                    while (i + 1 < alignedLen) {
                        val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
                        val a = if (s < 0) -s else s
                        if (a > peakSample) peakSample = a
                        i += 16
                    }
                    val missingToNack = ArrayList<Int>(4)
                    val qSize = synchronized(jitterLock) {
                        val prevHighest = lastSeqEnqueued
                        if (seq >= nextPlaySeq && !jitterBuffer.containsKey(seq)) {
                            if (prevHighest >= 0 && seq < prevHighest) {
                                reorderedCount++
                            }
                            if (seq > lastSeqEnqueued) {
                                lastSeqEnqueued = seq
                            }
                            jitterBuffer[seq] = AudioFrame(seq, captureNs, pcm)
                            // Try instant XOR FEC recovery if parity for this group already arrived
                            val base = FecCodec.groupBase(seq)
                            fecParityMap[base]?.let { parity ->
                                tryRecoverGroup(base, parity)
                            }
                            // If a gap > 1 frame appears (burst loss), request instant CTRL_NACK
                            if (prevHighest >= 0 && seq > prevHighest + 1 && (seq - prevHighest) <= 24) {
                                val nowNs = System.currentTimeMillis()
                                for (m in (prevHighest + 1) until seq) {
                                    if (!jitterBuffer.containsKey(m) && m >= nextPlaySeq) {
                                        val lastReq = nackSentMs[m] ?: 0L
                                        if (nowNs - lastReq > 20L) {
                                            nackSentMs[m] = nowNs
                                            missingToNack.add(m)
                                        }
                                    }
                                }
                            }
                            while (jitterBuffer.size > 240) {
                                jitterBuffer.pollFirstEntry()
                            }
                            // Prune old parity/nack maps
                            if (fecParityMap.size > 64) {
                                val cutoff = lastSeqEnqueued - 64
                                fecParityMap.keys.removeAll { it < cutoff }
                            }
                            if (nackSentMs.size > 128) {
                                val cutoff = lastSeqEnqueued - 64
                                nackSentMs.keys.removeAll { it < cutoff }
                            }
                        }
                        jitterBuffer.size
                    }
                    for (missSeq in missingToNack) {
                        sendNack(missSeq)
                    }
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastStatsMs > 1200) {
                        val lvl = if (peakSample > 200) "AUDIO OK" else "SILENT"
                        emitStatus(
                            "RX $rxOk · fec $fecRecoveredCount · arq $nackSentCount · lost $lostCount\n$lvl · Q $qSize · ${targetDelayMs} ms",
                            running = true
                        )
                        lastStatsMs = nowMs
                        peakSample = 0
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Smooth, sequence-ordered jitter-buffer playout with:
     * - Out-of-order UDP packet reordering
     * - Click-free fade-out packet loss concealment (PLC) on single missing frames
     * - Wide hysteresis before trimming to prevent micro-clicks on hotspot jitter
     * - Crossfaded splice when catching up after a backlog spike
     */
    private fun startAudioPlayLoop() {
        playJob = scope.launch {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var prefilling = true
            var prefillStartMs = System.currentTimeMillis()
            var nextSeq = -1
            var consecutiveMisses = 0
            val silenceFrame = ByteArray(Protocol.PCM_PAYLOAD_BYTES)
            val fadeBuf = ByteArray(Protocol.PCM_PAYLOAD_BYTES)
            var lastPcm = silenceFrame

            while (isActive && isRunning) {
                val targetFrames = (targetDelayMs / 5).coerceAtLeast(6)
                val qSize = synchronized(jitterLock) { jitterBuffer.size }

                if (prefilling) {
                    val waitedMs = System.currentTimeMillis() - prefillStartMs
                    if (qSize < targetFrames && waitedMs < 260L) {
                        Thread.sleep(3)
                        continue
                    }
                    prefilling = false
                    consecutiveMisses = 0
                    synchronized(jitterLock) {
                        nextSeq = jitterBuffer.firstKeyOrNull() ?: -1
                        nextPlaySeq = nextSeq
                    }
                }

                // Wide hysteresis (+16 frames = 80 ms) so normal Wi-Fi jitter never drops audio
                val track = audioTrack ?: continue
                var frame: AudioFrame? = null
                var crossfadeFrom: ByteArray? = null

                synchronized(jitterLock) {
                    if (nextSeq >= 0) {
                        frame = jitterBuffer.remove(nextSeq)
                        // Drop any stale packets behind nextSeq
                        while (jitterBuffer.isNotEmpty() && jitterBuffer.firstKey() < nextSeq) {
                            jitterBuffer.pollFirstEntry()
                        }
                    }
                    if (frame == null && jitterBuffer.isNotEmpty()) {
                        val firstSeq = jitterBuffer.firstKey()
                        if (firstSeq > nextSeq && (consecutiveMisses >= 3 || jitterBuffer.size >= targetFrames)) {
                            // Skip forward to next available packet cleanly
                            val gap = (firstSeq - nextSeq).coerceAtLeast(1)
                            if (nextSeq >= 0) lostCount += gap
                            nextSeq = firstSeq
                            frame = jitterBuffer.pollFirstEntry()?.value
                            crossfadeFrom = lastPcm
                        }
                    }
                    // Gentle catch-up only if backlog significantly exceeds target
                    if (jitterBuffer.size > targetFrames + 16) {
                        val dropped = jitterBuffer.pollFirstEntry()?.value
                        if (dropped != null) {
                            crossfadeFrom = dropped.pcm
                            frame = jitterBuffer.pollFirstEntry()?.value
                            if (frame != null) {
                                nextSeq = frame!!.seq
                            }
                        }
                    }
                    nextPlaySeq = nextSeq
                }

                val outFrame = frame
                if (outFrame != null) {
                    consecutiveMisses = 0
                    nextSeq = outFrame.seq + 1
                    nextPlaySeq = nextSeq
                    val toWrite = if (crossfadeFrom != null &&
                        crossfadeFrom!!.size == outFrame.pcm.size &&
                        outFrame.pcm.size >= 192
                    ) {
                        crossfadeTail(crossfadeFrom!!, outFrame.pcm, fadeBuf)
                        fadeBuf
                    } else {
                        outFrame.pcm
                    }
                    lastPcm = toWrite
                    track.write(toWrite, 0, toWrite.size)
                } else {
                    consecutiveMisses++
                    if (consecutiveMisses in 1..3 && lastPcm.size == fadeBuf.size) {
                        // Smooth exponential decay across 1-3 missing 5 ms frames (virtually inaudible)
                        val decay = when (consecutiveMisses) {
                            1 -> 0.82f
                            2 -> 0.55f
                            else -> 0.28f
                        }
                        attenuateFrame(lastPcm, fadeBuf, decay)
                        track.write(fadeBuf, 0, fadeBuf.size)
                        lastPcm = fadeBuf
                    } else if (consecutiveMisses <= 10) {
                        track.write(silenceFrame, 0, silenceFrame.size)
                    } else {
                        // Stream paused or stalled: return to prefill cleanly
                        prefilling = true
                        prefillStartMs = System.currentTimeMillis()
                        Thread.sleep(4)
                    }
                }
            }
        }
    }

    private fun tryRecoverWithFecLocked(baseSeq: Int, parity: ByteArray) {
        synchronized(jitterLock) {
            fecParityMap[baseSeq] = parity
            tryRecoverGroup(baseSeq, parity)
        }
    }

    /** Caller must hold [jitterLock]. */
    private fun tryRecoverGroup(baseSeq: Int, parity: ByteArray) {
        val present = HashMap<Int, ByteArray>(Protocol.FEC_GROUP_SIZE)
        for (offset in 0 until Protocol.FEC_GROUP_SIZE) {
            val s = baseSeq + offset
            jitterBuffer[s]?.let { present[s] = it.pcm }
        }
        val rec = FecCodec.recoverSingleMissing(baseSeq, parity, present) ?: return
        val (missingSeq, pcm) = rec
        if (missingSeq >= nextPlaySeq && !jitterBuffer.containsKey(missingSeq)) {
            jitterBuffer[missingSeq] = AudioFrame(missingSeq, 0L, pcm)
            fecRecoveredCount++
            fecParityMap.remove(baseSeq)
        }
    }

    private fun sendNack(missingSeq: Int) {
        val addr = senderCtrlAddress ?: return
        val port = senderCtrlPort
        val sock = controlSocket ?: return
        if (port <= 0) return
        val bb = ByteBuffer.allocate(9)
        bb.putInt(Protocol.MAGIC_CTRL)
        bb.put(Protocol.CTRL_NACK)
        bb.putInt(missingSeq)
        val plain = bb.array()
        val wire = sessionCrypto?.encrypt(SessionCrypto.DIR_CTRL_R2S, plain) ?: plain
        try {
            sock.send(DatagramPacket(wire, wire.size, addr, port))
            nackSentCount++
        } catch (_: Exception) {
        }
    }

    private fun TreeMap<Int, AudioFrame>.firstKeyOrNull(): Int? =
        if (isEmpty()) null else firstKey()

    private fun attenuateFrame(src: ByteArray, dst: ByteArray, gain: Float) {
        var i = 0
        while (i + 1 < src.size) {
            val s = ((src[i + 1].toInt() shl 8) or (src[i].toInt() and 0xFF)).toShort().toInt()
            val out = (s * gain).toInt().coerceIn(-32768, 32767)
            dst[i] = (out and 0xFF).toByte()
            dst[i + 1] = ((out ushr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun crossfadeTail(prev: ByteArray, curr: ByteArray, dst: ByteArray) {
        System.arraycopy(curr, 0, dst, 0, curr.size)
        // Crossfade over the first 48 stereo frames (1 ms) for an inaudible splice
        val fadeSamples = (48 * Protocol.CHANNELS).coerceAtMost(curr.size / 2)
        for (idx in 0 until fadeSamples) {
            val off = idx * 2
            val a = ((prev[off + 1].toInt() shl 8) or (prev[off].toInt() and 0xFF)).toShort().toInt()
            val b = ((curr[off + 1].toInt() shl 8) or (curr[off].toInt() and 0xFF)).toShort().toInt()
            val t = idx.toFloat() / fadeSamples.toFloat()
            val mixed = (a * (1f - t) + b * t).toInt().coerceIn(-32768, 32767)
            dst[off] = (mixed and 0xFF).toByte()
            dst[off + 1] = ((mixed ushr 8) and 0xFF).toByte()
        }
    }

    private fun stopReceiver() {
        isRunning = false
        recvJob?.cancel()
        playJob?.cancel()
        ctrlJob?.cancel()
        discJob?.cancel()
        synchronized(jitterLock) {
            jitterBuffer.clear()
            lastSeqEnqueued = -1
            nextPlaySeq = -1
        }
        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        }
        audioTrack?.release()
        audioTrack = null
        audioSocket?.close()
        audioSocket = null
        controlSocket?.close()
        controlSocket = null
        discoverySocket?.close()
        discoverySocket = null
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        emitStatus("Receiver stopped", running = false)
    }

    private fun emitStatus(text: String, running: Boolean) {
        val intent = Intent(SenderService.BROADCAST_STATUS).apply {
            setPackage(packageName)
            putExtra(SenderService.EXTRA_STATUS_TEXT, text)
            putExtra(SenderService.EXTRA_TARGET_DELAY_MS, targetDelayMs)
            putExtra(SenderService.EXTRA_RUNNING, running)
            putExtra(SenderService.EXTRA_ENCRYPTED, sessionCrypto != null)
            currentQrUri?.let { putExtra(SenderService.EXTRA_QR_URI, it) }
            currentLocalIp?.let { putExtra(SenderService.EXTRA_LOCAL_IP, it) }
        }
        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "AudioSync Receiver",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AudioSync Receiver Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopReceiver()
        scope.cancel()
        super.onDestroy()
    }
}
