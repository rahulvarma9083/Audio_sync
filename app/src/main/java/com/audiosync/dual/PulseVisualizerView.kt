package com.audiosync.dual

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * Midnight Violet / Fuchsia / Cyan animated sync orb visualizer.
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
        strokeWidth = 3f
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val accentBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
        val maxR = min(cx, cy) * 0.94f
        if (maxR <= 0f) return

        if (cachedRadius != maxR || cachedCx != cx || cachedCy != cy) {
            cachedRadius = maxR
            cachedCx = cx
            cachedCy = cy
            glowPaint.shader = RadialGradient(
                cx, cy, maxR,
                intArrayOf(
                    Color.argb(115, 139, 92, 246),
                    Color.argb(46, 236, 72, 153),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            accentBarPaint.shader = LinearGradient(
                cx, cy - maxR * 0.3f, cx, cy + maxR * 0.3f,
                intArrayOf(Color.rgb(56, 189, 248), Color.rgb(167, 139, 250), Color.rgb(236, 72, 153)),
                null,
                Shader.TileMode.CLAMP
            )
        }

        val speed = if (isLive) 0.088f else 0.028f
        phase += speed
        if (phase > 628.318f) phase = 0f

        glowPaint.alpha = if (isLive) (210 + (45 * sin(phase)).toInt()) else 145
        canvas.drawCircle(cx, cy, maxR, glowPaint)

        val ringCount = if (isLive) 3 else 2
        for (i in 0 until ringCount) {
            val t = ((phase * (if (isLive) 0.34f else 0.18f)) + i / ringCount.toFloat()) % 1f
            val r = maxR * (0.36f + t * 0.60f)
            val alpha = ((1f - t) * (if (isLive) 140f else 62f)).toInt().coerceIn(0, 255)
            ringPaint.color = when {
                !isLive -> Color.argb(alpha, 139, 92, 246)
                i % 2 == 0 -> Color.argb(alpha, 236, 72, 153)
                else -> Color.argb(alpha, 56, 189, 248)
            }
            canvas.drawCircle(cx, cy, r, ringPaint)
        }

        // Inner velvet disc
        barPaint.color = Color.argb(235, 19, 15, 34)
        canvas.drawCircle(cx, cy, maxR * 0.36f, barPaint)
        ringPaint.color = if (isLive) Color.argb(180, 236, 72, 153) else Color.argb(110, 139, 92, 246)
        ringPaint.strokeWidth = 3f
        canvas.drawCircle(cx, cy, maxR * 0.36f, ringPaint)

        // 5 vibrant waveform bars
        val barCount = 5
        val spacing = maxR * 0.11f
        val barW = maxR * 0.065f
        val baseFractions = floatArrayOf(0.11f, 0.21f, 0.30f, 0.21f, 0.11f)
        val totalW = (barCount - 1) * spacing
        val startX = cx - totalW / 2f

        for (i in 0 until barCount) {
            val wave = if (isLive) {
                0.56f + 0.56f * ((sin(phase * 1.95f + i * 0.92f) + 1f) * 0.5f)
            } else {
                0.76f + 0.24f * ((sin(phase * 1.25f + i * 0.72f) + 1f) * 0.5f)
            }
            val halfH = maxR * baseFractions[i] * wave
            val bx = startX + i * spacing
            barRect.set(bx - barW / 2f, cy - halfH, bx + barW / 2f, cy + halfH)
            if (i == 2) {
                canvas.drawRoundRect(barRect, barW / 2f, barW / 2f, accentBarPaint)
            } else {
                barPaint.color = if (isLive) Color.WHITE else Color.rgb(220, 215, 245)
                canvas.drawRoundRect(barRect, barW / 2f, barW / 2f, barPaint)
            }
        }

        if (windowVisibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }
}
