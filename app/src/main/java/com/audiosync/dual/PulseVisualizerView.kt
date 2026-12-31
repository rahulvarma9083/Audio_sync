package com.audiosync.dual

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * Lightweight 60 fps canvas visualizer for AudioSync:
 * - Soft ambient glow + concentric sync rings
 * - 5 centered waveform bars matching the AudioSync brand mark
 * - Calm breathing idle state; energetic emerald pulse when LIVE
 */
class PulseVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var isLive: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private var phase = 0f
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private var cachedRadius = -1f
    private var cachedCx = 0f
    private var cachedCy = 0f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(cx, cy) * 0.92f
        if (maxR <= 0f) return

        // Update radial ambient glow shader only on size change
        if (cachedRadius != maxR || cachedCx != cx || cachedCy != cy) {
            cachedRadius = maxR
            cachedCx = cx
            cachedCy = cy
            glowPaint.shader = RadialGradient(
                cx, cy, maxR,
                intArrayOf(
                    Color.argb(68, 16, 244, 163),
                    Color.argb(20, 16, 244, 163),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        val speed = if (isLive) 0.085f else 0.025f
        phase += speed
        if (phase > 628.318f) phase = 0f

        // Ambient glow
        glowPaint.alpha = if (isLive) (200 + (55 * sin(phase)).toInt()) else 105
        canvas.drawCircle(cx, cy, maxR, glowPaint)

        // Concentric pulse rings
        val ringCount = if (isLive) 3 else 2
        for (i in 0 until ringCount) {
            val t = ((phase * (if (isLive) 0.35f else 0.18f)) + i / ringCount.toFloat()) % 1f
            val r = maxR * (0.34f + t * 0.62f)
            val alpha = ((1f - t) * (if (isLive) 120f else 48f)).toInt().coerceIn(0, 255)
            ringPaint.color = if (isLive) {
                Color.argb(alpha, 16, 244, 163)
            } else {
                Color.argb(alpha, 148, 163, 184)
            }
            canvas.drawCircle(cx, cy, r, ringPaint)
        }

        // Inner dark disc
        barPaint.color = Color.argb(220, 13, 18, 25)
        canvas.drawCircle(cx, cy, maxR * 0.34f, barPaint)
        ringPaint.color = if (isLive) Color.argb(140, 16, 244, 163) else Color.argb(70, 51, 65, 85)
        ringPaint.strokeWidth = 2.5f
        canvas.drawCircle(cx, cy, maxR * 0.34f, ringPaint)

        // 5 centered waveform bars
        val barCount = 5
        val spacing = maxR * 0.105f
        val barW = maxR * 0.062f
        val baseFractions = floatArrayOf(0.11f, 0.20f, 0.28f, 0.20f, 0.11f)
        val totalW = (barCount - 1) * spacing
        val startX = cx - totalW / 2f

        for (i in 0 until barCount) {
            val wave = if (isLive) {
                0.62f + 0.48f * ((sin(phase * 1.9f + i * 0.95f) + 1f) * 0.5f)
            } else {
                0.78f + 0.22f * ((sin(phase * 1.2f + i * 0.7f) + 1f) * 0.5f)
            }
            val halfH = maxR * baseFractions[i] * wave
            val bx = startX + i * spacing
            barRect.set(bx - barW / 2f, cy - halfH, bx + barW / 2f, cy + halfH)
            barPaint.color = when {
                i == 2 -> Color.rgb(16, 244, 163)
                isLive -> Color.rgb(248, 250, 252)
                else -> Color.rgb(203, 213, 225)
            }
            canvas.drawRoundRect(barRect, barW / 2f, barW / 2f, barPaint)
        }

        if (windowVisibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }
}
