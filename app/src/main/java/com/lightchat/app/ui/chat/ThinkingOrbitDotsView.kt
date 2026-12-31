package com.lightchat.app.ui.chat

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.lightchat.app.R
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Three accent dots that chase each other around an ellipse while hopping and leaving short
 * fading trails. With animations disabled it draws a calm, static frame.
 */
class ThinkingOrbitDotsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val accent = ContextCompat.getColor(context, R.color.lc_accent)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        style = Paint.Style.FILL
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        style = Paint.Style.FILL
    }
    private var phase = STATIC_PHASE
    private var animator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val orbitX = width * 0.27f
        val orbitY = height * 0.18f
        val dotRadius = height * 0.12f
        val bounce = height * 0.20f
        val twoPi = (2f * PI).toFloat()
        for (i in 0 until 3) {
            val angle = phase * twoPi + i * (twoPi / 3f)
            for (trail in 3 downTo 1) {
                val trailAngle = angle - trail * 0.16f
                trailPaint.alpha = 50 - trail * 12
                canvas.drawCircle(
                    cx + cos(trailAngle) * orbitX,
                    cy + sin(trailAngle) * orbitY - hop(trailAngle, i) * bounce,
                    dotRadius * (1f - trail * 0.14f),
                    trailPaint,
                )
            }
            val radius = dotRadius * (0.86f + 0.20f * (0.5f + 0.5f * sin(angle * 2f + i)))
            canvas.drawCircle(
                cx + cos(angle) * orbitX,
                cy + sin(angle) * orbitY - hop(angle, i) * bounce,
                radius,
                dotPaint,
            )
        }
    }

    private fun hop(angle: Float, index: Int): Float = abs(sin(angle * 1.5f + index * 1.1f))

    private fun syncAnimator() {
        val shouldRun = isAttachedToWindow && isShown &&
            windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled()
        if (shouldRun) {
            if (animator?.isRunning == true) return
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ORBIT_DURATION_MS
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { animation ->
                    phase = animation.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            animator?.cancel()
            animator = null
            if (phase != STATIC_PHASE) {
                phase = STATIC_PHASE
                invalidate()
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimator()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncAnimator()
    }

    private companion object {
        const val ORBIT_DURATION_MS = 1300L
        const val STATIC_PHASE = 0.14f
    }
}
