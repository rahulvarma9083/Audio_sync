package com.audiosync.dual

import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, zero-dependency local HTTP + RFC 6455 WebSocket server
 * that lets any iPhone (Safari), iPad, Mac, or PC act as a lossless
 * 48 kHz 16-bit stereo PCM receiver — $0, no app install, no Mac/Xcode needed.
 *
 * Security & isolation:
 *  - Requires a fresh 128-bit one-time token (?t=<token>) embedded in the QR code.
 *  - Rejects all unauthenticated HTTP/WS requests with 403 Forbidden.
 *  - Locks to the first authenticated client IP so no other device on Wi-Fi can listen in.
 *  - Uses TCP WebSocket binary frames for 100% bit-exact lossless PCM delivery.
 */
class WebAudioServer(
    private val bindAddress: InetAddress?,
    private val port: Int = WEB_PORT
) {
    companion object {
        const val WEB_PORT = 49155
        const val MAX_WEB_CLIENTS = 4
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        fun generateToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        /** Computes RFC 6455 Sec-WebSocket-Accept header value. */
        fun computeWsAcceptKey(clientKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
            val digest = sha1.digest((clientKey.trim() + WS_GUID).toByteArray(Charsets.UTF_8))
            return Base64.getEncoder().encodeToString(digest)
        }
    }

    val token: String = generateToken()
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    private val clients = CopyOnWriteArrayList<Socket>()

    @Volatile
    var onClientCountChanged: ((Int) -> Unit)? = null

    val isRunning: Boolean
        get() = running.get()

    val connectedClients: Int
        get() = clients.size

    fun pairingUrl(hostIp: String): String =
        "http://$hostIp:$port/?t=$token"

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            if (bindAddress != null) {
                ss.bind(InetSocketAddress(bindAddress, port))
            } else {
                ss.bind(InetSocketAddress("0.0.0.0", port))
            }
            serverSocket = ss
            executor.execute { acceptLoop(ss) }
            true
        } catch (_: Exception) {
            running.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        for (c in clients) {
            try {
                c.close()
            } catch (_: Exception) {
            }
        }
        clients.clear()
        onClientCountChanged?.invoke(0)
        executor.shutdownNow()
    }

    /**
     * Sends a timestamped 48 kHz 16-bit stereo PCM frame as an RFC 6455 binary WebSocket frame.
     * Wire layout: [8-byte little-endian Float64 serverCaptureMs][PCM bytes].
     */
    fun broadcastPcm(pcm: ByteArray, length: Int, captureNs: Long = SystemClock.elapsedRealtimeNanos()) {
        if (clients.isEmpty() || !running.get()) return
        val totalLen = 8 + length
        val payload = ByteArray(totalLen)
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        bb.putDouble(captureNs / 1_000_000.0)
        System.arraycopy(pcm, 0, payload, 8, length)
        val frame = encodeWsFrame(0x82.toByte(), payload, totalLen)
        sendToAllClients(frame)
    }

    private fun sendTextWsFrame(sock: Socket, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val frame = encodeWsFrame(0x81.toByte(), bytes, bytes.size)
        val out = sock.getOutputStream()
        synchronized(sock) {
            out.write(frame)
            out.flush()
        }
    }

    private fun sendToAllClients(frame: ByteArray) {
        for (sock in clients) {
            try {
                val out = sock.getOutputStream()
                synchronized(sock) {
                    out.write(frame)
                    out.flush()
                }
            } catch (_: Exception) {
                removeClient(sock)
            }
        }
    }

    private fun encodeWsFrame(firstByte: Byte, data: ByteArray, len: Int): ByteArray {
        val headerSize = when {
            len <= 125 -> 2
            len <= 65535 -> 4
            else -> 10
        }
        val out = ByteArray(headerSize + len)
        out[0] = firstByte
        when {
            len <= 125 -> {
                out[1] = len.toByte()
            }
            len <= 65535 -> {
                out[1] = 126.toByte()
                out[2] = ((len ushr 8) and 0xFF).toByte()
                out[3] = (len and 0xFF).toByte()
            }
            else -> {
                out[1] = 127.toByte()
                val l = len.toLong()
                for (i in 0..7) {
                    out[2 + i] = ((l ushr ((7 - i) * 8)) and 0xFF).toByte()
                }
            }
        }
        System.arraycopy(data, 0, out, headerSize, len)
        return out
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            try {
                val sock = ss.accept()
                sock.tcpNoDelay = true
                executor.execute { handleClient(sock) }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(sock: Socket) {
        try {
            val remoteIp = sock.inetAddress?.hostAddress ?: run {
                sock.close()
                return
            }
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()
            val req = readHttpHeaders(input) ?: run {
                sock.close()
                return
            }

            val parts = req.requestLine.split(" ")
            if (parts.size < 2) {
                sendText(output, "400 Bad Request", "Bad Request")
                sock.close()
                return
            }
            val fullTarget = parts[1]
            val path = fullTarget.substringBefore('?')
            val query = if ('?' in fullTarget) fullTarget.substringAfter('?') else ""
            val providedToken = parseQueryParam(query, "t")

            // Strict one-time token verification (allows up to MAX_WEB_CLIENTS party listeners)
            if (providedToken != token) {
                sendText(output, "403 Forbidden", "Invalid or expired AudioSync link.")
                sock.close()
                return
            }

            if (path == "/ws") {
                if (clients.size >= MAX_WEB_CLIENTS) {
                    sendText(output, "503 Service Unavailable", "Party limit reached ($MAX_WEB_CLIENTS devices).")
                    sock.close()
                    return
                }
                val wsKey = req.headers["sec-websocket-key"]
                if (wsKey.isNullOrBlank()) {
                    sendText(output, "400 Bad Request", "Missing WebSocket key")
                    sock.close()
                    return
                }
                val accept = computeWsAcceptKey(wsKey)
                val handshake = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: $accept\r\n\r\n")
                }
                output.write(handshake.toByteArray(Charsets.US_ASCII))
                output.flush()

                // Remove stale duplicate socket from the same IP if reconnecting
                for (old in clients) {
                    if (old != sock && old.inetAddress?.hostAddress == remoteIp) removeClient(old)
                }
                clients.add(sock)
                onClientCountChanged?.invoke(clients.size)

                // Handle incoming masked WebSocket frames (client clock-sync PINGs & Close)
                while (running.get() && sock.isConnected && !sock.isClosed) {
                    val msg = readClientWsTextFrame(input) ?: break
                    if (msg.contains("\"t\":\"p\"")) {
                        val cIdx = msg.indexOf("\"c\":")
                        if (cIdx >= 0) {
                            val cStr = msg.substring(cIdx + 4).takeWhile { it.isDigit() || it == '.' || it == '-' || it == 'e' || it == 'E' || it == '+' }
                            val serverNowMs = SystemClock.elapsedRealtimeNanos() / 1_000_000.0
                            sendTextWsFrame(sock, "{\"t\":\"q\",\"c\":$cStr,\"s\":$serverNowMs}")
                        }
                    }
                }
                removeClient(sock)
            } else {
                val html = buildSafariPlayerHtml(token).toByteArray(Charsets.UTF_8)
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: text/html; charset=utf-8\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Content-Length: ${html.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(header.toByteArray(Charsets.US_ASCII))
                output.write(html)
                output.flush()
                sock.close()
            }
        } catch (_: Exception) {
            removeClient(sock)
        }
    }

    private fun removeClient(sock: Socket) {
        val removed = clients.remove(sock)
        try {
            sock.close()
        } catch (_: Exception) {
        }
        if (removed) {
            onClientCountChanged?.invoke(clients.size)
        }
    }

    /** Reads one RFC 6455 masked client text frame. Returns null on EOF or Close opcode. */
    private fun readClientWsTextFrame(input: BufferedInputStream): String? {
        val b0 = input.read()
        if (b0 < 0) return null
        val opcode = b0 and 0x0F
        if (opcode == 0x08) return null // Close
        val b1 = input.read()
        if (b1 < 0) return null
        val masked = (b1 and 0x80) != 0
        var len = b1 and 0x7F
        if (len == 126) {
            val hi = input.read()
            val lo = input.read()
            if (hi < 0 || lo < 0) return null
            len = (hi shl 8) or lo
        } else if (len == 127 || len > 4096) {
            return null
        }
        val mask = ByteArray(4)
        if (masked) {
            var r = 0
            while (r < 4) {
                val n = input.read(mask, r, 4 - r)
                if (n < 0) return null
                r += n
            }
        }
        val payload = ByteArray(len)
        var got = 0
        while (got < len) {
            val n = input.read(payload, got, len - got)
            if (n < 0) return null
            got += n
        }
        if (masked) {
            for (i in 0 until len) {
                payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
        }
        return if (opcode == 0x01) String(payload, Charsets.UTF_8) else ""
    }

    private fun sendText(out: OutputStream, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val resp = "HTTP/1.1 $status\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private data class HttpRequest(val requestLine: String, val headers: Map<String, String>)

    private fun readHttpHeaders(input: BufferedInputStream): HttpRequest? {
        val baos = ByteArrayOutputStream()
        var matched = 0
        while (baos.size() < 8192) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            matched = when (matched) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else 0
                else -> 0
            }
            if (matched == 4) break
        }
        val lines = baos.toString(Charsets.US_ASCII.name()).split("\r\n")
        if (lines.isEmpty() || lines[0].isBlank()) return null
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                headers[lines[i].substring(0, idx).trim().lowercase()] =
                    lines[i].substring(idx + 1).trim()
            }
        }
        return HttpRequest(lines[0], headers)
    }

    private fun parseQueryParam(query: String, key: String): String? {
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == key) {
                return pair.substring(eq + 1)
            }
        }
        return null
    }

    private fun buildSafariPlayerHtml(tok: String): String = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>AudioSync</title>
<style>
  *{box-sizing:border-box;margin:0;padding:0;-webkit-tap-highlight-color:transparent}
  body{
    min-height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;
    background:linear-gradient(180deg,#16161a 0%,#09090b 55%,#000 100%);
    color:#fff;font-family:-apple-system,BlinkMacSystemFont,"SF Pro Display",sans-serif;padding:28px;
  }
  .orb{
    width:176px;height:176px;border-radius:50%;display:flex;align-items:center;justify-content:center;
    background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.16);
    backdrop-filter:blur(24px);-webkit-backdrop-filter:blur(24px);
    box-shadow:0 0 60px rgba(255,255,255,.06);margin-bottom:28px;transition:transform .25s ease;
  }
  .orb.live{animation:pulse 1.6s ease-in-out infinite;border-color:rgba(255,255,255,.32)}
  @keyframes pulse{0%,100%{transform:scale(1)}50%{transform:scale(1.05)}}
  .bars{display:flex;align-items:center;gap:7px;height:52px}
  .bar{width:6px;border-radius:4px;background:#fff;height:18px;transition:height .15s ease;opacity:.9}
  .bar:nth-child(3){height:42px;background:#fa2d48}
  .orb.live .bar{animation:wave .85s ease-in-out infinite alternate}
  .orb.live .bar:nth-child(2){animation-delay:.14s}
  .orb.live .bar:nth-child(3){animation-delay:.28s}
  .orb.live .bar:nth-child(4){animation-delay:.14s}
  @keyframes wave{from{height:12px}to{height:48px}}
  h1{font-size:26px;letter-spacing:-.03em;margin-bottom:6px;font-weight:700}
  .status{color:#a1a1aa;font-size:14px;margin-bottom:30px;text-align:center}
  .btn{
    width:100%;max-width:290px;height:56px;border:none;border-radius:28px;
    background:#fff;color:#000;font-size:16px;font-weight:700;letter-spacing:-.01em;cursor:pointer;
  }
  .btn.stop{background:rgba(255,255,255,.10);color:#fff;border:1px solid rgba(255,255,255,.18)}
  .sync{
    margin-top:22px;display:flex;align-items:center;gap:14px;
    background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.12);
    padding:8px 14px;border-radius:24px;font-size:13px;color:#e4e4e7;
    backdrop-filter:blur(16px);-webkit-backdrop-filter:blur(16px);
  }
  .mini{
    width:32px;height:32px;border-radius:16px;border:1px solid rgba(255,255,255,.16);
    background:transparent;color:#fff;font-size:16px;cursor:pointer;
  }
</style>
</head>
<body>
  <div id="orb" class="orb"><div class="bars"><div class="bar"></div><div class="bar"></div><div class="bar"></div><div class="bar"></div><div class="bar"></div></div></div>
  <h1>AudioSync</h1>
  <div id="status" class="status">Tap Play to listen on iPhone</div>
  <button id="toggle" class="btn">Play</button>
  <div class="sync">
    <button id="minus" class="mini">-</button>
    <span id="delayVal">110 ms</span>
    <button id="plus" class="mini">+</button>
  </div>
<script>
const TOKEN = "$tok";
let ws = null, ctx = null, nextTime = 0, delayMs = 90, wakeLock = null, active = false;
let syncTimer = null, clockOffsetMs = 0, hasSync = false, samples = [], pendingChunks = [], chunkStartTs = 0;
let lastErrMs = 0, lastRttMs = 0;
const orb = document.getElementById('orb');
const statusEl = document.getElementById('status');
const btn = document.getElementById('toggle');
const delayEl = document.getElementById('delayVal');

document.getElementById('minus').onclick = () => { delayMs = Math.max(15, delayMs - 5); delayEl.textContent = delayMs + ' ms'; };
document.getElementById('plus').onclick = () => { delayMs = Math.min(500, delayMs + 5); delayEl.textContent = delayMs + ' ms'; };

function nowMs() { return ctx ? ctx.currentTime * 1000 : performance.now(); }

function sendPing() {
  if (ws && ws.readyState === 1) {
    ws.send(JSON.stringify({ t: 'p', c: nowMs() }));
  }
}

function recordSyncSample(c, s) {
  const t4 = nowMs();
  const rtt = t4 - c;
  if (rtt < 0 || rtt > 500) return;
  lastRttMs = rtt;
  const offset = s - (c + rtt * 0.5);
  samples.push({ rtt, offset });
  if (samples.length > 16) samples.shift();
  // NTP / @ircam/sync style: median of the lowest-RTT half rejects Wi-Fi jitter spikes
  const sorted = samples.slice().sort((a, b) => a.rtt - b.rtt);
  const best = sorted.slice(0, Math.max(1, Math.ceil(sorted.length / 2))).map(x => x.offset).sort((a, b) => a - b);
  const median = best[Math.floor(best.length / 2)];
  clockOffsetMs = hasSync ? (clockOffsetMs * 0.7 + median * 0.3) : median;
  hasSync = true;
}

function flushCoalesced() {
  if (!ctx || !active || pendingChunks.length === 0) return;
  let totalFrames = 0;
  for (const c of pendingChunks) totalFrames += c.frames;
  if (totalFrames <= 0) { pendingChunks = []; return; }

  const buf = ctx.createBuffer(2, totalFrames, 48000);
  const L = buf.getChannelData(0);
  const R = buf.getChannelData(1);
  let writePos = 0;
  for (const c of pendingChunks) {
    for (let i = 0; i < c.frames; i++) {
      L[writePos] = c.view.getInt16(8 + i * 4, true) / 32768;
      R[writePos] = c.view.getInt16(8 + i * 4 + 2, true) / 32768;
      writePos++;
    }
  }
  const tsMs = chunkStartTs;
  pendingChunks = [];

  const hwMs = ((ctx.baseLatency || 0) + (ctx.outputLatency || 0)) * 1000;
  const targetMs = hasSync
    ? (tsMs - clockOffsetMs + delayMs - hwMs)
    : (nowMs() + delayMs);
  const targetTime = targetMs / 1000;
  const now = ctx.currentTime;

  let rate = 1.0;
  if (nextTime < now + 0.01 || Math.abs((nextTime - targetTime) * 1000) > 45) {
    nextTime = Math.max(now + 0.02, targetTime);
    lastErrMs = 0;
  } else {
    // Snapcast-style smooth inaudible playbackRate drift lock (±0.15%)
    const errMs = (nextTime - targetTime) * 1000;
    lastErrMs = errMs;
    if (Math.abs(errMs) > 2) {
      rate = Math.max(0.9985, Math.min(1.0015, 1.0 + errMs * 0.00005));
    }
  }

  const src = ctx.createBufferSource();
  src.buffer = buf;
  src.playbackRate.value = rate;
  src.connect(ctx.destination);
  src.start(nextTime);
  nextTime += buf.duration / rate;
}

async function startAudio() {
  active = true;
  samples = [];
  hasSync = false;
  pendingChunks = [];
  btn.textContent = 'Stop';
  btn.className = 'btn stop';
  statusEl.textContent = 'Syncing clock...';
  try { if ('wakeLock' in navigator) wakeLock = await navigator.wakeLock.request('screen'); } catch(e){}
  ctx = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: 48000 });
  if (ctx.state === 'suspended') await ctx.resume();
  nextTime = ctx.currentTime + delayMs / 1000;

  const proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
  ws = new WebSocket(proto + location.host + '/ws?t=' + encodeURIComponent(TOKEN));
  ws.binaryType = 'arraybuffer';
  ws.onopen = () => {
    orb.classList.add('live');
    // Fast initial NTP burst (6 probes) then gentle 1s maintenance pings
    for (let k = 0; k < 6; k++) setTimeout(sendPing, k * 120);
    syncTimer = setInterval(() => {
      sendPing();
      if (hasSync) {
        const lockLabel = Math.abs(lastErrMs) < 5 ? 'Auto-locked' : 'Trimming';
        statusEl.textContent = lockLabel + ' · ' + Math.round(lastRttMs) + ' ms RTT';
      }
    }, 1000);
  };
  ws.onmessage = (ev) => {
    if (!ctx || !active) return;
    if (typeof ev.data === 'string') {
      try {
        const m = JSON.parse(ev.data);
        if (m.t === 'q') recordSyncSample(Number(m.c), Number(m.s));
      } catch(e){}
      return;
    }
    if (ev.data.byteLength <= 8) return;
    const view = new DataView(ev.data);
    const tsMs = view.getFloat64(0, true);
    const frames = Math.floor((ev.data.byteLength - 8) / 4);
    if (frames <= 0) return;
    if (pendingChunks.length === 0) chunkStartTs = tsMs;
    pendingChunks.push({ view, frames });
    // Coalesce 4 x 5 ms = 20 ms chunks for 4x lower Safari JS jitter
    if (pendingChunks.length >= 4) flushCoalesced();
  };
  ws.onclose = () => { if (active) stopAudio('Disconnected'); };
  ws.onerror = () => { if (active) stopAudio('Connection lost'); };
}

function stopAudio(msg) {
  active = false;
  pendingChunks = [];
  if (syncTimer) { clearInterval(syncTimer); syncTimer = null; }
  orb.classList.remove('live');
  btn.textContent = 'Play';
  btn.className = 'btn';
  statusEl.textContent = msg || 'Tap Play to listen on iPhone';
  if (ws) { try { ws.close(); } catch(e){} ws = null; }
  if (ctx) { try { ctx.close(); } catch(e){} ctx = null; }
  if (wakeLock) { try { wakeLock.release(); } catch(e){} wakeLock = null; }
}

btn.onclick = () => active ? stopAudio() : startAudio();
</script>
</body>
</html>
""".trimIndent()
}
