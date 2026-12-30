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
import java.util.concurrent.ConcurrentLinkedQueue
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
    private var multicastLock: WifiManager.MulticastLock? = null

    private var recvJob: Job? = null
    private var playJob: Job? = null
    private var ctrlJob: Job? = null
    private var discJob: Job? = null

    private val frameQueue = ConcurrentLinkedQueue<AudioFrame>()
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
        frameQueue.clear()
        clockSync.reset()

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioSync::Receiver").apply {
            acquire(6 * 60 * 60 * 1000L)
        }
        multicastLock = DiscoveryHelper.acquireMulticastLock(this)

        scope.launch {
            try {
                audioSocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 256 * 1024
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
                ).coerceAtLeast(Protocol.PCM_PAYLOAD_BYTES * 16)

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
                                emitStatus(
                                    "RX: $rxOk pkts | fail: $rxFail (re-scan QR?)\nQueue: ${frameQueue.size} | Delay: $targetDelayMs ms",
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
                    if (payload.size < Protocol.AUDIO_HEADER_BYTES) continue
                    val bb = ByteBuffer.wrap(payload)
                    if (bb.int != Protocol.MAGIC_AUDIO) continue
                    val seq = bb.int
                    val captureNs = bb.long
                    val payloadLen = bb.int
                    if (payloadLen <= 0 || bb.remaining() < payloadLen) continue
                    val pcm = ByteArray(payloadLen)
                    bb.get(pcm)
                    rxOk++
                    // Sample peak amplitude for live diagnostics
                    var i = 0
                    while (i + 1 < payloadLen) {
                        val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
                        val a = if (s < 0) -s else s
                        if (a > peakSample) peakSample = a
                        i += 16
                    }
                    frameQueue.add(AudioFrame(seq, captureNs, pcm))
                    while (frameQueue.size > 200) {
                        frameQueue.poll()
                    }
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastStatsMs > 1200) {
                        val lvl = if (peakSample > 200) "AUDIO OK" else "SILENT"
                        emitStatus(
                            "RX: $rxOk pkts | fail: $rxFail | $lvl\nQueue: ${frameQueue.size} | Delay: $targetDelayMs ms",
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
     * Playout loop with simple jitter-buffer targeting & automatic drift compensation.
     * Drops stale frames if buffer exceeds target delay by > 12 ms, or waits briefly if early.
     */
    private fun startAudioPlayLoop() {
        playJob = scope.launch {
            var lastLogMs = 0L
            var prefilling = true
            var prefillStartMs = System.currentTimeMillis()
            while (isActive && isRunning) {
                val targetFrames = (targetDelayMs / 5).coerceAtLeast(3)
                val qSize = frameQueue.size

                if (prefilling) {
                    val waitedMs = System.currentTimeMillis() - prefillStartMs
                    if (qSize < targetFrames && waitedMs < 600L) {
                        Thread.sleep(5)
                        continue
                    }
                    prefilling = false
                }

                val frame = frameQueue.poll()
                if (frame == null) {
                    prefilling = true
                    prefillStartMs = System.currentTimeMillis()
                    Thread.sleep(2)
                    continue
                }

                if (qSize > targetFrames + 4) {
                    // Drift/backlog too high: drop one frame to smoothly pull latency back
                    frameQueue.poll()
                }

                val track = audioTrack ?: continue
                track.write(frame.pcm, 0, frame.pcm.size)
            }
        }
    }

    private fun stopReceiver() {
        isRunning = false
        recvJob?.cancel()
        playJob?.cancel()
        ctrlJob?.cancel()
        discJob?.cancel()
        frameQueue.clear()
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
