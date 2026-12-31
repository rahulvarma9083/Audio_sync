package com.audiosync.dual

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * LastWave-inspired Liquid Glass monochrome visualizer:
 * - Soft frosted ambient halo
 * - Minimal glass disc with crisp rim highlight
 * - Dual fluid harmonic sine waves (pure white + subtle echo)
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
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(26, 255, 255, 255)
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(250, 45, 72)
    }
    private val pathMain = Path()
    private val pathEcho = Path()
    private var cachedR = -1f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(cx, cy) * 0.92f
        if (maxR <= 0f) return

        if (cachedR != maxR) {
            cachedR = maxR
            glowPaint.shader = RadialGradient(
                cx, cy, maxR,
                intArrayOf(
                    Color.argb(46, 255, 255, 255),
                    Color.argb(14, 255, 255, 255),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        phase += if (isLive) 0.095f else 0.025f
        if (phase > 628.318f) phase = 0f

        // Soft ambient glass halo
        glowPaint.alpha = if (isLive) (190 + (55 * sin(phase)).toInt()) else 110
        canvas.drawCircle(cx, cy, maxR, glowPaint)

        // Subtle outer frosted ring
        val outerR = maxR * (if (isLive) (0.72f + 0.05f * sin(phase * 1.4f)) else 0.68f)
        rimPaint.color = if (isLive) Color.argb(55, 255, 255, 255) else Color.argb(24, 255, 255, 255)
        canvas.drawCircle(cx, cy, outerR, rimPaint)

        // Liquid glass inner disc
        val discR = maxR * 0.54f
        canvas.drawCircle(cx, cy, discR, discPaint)
        rimPaint.color = if (isLive) Color.argb(95, 255, 255, 255) else Color.argb(45, 255, 255, 255)
        canvas.drawCircle(cx, cy, discR, rimPaint)

        // Fluid sine wave curves inside disc
        val w = discR * 1.24f
        val startX = cx - w / 2f
        val ampMain = discR * (if (isLive) 0.34f else 0.16f)
        val ampEcho = discR * (if (isLive) 0.22f else 0.10f)
        val steps = 40

        pathMain.reset()
        pathEcho.reset()
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = startX + t * w
            val env = sin(t * PI).toFloat() // tapered edges
            val yMain = cy + sin(t * PI * 3.0 + phase).toFloat() * ampMain * env
            val yEcho = cy + sin(t * PI * 3.0 - phase * 0.8 + 1.1).toFloat() * ampEcho * env
            if (i == 0) {
                pathMain.moveTo(x, yMain)
                pathEcho.moveTo(x, yEcho)
            } else {
                pathMain.lineTo(x, yMain)
                pathEcho.lineTo(x, yEcho)
            }
        }

        // Echo wave
        wavePaint.strokeWidth = maxR * 0.025f
        wavePaint.color = Color.argb(if (isLive) 95 else 55, 255, 255, 255)
        canvas.drawPath(pathEcho, wavePaint)

        // Primary crisp white wave
        wavePaint.strokeWidth = maxR * 0.042f
        wavePaint.color = Color.WHITE
        canvas.drawPath(pathMain, wavePaint)

        // Subtle warm crimson dot only when LIVE (matching LastWave/Apple Music live indicator)
        if (isLive) {
            canvas.drawCircle(cx, cy - discR * 0.66f, maxR * 0.032f, dotPaint)
        }

        if (windowVisibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }
}
