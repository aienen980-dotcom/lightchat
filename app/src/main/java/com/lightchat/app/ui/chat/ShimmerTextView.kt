package com.lightchat.app.ui.chat

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import com.lightchat.app.R
import kotlin.math.max

/**
 * A TextView that sweeps a warm highlight across its text while shimmering.
 * When shimmering is off, or the system disables animations, it renders as a plain TextView.
 */
class ShimmerTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val baseColor = ContextCompat.getColor(context, R.color.lc_text_secondary)
    private val highlightColor = ContextCompat.getColor(context, R.color.lc_accent)
    private var shimmerEnabled = false
    private var phase = 0f
    private var animator: ValueAnimator? = null
    private var gradient: LinearGradient? = null
    private var gradientBand = 0f
    private var gradientWidth = 0f
    private val gradientMatrix = Matrix()

    fun setShimmerEnabled(enabled: Boolean) {
        if (shimmerEnabled == enabled) {
            syncAnimator()
            return
        }
        shimmerEnabled = enabled
        if (!enabled) {
            stopAnimator()
            phase = 0f
            paint.shader = null
        }
        invalidate()
        syncAnimator()
    }

    private fun syncAnimator() {
        val shouldRun = shimmerEnabled && isAttachedToWindow && isShown &&
            windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled()
        if (shouldRun) {
            if (animator?.isRunning == true) return
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = SHIMMER_DURATION_MS
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { animation ->
                    phase = animation.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            stopAnimator()
            if (phase != 0f) {
                phase = 0f
                invalidate()
            }
        }
    }

    private fun stopAnimator() {
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        val textLayout = layout
        val textWidth = if (textLayout != null && textLayout.lineCount > 0) {
            textLayout.getLineWidth(0)
        } else 0f
        if (shimmerEnabled && animator?.isRunning == true && textWidth > 0f) {
            val band = max(textWidth * 0.55f, 40f * density)
            val x = -band + phase * (textWidth + band)
            val shader = if (gradient == null || gradientBand != band || gradientWidth != textWidth) {
                LinearGradient(
                    0f, 0f, band, 0f,
                    intArrayOf(baseColor, highlightColor, baseColor),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                ).also {
                    gradient = it
                    gradientBand = band
                    gradientWidth = textWidth
                }
            } else {
                gradient!!
            }
            gradientMatrix.setTranslate(x, 0f)
            shader.setLocalMatrix(gradientMatrix)
            paint.shader = shader
        } else {
            paint.shader = null
        }
        super.onDraw(canvas)
        paint.shader = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimator()
    }

    override fun onDetachedFromWindow() {
        stopAnimator()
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
        const val SHIMMER_DURATION_MS = 1700L
    }
}
