package com.audiosync.dual

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Encodes and parses AudioSync QR pairing URIs:
 *   audiosync://pair?v=1&ip=10.159.145.137&ap=49152&cp=49153&k=<base64url-128bit-key>
 *
 * Pure JVM parsing (no android.net.Uri dependency) so unit tests run cleanly on the host JVM.
 */
data class PairingPayload(
    val ip: String,
    val audioPort: Int = Protocol.AUDIO_PORT,
    val controlPort: Int = Protocol.CONTROL_PORT,
    val keyBase64: String
) {
    fun toUriString(): String {
        return "audiosync://pair?v=1&ip=$ip&ap=$audioPort&cp=$controlPort&k=$keyBase64"
    }

    fun decodeKeyBytes(): ByteArray? = SessionCrypto.decodeKey(keyBase64)

    companion object {
        private const val SCHEME_PREFIX = "audiosync://pair?"
        private val IPV4_REGEX = Regex("""^(\d{1,3}\.){3}\d{1,3}$""")

        fun isValidIpv4(ip: String): Boolean {
            if (!IPV4_REGEX.matches(ip)) return false
            return ip.split(".").all { part ->
                val n = part.toIntOrNull() ?: return false
                n in 0..255
            }
        }

        fun parse(raw: String): PairingPayload? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith(SCHEME_PREFIX)) return null
            val query = trimmed.removePrefix(SCHEME_PREFIX)
            val params = HashMap<String, String>()
            for (pair in query.split("&")) {
                val eq = pair.indexOf('=')
                if (eq <= 0 || eq >= pair.length - 1) continue
                params[pair.substring(0, eq)] = pair.substring(eq + 1)
            }

            val ip = params["ip"] ?: return null
            if (!isValidIpv4(ip)) return null

            val ap = params["ap"]?.toIntOrNull() ?: Protocol.AUDIO_PORT
            val cp = params["cp"]?.toIntOrNull() ?: Protocol.CONTROL_PORT
            if (ap !in 1024..65535 || cp !in 1024..65535) return null

            val key = params["k"] ?: return null
            if (SessionCrypto.decodeKey(key) == null) return null

            return PairingPayload(ip = ip, audioPort = ap, controlPort = cp, keyBase64 = key)
        }

        /** Generates a high-contrast, scannable QR code Bitmap with quiet zone. */
        fun generateQrBitmap(content: String, sizePx: Int = 560): Bitmap {
            val hints = mapOf(
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.MARGIN to 2
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                val rowOffset = y * sizePx
                for (x in 0 until sizePx) {
                    pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
        }
    }
}
