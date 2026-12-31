package com.lightchat.app.ui.chat

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Bundle
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import androidx.core.content.ContextCompat
import com.lightchat.app.R
import com.lightchat.app.model.ThinkingLevel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Four-stop reasoning slider: LOW / MEDIUM / HIGH / POWER.
 *
 * The control is a light capsule with a soft, diffuse shadow. The active rail
 * blends through pale blue, bright blue, lilac and warm orange; the thumb is a
 * clean white disc that follows the finger while dragging and springs to the
 * nearest stop on release. Every stop crossing gives a light haptic tick.
 * POWER keeps a restrained shooting-star effect confined to the rail.
 */
class ThinkingLevelSlider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val levels = listOf(
        ThinkingLevel.LOW,
        ThinkingLevel.MEDIUM,
        ThinkingLevel.HIGH,
        ThinkingLevel.POWER,
    )
    private val shortLabels = listOf(
        R.string.chat_thinking_short_low,
        R.string.chat_thinking_short_medium,
        R.string.chat_thinking_short_high,
        R.string.chat_thinking_short_power,
    )
    private val accentColors = intArrayOf(
        ContextCompat.getColor(context, R.color.lc_thinking_low),
        ContextCompat.getColor(context, R.color.lc_thinking_medium),
        ContextCompat.getColor(context, R.color.lc_thinking_high),
        ContextCompat.getColor(context, R.color.lc_thinking_power),
    )
    private val positions = floatArrayOf(0f, 1f / 3f, 2f / 3f, 1f)
    // Left-cap reveal finishes halfway to the next stop, so LOW has no coloured
    // sliver while every stop above it fills the rail all the way to its end.
    private val fillRevealFraction = 0.5f / (levels.size - 1f)
    private val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val horizontalInset = 2f * density
    private val verticalInset = 3f * density
    private val bottomInset = 2f * density
    private val pillHeight = 44f * density
    private val railInset = 5f * density
    private val railHeight = pillHeight - railInset * 2f
    private val railRadius = railHeight / 2f
    private val thumbRadius = railHeight / 2f - 3f * density
    private val labelGap = 7f * density
    private val labelArea = 17f * density
    private val desiredHeight = verticalInset + pillHeight + labelGap + labelArea + bottomInset

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val railPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val starPath = Path()
    private val railPath = Path()
    private val pillRect = RectF()
    private val railRect = RectF()
    private val activeRect = RectF()

    private val capsuleFill = ContextCompat.getColor(context, R.color.lc_thinking_capsule)
    private val railInactive = ContextCompat.getColor(context, R.color.lc_thinking_track)
    private val disabledFill = ContextCompat.getColor(context, R.color.lc_chat_subtle)
    private val textSecondary = ContextCompat.getColor(context, R.color.lc_text_secondary)
    private val starColor = 0xFFFFEEDB.toInt()
    private val white = Color.WHITE
    private val shadowScale = if (night) 0.45f else 1f
    private val starAlphaScale = if (night) 1f else 0.75f

    private var fraction = 0f
    private var dragging = false
    private var fractionAnimation: ValueAnimator? = null
    private var trackShader: LinearGradient? = null
    private var shaderLeft = Float.NaN
    private var shaderRight = Float.NaN

    var level: ThinkingLevel = ThinkingLevel.LOW
        set(value) {
            val normalized = normalize(value)
            if (field == normalized) return
            field = normalized
            if (!dragging) {
                if (width == 0) {
                    fraction = fractionOf(normalized)
                } else {
                    animateFractionTo(fractionOf(normalized), spring = false)
                }
            }
            invalidate()
        }

    /** False paints the whole control grey and ignores touch. */
    var supported: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                isEnabled = value
                invalidate()
            }
        }

    var onLevelChange: ((ThinkingLevel) -> Unit)? = null

    init {
        isFocusable = true
        isClickable = true
        isHapticFeedbackEnabled = true
        contentDescription = context.getString(R.string.chat_thinking_label)
    }

    private fun normalize(value: ThinkingLevel): ThinkingLevel =
        if (value == ThinkingLevel.AUTO) ThinkingLevel.LOW else value

    private fun indexOf(level: ThinkingLevel): Int =
        levels.indexOf(level).takeIf { it >= 0 } ?: 0

    private fun fractionOf(level: ThinkingLevel): Float = indexOf(level) / (levels.size - 1f)

    private fun pillLeft(): Float = paddingLeft + horizontalInset
    private fun pillRight(): Float = width - paddingRight - horizontalInset
    private fun pillTop(): Float = paddingTop + verticalInset

    /** Thumb-centre range; the thumb keeps an even gap from the rounded rail. */
    private fun trackLeft(): Float = pillLeft() + railInset + railRadius
    private fun trackRight(): Float = pillRight() - railInset - railRadius

    private fun xFor(value: Float): Float =
        trackLeft() + (trackRight() - trackLeft()) * value.coerceIn(0f, 1f)

    private fun fractionFromX(x: Float): Float {
        val span = (trackRight() - trackLeft()).coerceAtLeast(1f)
        return ((x - trackLeft()) / span).coerceIn(0f, 1f)
    }

    private fun nearestIndex(value: Float): Int =
        (value * (levels.size - 1)).roundToInt().coerceIn(0, levels.size - 1)

    private fun colorAt(value: Float): Int {
        val clamped = value.coerceIn(0f, 1f) * (accentColors.size - 1)
        val lower = clamped.toInt().coerceIn(0, accentColors.size - 1)
        val upper = (lower + 1).coerceAtMost(accentColors.size - 1)
        val t = clamped - lower
        val a = Color.alpha(accentColors[lower])
        val r = lerp(Color.red(accentColors[lower]), Color.red(accentColors[upper]), t)
        val g = lerp(Color.green(accentColors[lower]), Color.green(accentColors[upper]), t)
        val b = lerp(Color.blue(accentColors[lower]), Color.blue(accentColors[upper]), t)
        return Color.argb(a, r.roundToInt(), g.roundToInt(), b.roundToInt())
    }

    /** A deeper shade of the same hue so the selected label keeps contrast. */
    private fun labelColorAt(value: Float): Int =
        blend(colorAt(value), if (night) white else Color.BLACK, if (night) 0.14f else 0.40f)

    private fun lerp(a: Int, b: Int, t: Float): Float = a + (b - a) * t

    private fun blend(base: Int, target: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        return Color.argb(
            lerp(Color.alpha(base), Color.alpha(target), t).roundToInt(),
            lerp(Color.red(base), Color.red(target), t).roundToInt(),
            lerp(Color.green(base), Color.green(target), t).roundToInt(),
            lerp(Color.blue(base), Color.blue(target), t).roundToInt(),
        )
    }

    private fun blackAlpha(alpha: Float): Int =
        Color.argb((alpha.coerceIn(0f, 1f) * 255f).roundToInt(), 0, 0, 0)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = resolveSize((320f * density).roundToInt() + paddingLeft + paddingRight, widthMeasureSpec)
        val height = resolveSize(desiredHeight.roundToInt() + paddingTop + paddingBottom, heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = pillLeft()
        val right = pillRight().coerceAtLeast(left + 1f)
        val top = pillTop()
        val bottom = top + pillHeight
        val centerY = (top + bottom) / 2f
        val pillRadius = pillHeight / 2f
        val thumbX = xFor(fraction)
        val selectedIndex = indexOf(level)

        // Diffuse shadow: several faint, progressively offset layers, no hard edge.
        if (shadowScale > 0f) {
            shadowPaint.color = blackAlpha(0.045f * shadowScale)
            pillRect.set(left + 3f * density, top + 2f * density, right - 3f * density, bottom + 2f * density)
            canvas.drawRoundRect(pillRect, pillRadius, pillRadius, shadowPaint)
            shadowPaint.color = blackAlpha(0.035f * shadowScale)
            pillRect.set(left + 5f * density, top + 4f * density, right - 5f * density, bottom + 4f * density)
            canvas.drawRoundRect(pillRect, pillRadius, pillRadius, shadowPaint)
            shadowPaint.color = blackAlpha(0.022f * shadowScale)
            pillRect.set(left + 7f * density, top + 7f * density, right - 7f * density, bottom + 7f * density)
            canvas.drawRoundRect(pillRect, pillRadius, pillRadius, shadowPaint)
        }

        // Light capsule, deliberately without a stroke.
        pillPaint.color = if (supported) capsuleFill else disabledFill
        pillRect.set(left, top, right, bottom)
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillPaint)

        // Inner rail.
        val railLeft = left + railInset
        val railRight = right - railInset
        val railTop = top + railInset
        val railBottom = bottom - railInset
        railRect.set(railLeft, railTop, railRight, railBottom)
        railPaint.color = if (supported) railInactive else disabledFill
        canvas.drawRoundRect(railRect, railRadius, railRadius, railPaint)

        if (supported) {
            // LOW is the zero-progress origin: no fill at all. The fill's right
            // edge always follows the thumb centre; its left edge eases out to
            // the rail's own left cap during the first bit of travel, so every
            // higher stop is filled end-to-end instead of leaving a pale cap.
            if (fraction > 0f) {
                val reveal = (fraction / fillRevealFraction).coerceIn(0f, 1f)
                val fillLeft = trackLeft() + (railLeft - trackLeft()) * reveal
                if (thumbX > fillLeft) {
                    val shader = obtainTrackShader(railLeft, railRight, centerY)
                    activePaint.shader = shader
                    activeRect.set(fillLeft, railTop, thumbX, railBottom)
                    canvas.drawRoundRect(activeRect, railRadius, railRadius, activePaint)
                }
            }

            // POWER: a few restrained shooting stars, clipped to the rail.
            if (level == ThinkingLevel.POWER) {
                railPath.reset()
                railPath.addRoundRect(railRect, railRadius, railRadius, Path.Direction.CW)
                canvas.save()
                canvas.clipPath(railPath)
                drawStars(canvas, railLeft, railRight, centerY)
                canvas.restore()
            }
        }

        // Stop dots aligned with the label centres below.
        val dotRadius = 2.5f * density
        for (i in levels.indices) {
            val x = xFor(positions[i])
            dotPaint.color = when {
                !supported -> textSecondary
                i <= selectedIndex -> white
                else -> if (night) white else textSecondary
            }
            dotPaint.alpha = when {
                !supported -> 100
                i <= selectedIndex -> 245
                else -> if (night) 135 else 95
            }
            canvas.drawCircle(x, centerY, dotRadius, dotPaint)
        }

        // Pure white thumb, no coloured ring; a tiny soft contact shadow only.
        if (supported) {
            thumbShadowPaint.color = blackAlpha(if (night) 0.26f else 0.13f)
            canvas.drawCircle(thumbX, centerY + 1.4f * density, thumbRadius, thumbShadowPaint)
        }
        thumbPaint.color = if (supported) white else blend(white, disabledFill, 0.35f)
        canvas.drawCircle(thumbX, centerY, thumbRadius, thumbPaint)

        // Labels share the exact x coordinates of the rail dots.
        labelPaint.textSize = 12f * scaledDensity
        val labelBaseline = bottom + labelGap + 12f * density
        for (i in levels.indices) {
            val isSelected = supported && i == selectedIndex
            labelPaint.isFakeBoldText = isSelected
            labelPaint.color = when {
                !supported -> textSecondary
                isSelected -> labelColorAt(fraction)
                else -> textSecondary
            }
            labelPaint.alpha = if (!supported) 125 else 255
            canvas.drawText(
                context.getString(shortLabels[i]),
                xFor(positions[i]),
                labelBaseline,
                labelPaint,
            )
        }
    }

    private fun obtainTrackShader(left: Float, right: Float, centerY: Float): LinearGradient {
        val existing = trackShader
        if (existing != null && shaderLeft == left && shaderRight == right) return existing
        shaderLeft = left
        shaderRight = right
        return LinearGradient(
            left, centerY, right, centerY, accentColors, positions, Shader.TileMode.CLAMP,
        ).also { trackShader = it }
    }

    /** Shooting stars confined to the slider rail (caller clips to the rail). */
    private fun drawStars(canvas: Canvas, railLeft: Float, railRight: Float, centerY: Float) {
        val now = SystemClock.uptimeMillis()
        val cycle = 2600L
        val base = (now % cycle) / cycle.toFloat()
        val starCount = 4
        val band = railHeight * 0.18f
        val tailLength = 8f * density

        for (i in 0 until starCount) {
            val phase = (base + i / starCount.toFloat()) % 1f
            val x = railLeft + (railRight - railLeft) * phase
            val wobble = sin((phase * 2f + i * 0.7f) * PI).toFloat()
            val y = centerY + wobble * band
            val pulse = 0.5f + 0.5f * sin((phase * 3f + i * 1.1f) * PI).toFloat()
            val radius = (0.8f + 0.7f * pulse) * density
            val fade = 0.35f + 0.65f * sin(phase * PI).toFloat()
            val alpha = ((55f + 65f * pulse) * fade * starAlphaScale).roundToInt().coerceIn(0, 110)

            // Short, dim comet tail behind the star.
            starPaint.color = starColor
            starPaint.style = Paint.Style.STROKE
            starPaint.strokeWidth = 1.1f * density
            starPaint.strokeCap = Paint.Cap.ROUND
            starPaint.alpha = alpha / 2
            canvas.drawLine(x - tailLength, y, x, y, starPaint)

            // Small four-point sparkle.
            starPaint.style = Paint.Style.FILL
            starPaint.alpha = alpha
            starPath.reset()
            starPath.moveTo(x, y - radius * 1.7f)
            starPath.quadTo(x + radius * 0.26f, y - radius * 0.26f, x + radius * 1.7f, y)
            starPath.quadTo(x + radius * 0.26f, y + radius * 0.26f, x, y + radius * 1.7f)
            starPath.quadTo(x - radius * 0.26f, y + radius * 0.26f, x - radius * 1.7f, y)
            starPath.quadTo(x - radius * 0.26f, y - radius * 0.26f, x, y - radius * 1.7f)
            canvas.drawPath(starPath, starPaint)
        }
        if (isAttachedToWindow) postInvalidateOnAnimation()
    }

    private fun animateFractionTo(target: Float, spring: Boolean) {
        fractionAnimation?.cancel()
        val start = fraction
        if (abs(start - target) < 0.0005f) {
            fraction = target
            invalidate()
            return
        }
        fractionAnimation = ValueAnimator.ofFloat(start, target).apply {
            duration = if (spring) 360L else 240L
            interpolator = if (spring) SpringInterpolator() else DecelerateInterpolator(1.6f)
            addUpdateListener {
                fraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun changeLevelByTouch(nextIndex: Int) {
        val next = levels[nextIndex]
        if (next == level) return
        level = next
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onLevelChange?.invoke(next)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!supported || !isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                fractionAnimation?.cancel()
                isPressed = true
                dragging = true
                fraction = fractionFromX(event.x)
                changeLevelByTouch(nearestIndex(fraction))
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                fraction = fractionFromX(event.x)
                changeLevelByTouch(nearestIndex(fraction))
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                isPressed = false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                changeLevelByTouch(nearestIndex(fraction))
                animateFractionTo(fractionOf(level), spring = true)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                animateFractionTo(fractionOf(level), spring = true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        fractionAnimation?.cancel()
        fractionAnimation = null
        super.onDetachedFromWindow()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
            0f,
            (levels.size - 1).toFloat(),
            indexOf(level).toFloat(),
        )
        if (supported) {
            if (indexOf(level) > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            if (indexOf(level) < levels.size - 1) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (!supported) return super.performAccessibilityAction(action, arguments)
        val delta = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> 0
        }
        if (delta == 0) return super.performAccessibilityAction(action, arguments)
        val nextIndex = (indexOf(level) + delta).coerceIn(0, levels.size - 1)
        if (nextIndex != indexOf(level)) {
            level = levels[nextIndex]
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onLevelChange?.invoke(level)
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED)
        }
        return true
    }

    /** Critically-to-slightly-underdamped spring: quick, calm, barely any overshoot. */
    private class SpringInterpolator : Interpolator {
        private val damping = 0.82f
        private val omega = 15f
        private val decayRate = damping * omega
        private val dampedOmega = omega * sqrt(1f - damping * damping)
        private val sinCoefficient = damping / sqrt(1f - damping * damping)

        override fun getInterpolation(t: Float): Float {
            if (t >= 1f) return 1f
            val decay = exp(-decayRate * t)
            val value = 1f - decay * (cos(dampedOmega * t) + sinCoefficient * sin(dampedOmega * t))
            return value.coerceIn(0f, 1.012f)
        }
    }
}
