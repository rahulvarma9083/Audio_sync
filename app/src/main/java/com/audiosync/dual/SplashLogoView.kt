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
import android.view.animation.PathInterpolator
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Custom 60 fps animated 5-bar AudioSync logo splash (zero text):
 *  - Center-out spring ignition ripple (bar 2 -> 1/3 -> 0/4)
 *  - Smooth symmetric harmonic wave pulse with soft ambient halo
 *  - Seamless zoom-dissolve transition into the Liquid Glass UI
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
    private val rect = RectF()
    private var cachedR = -1f

    // Normalized heights & opacity hierarchy matching ic_launcher_foreground.xml
    private val targetHeights = floatArrayOf(0.28f, 0.56f, 0.80f, 0.56f, 0.28f)
    private val barAlphas = intArrayOf(115, 200, 255, 200, 115)
    private val startDelays = floatArrayOf(0.18f, 0.09f, 0.0f, 0.09f, 0.18f)

    fun start(onReadyToReveal: () -> Unit, onFinished: () -> Unit) {
        animator?.cancel()
        var revealFired = false
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1250L
            interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            addUpdateListener { va ->
                progress = va.animatedValue as Float
                if (!revealFired && progress >= 0.72f) {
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val size = min(width, height).toFloat()
        if (size <= 0f) return

        val haloR = size * 0.58f
        if (cachedR != haloR) {
            cachedR = haloR
            haloPaint.shader = RadialGradient(
                cx, cy, haloR,
                intArrayOf(
                    Color.argb(62, 255, 255, 255),
                    Color.argb(18, 255, 255, 255),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        // Smooth exit phase (last 28%)
        val exitT = ((progress - 0.72f) / 0.28f).coerceIn(0f, 1f)
        val groupScale = 1f + exitT * 0.22f
        val groupAlpha = (1f - exitT).coerceIn(0f, 1f)

        // Ambient halo breathes in then dissolves cleanly
        val haloIn = (progress / 0.35f).coerceIn(0f, 1f)
        haloPaint.alpha = (haloIn * groupAlpha * 255f).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, haloR * (0.88f + 0.16f * progress), haloPaint)

        canvas.save()
        canvas.scale(groupScale, groupScale, cx, cy)

        val spacing = size * 0.145f
        val barW = size * 0.088f
        val maxHalfH = size * 0.34f
        val startX = cx - spacing * 2f

        for (i in 0 until 5) {
            // Staggered spring ignition from center bar outward
            val localIn = ((progress - startDelays[i]) / 0.32f).coerceIn(0f, 1f)
            val spring = if (localIn <= 0f) 0f else easeOutBack(localIn).coerceAtLeast(0f)

            // Symmetric harmonic pulse during middle beat (0.30..0.78)
            val waveWindow = if (progress in 0.26f..0.82f) {
                sin(((progress - 0.26f) / 0.56f) * PI).toFloat()
            } else {
                0f
            }
            val distFromCenter = kotlin.math.abs(i - 2)
            val harmonic = 1f + waveWindow * 0.28f * sin(progress * 15f - distFromCenter * 0.9f)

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
