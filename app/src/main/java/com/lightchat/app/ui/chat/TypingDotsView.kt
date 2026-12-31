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
import kotlin.math.sin

/**
 * Three-dot typing wave shown inline with the waiting label. Each dot hops,
 * squashes, brightens, sways and emits a fading ripple out of phase with the
 * others. Purely decorative: it animates only while attached and visible, and
 * falls back to a static frame when the system has animations turned off.
 */
class TypingDotsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.lc_accent)
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.lc_accent)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private var phase = 0f
    private var animator: ValueAnimator? = null

    private val onFrame = ValueAnimator.AnimatorUpdateListener { animation ->
        phase = animation.animatedValue as Float
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = height * 0.17f
        val step = width / 3f
        val centerY = height / 2f
        val liftHeight = height * 0.20f
        for (index in 0 until 3) {
            val progress = (phase + index * 0.18f) % 1f
            // A full sine arch: quick launch, hang at the top, soft landing.
            val bounce = sin(PI * progress).toFloat()
            val sway = sin((progress * 2f + index * 0.23f) * 2f * PI).toFloat() * radius * 0.45f
            val x = step * (index + 0.5f) + sway
            val y = centerY - liftHeight * bounce

            // Ripple born just after the dot peaks, expanding and fading away.
            if (progress in 0.30f..0.98f) {
                val ripple = (progress - 0.30f) / 0.68f
                ripplePaint.alpha = ((1f - ripple) * 150f).toInt().coerceIn(0, 255)
                canvas.drawCircle(x, y, radius * (0.95f + 0.55f * ripple), ripplePaint)
            }

            dotPaint.alpha = (70f + 185f * bounce).toInt().coerceIn(0, 255)
            // Squash at the bottom, stretch round at the top.
            val radiusX = radius * (0.70f + 0.48f * bounce)
            val radiusY = radius * (0.60f + 0.62f * bounce)
            canvas.drawOval(x - radiusX, y - radiusY, x + radiusX, y + radiusY, dotPaint)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startIfVisible()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isShown) startIfVisible() else stop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) startIfVisible() else stop()
    }

    private fun startIfVisible() {
        if (!isAttachedToWindow || !isShown || windowVisibility != VISIBLE) {
            stop()
            return
        }
        if (!ValueAnimator.areAnimatorsEnabled()) {
            stop()
            return
        }
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener(onFrame)
            start()
        }
    }

    private fun stop() {
        animator?.cancel()
        animator = null
        phase = 0f
        invalidate()
    }
}
