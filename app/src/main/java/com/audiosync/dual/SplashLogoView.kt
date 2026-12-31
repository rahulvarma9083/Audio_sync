package com.audiosync.dual

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * Rich, silky 2.4s 60 fps animated 5-bar AudioSync logo splash (zero text):
 *  - Soft blooming ambient halo + concentric acoustic pulse rings
 *  - Center-out spring bar ignition
 *  - Two full symmetric harmonic equalizer waves
 *  - Smooth cinematic zoom-dissolve into the Liquid Glass UI
 */
class SplashLogoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var progress = 0f
    private var animator: ValueAnimator? = null
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
    }
    private val rect = RectF()
    private var cachedR = -1f

    // Matches ic_launcher_foreground.xml proportions and opacity depth hierarchy
    private val targetHeights = floatArrayOf(0.28f, 0.56f, 0.80f, 0.56f, 0.28f)
    private val barAlphas = intArrayOf(115, 200, 255, 200, 115)
    private val startDelays = floatArrayOf(0.18f, 0.11f, 0.04f, 0.11f, 0.18f)

    fun start(onReadyToReveal: () -> Unit, onFinished: () -> Unit) {
        animator?.cancel()
        var revealFired = false
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2400L
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                progress = va.animatedValue as Float
                if (!revealFired && progress >= 0.82f) {
                    revealFired = true
                    onReadyToReveal()
                }
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!revealFired) onReadyToReveal()
                    onFinished()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun easeOutBack(x: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        val t = (x - 1f)
        return 1f + c3 * t * t * t + c1 * t * t
    }

    private fun easeInOutCubic(x: Float): Float =
        if (x < 0.5f) 4f * x * x * x else 1f - (-2f * x + 2f) * (-2f * x + 2f) * (-2f * x + 2f) / 2f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val size = min(width, height).toFloat()
        if (size <= 0f) return

        val haloR = size * 0.62f
        if (cachedR != haloR) {
            cachedR = haloR
            haloPaint.shader = RadialGradient(
                cx, cy, haloR,
                intArrayOf(
                    Color.argb(66, 255, 255, 255),
                    Color.argb(20, 255, 255, 255),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        // Smooth exit dissolve (last 18% of timeline)
        val exitRaw = ((progress - 0.82f) / 0.18f).coerceIn(0f, 1f)
        val exitT = easeInOutCubic(exitRaw)
        val groupScale = 1f + exitT * 0.24f
        val groupAlpha = (1f - exitT).coerceIn(0f, 1f)

        // Blooming ambient halo
        val haloIn = (progress / 0.25f).coerceIn(0f, 1f)
        val haloPulse = 0.90f + 0.12f * sin(progress * PI * 3.0).toFloat()
        haloPaint.alpha = (haloIn * groupAlpha * 255f).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, haloR * haloPulse, haloPaint)

        // Expanding concentric acoustic pulse rings (2 staggered waves)
        for (rIdx in 0..1) {
            val rStart = if (rIdx == 0) 0.14f else 0.42f
            val rT = ((progress - rStart) / 0.48f)
            if (rT in 0f..1f) {
                val radius = size * (0.20f + rT * 0.48f)
                val rAlpha = ((1f - rT) * 70f * groupAlpha).toInt().coerceIn(0, 255)
                ringPaint.color = Color.argb(rAlpha, 255, 255, 255)
                canvas.drawCircle(cx, cy, radius, ringPaint)
            }
        }

        canvas.save()
        canvas.scale(groupScale, groupScale, cx, cy)

        val spacing = size * 0.132f
        val barW = size * 0.080f
        val maxHalfH = size * 0.30f
        val startX = cx - spacing * 2f

        for (i in 0 until 5) {
            // Staggered spring ignition from center bar outward
            val localIn = ((progress - startDelays[i]) / 0.22f).coerceIn(0f, 1f)
            val spring = if (localIn <= 0f) 0f else easeOutBack(localIn).coerceAtLeast(0f)

            // Two full smooth harmonic wave cycles across middle beat (0.24..0.82)
            val waveWindow = if (progress in 0.22f..0.84f) {
                sin(((progress - 0.22f) / 0.62f) * PI).toFloat()
            } else {
                0f
            }
            val dist = abs(i - 2)
            val harmonic = 1f + waveWindow * 0.36f * sin(progress * 22f - dist * 0.95f)

            val halfH = (maxHalfH * targetHeights[i] * spring * harmonic).coerceAtLeast(barW * 0.5f)
            val bx = startX + i * spacing
            rect.set(bx - barW / 2f, cy - halfH, bx + barW / 2f, cy + halfH)

            val alpha = (barAlphas[i] * localIn.coerceIn(0f, 1f) * groupAlpha).toInt().coerceIn(0, 255)
            barPaint.color = Color.argb(alpha, 255, 255, 255)
            canvas.drawRoundRect(rect, barW / 2f, barW / 2f, barPaint)
        }

        canvas.restore()
    }
}
