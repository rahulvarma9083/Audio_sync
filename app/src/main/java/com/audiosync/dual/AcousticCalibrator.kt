package com.audiosync.dual

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Universal, brand-agnostic acoustic latency calibrator.
 *
 * Plays a short Hann-windowed linear chirp (1.5 kHz -> 4.5 kHz, 25 ms) through an earbud,
 * records via the phone microphone, and finds the exact acoustic arrival time using
 * normalized cross-correlation (matched filter).
 */
object AcousticCalibrator {

    private const val SAMPLE_RATE = Protocol.SAMPLE_RATE
    private const val CHIRP_DURATION_MS = 25
    private const val CHIRP_SAMPLES = (SAMPLE_RATE * CHIRP_DURATION_MS) / 1000 // 1200 samples
    private const val F_START_HZ = 1500.0
    private const val F_END_HZ = 4500.0

    data class MeasurementResult(
        val delayMs: Double,
        val confidence: Double,
        val ok: Boolean,
        val message: String
    )

    data class CalibrationResult(
        val earbudAMs: Double,
        val earbudBMs: Double,
        val diffMs: Double,
        val targetDelayMs: Int,
        val swapRecommended: Boolean,
        val ok: Boolean,
        val summary: String
    )

    /** Cached normalized mono chirp template (float in [-1, 1]). */
    val chirpTemplate: FloatArray by lazy {
        val out = FloatArray(CHIRP_SAMPLES)
        val tTotal = CHIRP_DURATION_MS / 1000.0
        val k = (F_END_HZ - F_START_HZ) / tTotal
        for (i in 0 until CHIRP_SAMPLES) {
            val t = i.toDouble() / SAMPLE_RATE
            val phase = 2.0 * PI * (F_START_HZ * t + 0.5 * k * t * t)
            // Hann window to avoid clicks and tighten correlation peak
            val window = 0.5 * (1.0 - cos(2.0 * PI * i / (CHIRP_SAMPLES - 1)))
            out[i] = (sin(phase) * window).toFloat()
        }
        out
    }

    /** Interleaved stereo 16-bit PCM chirp at loud-but-safe amplitude (0.85). */
    val chirpPcmStereo: ShortArray by lazy {
        val t = chirpTemplate
        val pcm = ShortArray(t.size * 2)
        for (i in t.indices) {
            val v = (t[i] * 0.85f * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }
        pcm
    }

    /** Plays the calibration chirp once through the current media output (e.g., active A2DP earbud). */
    fun playChirpBlocking() {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(chirpPcmStereo.size * 2 * 2)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        try {
            track.play()
            track.write(chirpPcmStereo, 0, chirpPcmStereo.size)
            // Pad silence so AudioTrack drains the whole chirp before stopping
            val silence = ShortArray(SAMPLE_RATE / 10 * 2) // 100 ms
            track.write(silence, 0, silence.size)
            Thread.sleep(60)
        } finally {
            try {
                track.stop()
            } catch (_: Exception) {
            }
            track.release()
        }
    }

    /**
     * Records from the microphone for [recordMs], invokes [onRecordStarted] with the
     * record start timestamp (elapsedRealtimeNanos) as soon as capture is running,
     * and returns the acoustic arrival time relative to that trigger callback.
     */
    @SuppressLint("MissingPermission")
    fun recordAndMeasureChirp(
        recordMs: Int = 900,
        leadInMs: Int = 100,
        onTriggerPlayback: (recordStartNs: Long) -> Long
    ): MeasurementResult {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE / 5)

        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .build()

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return fallbackRecordWithMicSource(recordMs, leadInMs, onTriggerPlayback)
        }

        return doRecordAndCorrelate(recorder, recordMs, leadInMs, onTriggerPlayback)
    }

    @SuppressLint("MissingPermission")
    private fun fallbackRecordWithMicSource(
        recordMs: Int,
        leadInMs: Int,
        onTriggerPlayback: (recordStartNs: Long) -> Long
    ): MeasurementResult {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE / 5)

        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .build()

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return MeasurementResult(0.0, 0.0, false, "Microphone unavailable")
        }

        return doRecordAndCorrelate(recorder, recordMs, leadInMs, onTriggerPlayback)
    }

    private fun doRecordAndCorrelate(
        recorder: AudioRecord,
        recordMs: Int,
        leadInMs: Int,
        onTriggerPlayback: (recordStartNs: Long) -> Long
    ): MeasurementResult {
        val totalSamples = (SAMPLE_RATE * recordMs) / 1000
        val captured = ShortArray(totalSamples)
        var offset = 0
        var playTriggerNs = 0L

        try {
            recorder.startRecording()
            val recordStartNs = SystemClock.elapsedRealtimeNanos()

            // Prime a short lead-in buffer so the mic is definitely streaming
            val leadInSamples = (SAMPLE_RATE * leadInMs) / 1000
            val temp = ShortArray(480)
            while (offset < leadInSamples && offset < totalSamples) {
                val n = recorder.read(temp, 0, minOf(temp.size, leadInSamples - offset))
                if (n > 0) {
                    System.arraycopy(temp, 0, captured, offset, n)
                    offset += n
                } else {
                    break
                }
            }

            // Trigger playback and record the exact trigger timestamp in sender monotonic time
            playTriggerNs = onTriggerPlayback(recordStartNs)

            while (offset < totalSamples) {
                val n = recorder.read(temp, 0, minOf(temp.size, totalSamples - offset))
                if (n > 0) {
                    System.arraycopy(temp, 0, captured, offset, n)
                    offset += n
                } else {
                    break
                }
            }

            val recordEndNs = SystemClock.elapsedRealtimeNanos()
            val actualSpanNs = (recordEndNs - recordStartNs).coerceAtLeast(1L)
            val triggerOffsetRatio = ((playTriggerNs - recordStartNs).toDouble() / actualSpanNs)
                .coerceIn(0.0, 0.9)
            val searchStart = (triggerOffsetRatio * offset).toInt().coerceAtLeast(0)

            return findPeakCorrelation(captured, offset, searchStart, actualSpanNs)
        } finally {
            try {
                recorder.stop()
            } catch (_: Exception) {
            }
            recorder.release()
        }
    }

    /**
     * Normalized cross-correlation (stride = 2 samples for speed -> ~0.04 ms resolution).
     */
    private fun findPeakCorrelation(
        captured: ShortArray,
        length: Int,
        searchStart: Int,
        actualSpanNs: Long
    ): MeasurementResult {
        val tmpl = chirpTemplate
        val tLen = tmpl.size
        if (length - searchStart <= tLen + 100) {
            return MeasurementResult(0.0, 0.0, false, "Recording too short")
        }

        var tmplEnergy = 0.0
        for (i in 0 until tLen) tmplEnergy += tmpl[i] * tmpl[i]
        val tmplNorm = sqrt(tmplEnergy)

        var bestIdx = -1
        var bestScore = 0.0
        var sumScore = 0.0
        var count = 0
        val step = 2
        val maxIdx = length - tLen

        var idx = searchStart
        while (idx < maxIdx) {
            var dot = 0.0
            var sigEnergy = 0.0
            var j = 0
            while (j < tLen) {
                val s = captured[idx + j].toDouble()
                dot += s * tmpl[j]
                sigEnergy += s * s
                j += 2 // downsample 2x inside loop for fast mobile execution
            }
            val score = if (sigEnergy > 1e6) {
                kotlin.math.abs(dot) / (sqrt(sigEnergy) * tmplNorm * 0.7071)
            } else {
                0.0
            }
            if (score > bestScore) {
                bestScore = score
                bestIdx = idx
            }
            sumScore += score
            count++
            idx += step
        }

        val avgScore = if (count > 0) sumScore / count else 0.0
        val confidence = if (avgScore > 1e-6) bestScore / avgScore else 0.0
        val nsPerSample = actualSpanNs.toDouble() / length
        val delayMs = ((bestIdx - searchStart).coerceAtLeast(0)) * nsPerSample / 1_000_000.0

        val ok = bestIdx >= 0 && (confidence >= 5.0 || (confidence >= 3.0 && bestScore >= 0.08))
        val msg = if (ok) {
            "Detected at %.1f ms (SNR %.1fx)".format(delayMs, confidence)
        } else {
            "Weak signal (SNR %.1fx). Hold earbuds closer to mic & raise volume.".format(confidence)
        }
        return MeasurementResult(delayMs, confidence, ok, msg)
    }

    /** Computes final Receiver target delay from both earbud measurements. */
    fun computeCalibration(
        a: MeasurementResult,
        b: MeasurementResult,
        networkRttMs: Double
    ): CalibrationResult {
        if (!a.ok || !b.ok) {
            val detail = buildString {
                if (!a.ok) append("Earbud A: ${a.message}\n")
                if (!b.ok) append("Earbud B: ${b.message}")
            }.trim()
            return CalibrationResult(
                a.delayMs, b.delayMs, 0.0,
                Protocol.DEFAULT_DELAY_MS, false, false,
                "Calibration incomplete:\n$detail"
            )
        }

        val diffMs = a.delayMs - b.delayMs
        val minStableMs = (networkRttMs * 0.75 + 15.0).toInt().coerceAtLeast(Protocol.MIN_DELAY_MS)
        val swapNeeded = diffMs < minStableMs
        val targetMs = if (swapNeeded) {
            minStableMs
        } else {
            diffMs.toInt().coerceIn(minStableMs, Protocol.MAX_DELAY_MS)
        }

        val summary = if (swapNeeded) {
            "A: %.1f ms | B: %.1f ms\nEarbud B is slower than A (diff %.1f ms).\nSwap earbuds between Phone 1 & Phone 2 for exact sync! Using minimum %d ms buffer."
                .format(a.delayMs, b.delayMs, diffMs, targetMs)
        } else {
            "Auto-Synced!\nEarbud A: %.1f ms | Earbud B: %.1f ms\nSet Phone 2 delay to %d ms (RTT %.1f ms)."
                .format(a.delayMs, b.delayMs, targetMs, networkRttMs)
        }

        return CalibrationResult(
            earbudAMs = a.delayMs,
            earbudBMs = b.delayMs,
            diffMs = diffMs,
            targetDelayMs = targetMs,
            swapRecommended = swapNeeded,
            ok = true,
            summary = summary
        )
    }
}
