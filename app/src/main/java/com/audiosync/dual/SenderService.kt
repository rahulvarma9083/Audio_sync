package com.audiosync.dual

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class SenderService : Service() {

    companion object {
        const val ACTION_START = "com.audiosync.dual.sender.START"
        const val ACTION_STOP = "com.audiosync.dual.sender.STOP"
        const val ACTION_SET_DELAY = "com.audiosync.dual.sender.SET_DELAY"
        const val ACTION_CALIBRATE = "com.audiosync.dual.sender.CALIBRATE"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_PEER_IP = "peer_ip"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val EXTRA_SESSION_KEY = "session_key"
        const val EXTRA_WEB_MODE = "web_mode"

        const val BROADCAST_STATUS = "com.audiosync.dual.STATUS"
        const val EXTRA_STATUS_TEXT = "status_text"
        const val EXTRA_RTT_MS = "rtt_ms"
        const val EXTRA_TARGET_DELAY_MS = "target_delay_ms"
        const val EXTRA_RUNNING = "running"
        const val EXTRA_ENCRYPTED = "encrypted"
        const val EXTRA_QR_URI = "qr_uri"
        const val EXTRA_LOCAL_IP = "local_ip"
        const val EXTRA_WEB_URL = "web_url"
        const val EXTRA_WEB_CLIENTS = "web_clients"

        private const val CHANNEL_ID = "audiosync_sender"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var currentWebUrl: String? = null
            private set

        @Volatile
        var currentWebClients: Int = 0
            private set
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var audioSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var peerAddress: InetAddress? = null
    private var webServer: WebAudioServer? = null
    @Volatile
    private var webModeActive: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var captureJob: Job? = null
    private var pingJob: Job? = null
    private var controlRecvJob: Job? = null

    private val clockSync = ClockSyncEstimator()
    private val calibrating = AtomicBoolean(false)
    // Ring buffer of last 128 sent audio plaintext packets (~640 ms) for instant NACK retransmit
    private val sentRing = arrayOfNulls<ByteArray>(128)
    private val sentRingSeq = IntArray(128) { -1 }
    private val sentRingLock = Any()
    @Volatile
    private var nackServedCount: Long = 0L

    @Volatile
    private var sessionCrypto: SessionCrypto? = null

    @Volatile
    private var holdStatusUntilMs: Long = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopSender()
            stopSelf()
        }
    }

    @Volatile
    private var currentDelayMs: Int = Protocol.DEFAULT_DELAY_MS

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val prefs = getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE)
        currentDelayMs = prefs.getInt(Protocol.PREF_SAVED_DELAY_MS, Protocol.DEFAULT_DELAY_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
                @Suppress("DEPRECATION")
                val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                val webMode = intent.getBooleanExtra(EXTRA_WEB_MODE, false)
                val peerIp = intent.getStringExtra(EXTRA_PEER_IP).orEmpty()
                if (!webMode && peerIp.isEmpty()) return START_NOT_STICKY
                val keyB64 = intent.getStringExtra(EXTRA_SESSION_KEY)
                sessionCrypto = keyB64?.let { SessionCrypto.decodeKey(it) }?.let { SessionCrypto(it) }
                val label = if (webMode) "Ready for iPhone" else "Streaming audio to $peerIp"
                startForegroundWithType(label)
                startSender(resultCode, resultData, peerIp, webMode)
            }
            ACTION_SET_DELAY -> {
                val delayMs = intent.getIntExtra(EXTRA_DELAY_MS, currentDelayMs)
                    .coerceIn(Protocol.MIN_DELAY_MS, Protocol.MAX_DELAY_MS)
                currentDelayMs = delayMs
                getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
                    .putInt(Protocol.PREF_SAVED_DELAY_MS, delayMs).apply()
                pushDelayToReceiver(delayMs)
            }
            ACTION_CALIBRATE -> {
                runAutoCalibration()
            }
            ACTION_STOP -> {
                stopSender()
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
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startSender(resultCode: Int, resultData: Intent?, peerIp: String, webMode: Boolean) {
        stopSender()
        if (resultData == null) {
            emitStatus("Missing capture permission", running = false)
            stopSelf()
            return
        }

        isRunning = true
        webModeActive = webMode
        clockSync.reset()

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioSync::Sender").apply {
            acquire(6 * 60 * 60 * 1000L)
        }
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
        wifiLock = wm?.createWifiLock(
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "AudioSync::SenderWifi"
        )?.apply {
            setReferenceCounted(false)
            acquire()
        }

        scope.launch {
            try {
                if (webMode) {
                    val hostAddr = DiscoveryHelper.getLanInterfaces().firstOrNull()?.address
                    val hostIp = hostAddr?.hostAddress ?: "0.0.0.0"
                    val srv = WebAudioServer(hostAddr, WebAudioServer.WEB_PORT)
                    if (!srv.start()) {
                        emitStatus("Could not start iPhone server", running = false)
                        stopSender()
                        stopSelf()
                        return@launch
                    }
                    srv.onClientCountChanged = { count ->
                        currentWebClients = count
                        val msg = if (count > 0) "iPhone connected" else "Waiting for iPhone"
                        emitStatus(msg, running = isRunning)
                    }
                    webServer = srv
                    currentWebUrl = srv.pairingUrl(hostIp)
                    currentWebClients = 0
                } else {
                    val targetAddr = InetAddress.getByName(peerIp)
                    peerAddress = targetAddr
                    val localBind = DiscoveryHelper.findLocalAddressForPeer(targetAddr)
                    audioSocket = (if (localBind != null) {
                        DatagramSocket(InetSocketAddress(localBind, 0))
                    } else {
                        DatagramSocket()
                    }).apply {
                        sendBufferSize = 256 * 1024
                    }
                    controlSocket = if (localBind != null) {
                        DatagramSocket(InetSocketAddress(localBind, 0)).apply { soTimeout = 2000 }
                    } else {
                        DatagramSocket().apply { soTimeout = 2000 }
                    }
                }

                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection = mpm.getMediaProjection(resultCode, resultData)
                val mp = mediaProjection ?: run {
                    emitStatus("Failed to obtain MediaProjection", running = false)
                    stopSelf()
                    return@launch
                }
                mp.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

                val config = AudioPlaybackCaptureConfiguration.Builder(mp)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(Protocol.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    Protocol.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(Protocol.PCM_PAYLOAD_BYTES * 32)

                audioRecord = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setAudioPlaybackCaptureConfig(config)
                    .setBufferSizeInBytes(minBuf)
                    .build()

                val rec = audioRecord ?: return@launch
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    emitStatus("AudioPlaybackCapture init failed", running = false)
                    stopSelf()
                    return@launch
                }

                if (!webMode) {
                    startControlLoops()
                    pushDelayToReceiver(currentDelayMs)
                }

                rec.startRecording()
                emitStatus(
                    if (webMode) "Scan QR with iPhone camera" else "Connected · Play media audio",
                    running = true
                )

                val pcmBuf = ByteArray(Protocol.PCM_PAYLOAD_BYTES)
                val packetBuf = ByteBuffer.allocate(Protocol.AUDIO_PACKET_BYTES)
                // Hybrid transport: 1 XOR parity packet per 4 audio frames (+25% overhead) + NACK ring
                val fecGroup = ArrayList<ByteArray>(Protocol.FEC_GROUP_SIZE)
                var fecBaseSeq = 0
                var seq = 0
                var txPackets = 0L
                var peakSample = 0
                var lastTxStatsMs = System.currentTimeMillis()
                synchronized(sentRingLock) {
                    sentRing.fill(null)
                    sentRingSeq.fill(-1)
                }
                nackServedCount = 0L

                captureJob = launch {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    var filled = 0
                    while (isActive && isRunning) {
                        val read = rec.read(pcmBuf, filled, pcmBuf.size - filled)
                        if (read <= 0) continue
                        if (calibrating.get()) {
                            filled = 0
                            fecGroup.clear()
                            continue
                        }
                        filled += read
                        // Always send full 4-byte-aligned stereo 16-bit frames to prevent L/R swap or static
                        val sendLen = filled - (filled % Protocol.FRAME_BYTES)
                        if (sendLen < Protocol.PCM_PAYLOAD_BYTES) continue

                        var i = 0
                        while (i + 1 < sendLen) {
                            val s = ((pcmBuf[i + 1].toInt() shl 8) or (pcmBuf[i].toInt() and 0xFF)).toShort().toInt()
                            val a = if (s < 0) -s else s
                            if (a > peakSample) peakSample = a
                            i += 16
                        }
                        val frameSeq = seq++
                        val captureNs = SystemClock.elapsedRealtimeNanos()
                        packetBuf.clear()
                        packetBuf.putInt(Protocol.MAGIC_AUDIO)
                        packetBuf.putInt(frameSeq)
                        packetBuf.putLong(captureNs)
                        packetBuf.putInt(sendLen)
                        packetBuf.put(pcmBuf, 0, sendLen)
                        val pcmCopy = pcmBuf.copyOf(sendLen)
                        val leftover = filled - sendLen
                        if (leftover > 0) {
                            System.arraycopy(pcmBuf, sendLen, pcmBuf, 0, leftover)
                        }
                        filled = leftover

                        // Always feed Web Audio Server if iPhone mode is active
                        val srv = webServer
                        if (srv != null && srv.connectedClients > 0) {
                            srv.broadcastPcm(pcmCopy, sendLen)
                        }
                        if (webModeActive) {
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastTxStatsMs > 1200) {
                                val status = when {
                                    srv == null || srv.connectedClients == 0 -> "Scan QR with iPhone camera"
                                    peakSample > 200 -> "Streaming to iPhone"
                                    else -> "iPhone connected · Play audio"
                                }
                                emitStatus(status, running = true)
                                lastTxStatsMs = nowMs
                                peakSample = 0
                            }
                            continue
                        }

                        val target = peerAddress ?: continue
                        val sock = audioSocket ?: continue
                        val plainLen = Protocol.AUDIO_HEADER_BYTES + sendLen
                        val plainCopy = packetBuf.array().copyOf(plainLen)
                        synchronized(sentRingLock) {
                            val slot = frameSeq and 127
                            sentRing[slot] = plainCopy
                            sentRingSeq[slot] = frameSeq
                        }
                        val wireBytes = sessionCrypto?.encrypt(
                            SessionCrypto.DIR_AUDIO_S2R,
                            plainCopy,
                            0,
                            plainLen
                        ) ?: plainCopy
                        var sendErr: String? = null
                        try {
                            sock.send(DatagramPacket(wireBytes, wireBytes.size, target, Protocol.AUDIO_PORT))
                            txPackets++
                            if (fecGroup.isEmpty()) fecBaseSeq = frameSeq
                            fecGroup.add(pcmCopy)
                            if (fecGroup.size == Protocol.FEC_GROUP_SIZE) {
                                val fecPlain = FecCodec.buildParityPacket(fecBaseSeq, fecGroup, Protocol.PCM_PAYLOAD_BYTES)
                                val fecWire = sessionCrypto?.encrypt(
                                    SessionCrypto.DIR_AUDIO_S2R,
                                    fecPlain,
                                    0,
                                    fecPlain.size
                                ) ?: fecPlain
                                sock.send(DatagramPacket(fecWire, fecWire.size, target, Protocol.AUDIO_PORT))
                                fecGroup.clear()
                            }
                        } catch (e: Exception) {
                            sendErr = e.message
                        }

                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastTxStatsMs > 1200 && System.currentTimeMillis() > holdStatusUntilMs) {
                            val status = when {
                                sendErr != null -> "Connection error"
                                peakSample > 200 -> "Streaming · %.0f ms RTT".format(clockSync.rttMs)
                                else -> "Connected · Play media audio"
                            }
                            emitStatus(status, running = true)
                            lastTxStatsMs = nowMs
                            peakSample = 0
                        }
                    }
                }
            } catch (e: Exception) {
                emitStatus("Sender error: ${e.message}", running = false)
                stopSender()
                stopSelf()
            }
        }
    }

    private fun startControlLoops() {
        controlRecvJob = scope.launch {
            val buf = ByteArray(192)
            val pkt = DatagramPacket(buf, buf.size)
            while (isActive && isRunning) {
                val sock = controlSocket ?: break
                try {
                    sock.receive(pkt)
                    val expectedPeer = peerAddress
                    if (expectedPeer != null && pkt.address != expectedPeer) continue
                    val crypto = sessionCrypto
                    val payload = if (crypto != null) {
                        crypto.decrypt(SessionCrypto.DIR_CTRL_R2S, pkt.data, pkt.length) ?: continue
                    } else {
                        continue
                    }
                    val bb = ByteBuffer.wrap(payload)
                    if (bb.remaining() < 5) continue
                    val magic = bb.int
                    if (magic != Protocol.MAGIC_CTRL) continue
                    when (bb.get()) {
                        Protocol.CTRL_PONG -> {
                            if (bb.remaining() >= 24) {
                                val t1 = bb.long
                                val t2 = bb.long
                                val t3 = bb.long
                                val t4 = ClockSyncEstimator.nowNs()
                                clockSync.recordSample(t1, t2, t3, t4)
                            }
                        }
                        Protocol.CTRL_NACK -> {
                            if (bb.remaining() >= 4) {
                                val missingSeq = bb.int
                                val cached = synchronized(sentRingLock) {
                                    val slot = missingSeq and 127
                                    if (sentRingSeq[slot] == missingSeq) sentRing[slot] else null
                                }
                                val target = peerAddress
                                val sock = audioSocket
                                if (cached != null && target != null && sock != null) {
                                    val wire = sessionCrypto?.encrypt(
                                        SessionCrypto.DIR_AUDIO_S2R,
                                        cached,
                                        0,
                                        cached.size
                                    ) ?: cached
                                    try {
                                        sock.send(DatagramPacket(wire, wire.size, target, Protocol.AUDIO_PORT))
                                        nackServedCount++
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        pingJob = scope.launch {
            while (isActive && isRunning) {
                val target = peerAddress
                val sock = controlSocket
                if (target != null && sock != null) {
                    sendControlPacket(sock, target, ClockSyncEstimator.buildPingPacket(target).data)
                }
                delay(500)
            }
        }
    }

    private fun sendControlPacket(socket: DatagramSocket, target: InetAddress, plain: ByteArray) {
        val wire = sessionCrypto?.encrypt(SessionCrypto.DIR_CTRL_S2R, plain) ?: plain
        ClockSyncEstimator.sendUdpSafe(
            socket,
            DatagramPacket(wire, wire.size, target, Protocol.CONTROL_PORT)
        )
    }

    private fun pushDelayToReceiver(delayMs: Int) {
        scope.launch {
            val target = peerAddress ?: return@launch
            val sock = controlSocket ?: return@launch
            sendControlPacket(sock, target, ClockSyncEstimator.buildSetDelayPacket(target, delayMs).data)
            emitStatus("Updated Phone 2 delay to $delayMs ms", running = isRunning)
        }
    }

    private fun runAutoCalibration() {
        if (!calibrating.compareAndSet(false, true)) return
        scope.launch {
            try {
                emitStatus("Calibrating Earbud A (hold both buds near mic)...", running = isRunning)
                // Make sure clock sync has fresh samples
                val target = peerAddress
                val sock = controlSocket
                if (target != null && sock != null) {
                    repeat(6) {
                        sendControlPacket(sock, target, ClockSyncEstimator.buildPingPacket(target).data)
                        delay(80)
                    }
                }

                // Step 1: Measure Earbud A (local on Phone 1)
                val measA = AcousticCalibrator.recordAndMeasureChirp(
                    recordMs = 950,
                    leadInMs = 100
                ) {
                    val triggerNs = ClockSyncEstimator.nowNs()
                    scope.launch { AcousticCalibrator.playChirpBlocking() }
                    triggerNs
                }

                delay(350)

                // Step 2: Measure Earbud B (remote on Phone 2 via synced clock)
                emitStatus("Calibrating Earbud B (remote)...", running = isRunning)
                val measB = if (target != null && sock != null && clockSync.hasSync) {
                    val leadTimeNs = 120_000_000L // schedule chirp 120 ms ahead
                    AcousticCalibrator.recordAndMeasureChirp(
                        recordMs = 1100,
                        leadInMs = 100
                    ) {
                        val triggerSenderNs = ClockSyncEstimator.nowNs() + leadTimeNs
                        val triggerReceiverNs = clockSync.senderToReceiverNs(triggerSenderNs)
                        sendControlPacket(
                            sock,
                            target,
                            ClockSyncEstimator.buildPlayChirpPacket(target, triggerReceiverNs).data
                        )
                        triggerSenderNs
                    }
                } else {
                    AcousticCalibrator.MeasurementResult(
                        0.0, 0.0, false,
                        "No clock sync with Phone 2 yet. Wait 2 seconds and retry."
                    )
                }

                val result = AcousticCalibrator.computeCalibration(measA, measB, clockSync.rttMs)
                if (result.ok) {
                    currentDelayMs = result.targetDelayMs
                    getSharedPreferences(Protocol.PREFS_NAME, MODE_PRIVATE).edit()
                        .putInt(Protocol.PREF_SAVED_DELAY_MS, currentDelayMs).apply()
                    if (target != null && sock != null) {
                        sendControlPacket(
                            sock,
                            target,
                            ClockSyncEstimator.buildSetDelayPacket(target, currentDelayMs).data
                        )
                    }
                }
                holdStatusUntilMs = System.currentTimeMillis() + 12_000L
                emitStatus(result.summary, running = isRunning)
            } catch (e: Exception) {
                emitStatus("Calibration failed: ${e.message}", running = isRunning)
            } finally {
                calibrating.set(false)
            }
        }
    }

    private fun stopSender() {
        isRunning = false
        captureJob?.cancel()
        pingJob?.cancel()
        controlRecvJob?.cancel()
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        audioRecord?.release()
        audioRecord = null
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        mediaProjection?.stop()
        mediaProjection = null
        audioSocket?.close()
        audioSocket = null
        controlSocket?.close()
        controlSocket = null
        webServer?.stop()
        webServer = null
        webModeActive = false
        currentWebUrl = null
        currentWebClients = 0
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        emitStatus("Sender stopped", running = false)
    }

    private fun emitStatus(text: String, running: Boolean) {
        val intent = Intent(BROADCAST_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS_TEXT, text)
            putExtra(EXTRA_RTT_MS, clockSync.rttMs)
            putExtra(EXTRA_TARGET_DELAY_MS, currentDelayMs)
            putExtra(EXTRA_RUNNING, running)
            putExtra(EXTRA_ENCRYPTED, sessionCrypto != null || currentWebUrl != null)
            currentWebUrl?.let { putExtra(EXTRA_WEB_URL, it) }
            putExtra(EXTRA_WEB_CLIENTS, currentWebClients)
        }
        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "AudioSync Sender",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AudioSync Sender Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopSender()
        scope.cancel()
        super.onDestroy()
    }
}
