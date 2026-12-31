package com.lightchat.app.ui

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.AbsSeekBar
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.lightchat.app.R
import com.lightchat.app.ui.chat.ThinkingLevelSlider

/**
 * Gives clickable controls a short press-in / settle-back scale transition.
 *
 * The listener does not consume touch events, so ripple, long-press and click
 * handling stay untouched. Windows are scanned again on layout so views added
 * later (RecyclerView rows, dialog content) receive the same feedback.
 */
object PressFeedback {
    private const val PRESS_DURATION_MS = 90L
    private const val RELEASE_DURATION_MS = 200L
    private const val SMALL_SCALE = 0.94f
    private const val LARGE_SCALE = 0.97f
    private const val LARGE_WIDTH_DP = 260f

    fun install(window: Window) {
        val decor = window.decorView
        if (decor.getTag(R.id.press_feedback_window) == true) return
        decor.setTag(R.id.press_feedback_window, true)
        scan(decor)
        decor.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (decor.isAttachedToWindow) scan(decor)
            }
        })
    }

    private fun scan(view: View) {
        attachIfNeeded(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) scan(view.getChildAt(index))
        }
    }

    private fun attachIfNeeded(view: View) {
        if (view.getTag(R.id.press_feedback_attached) == true) return
        if (!shouldAttach(view)) return
        view.setTag(R.id.press_feedback_attached, true)
        view.setOnTouchListener(object : View.OnTouchListener {
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (v.isEnabled) {
                            val large = v.width > v.resources.displayMetrics.density * LARGE_WIDTH_DP
                            val scale = if (large) LARGE_SCALE else SMALL_SCALE
                            v.animate()
                                .scaleX(scale)
                                .scaleY(scale)
                                .setDuration(PRESS_DURATION_MS)
                                .setInterpolator(DecelerateInterpolator(1.6f))
                                .start()
                        } else {
                            reset(v, false)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> reset(v, true)
                }
                return false
            }
        })
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                v.animate().cancel()
                v.scaleX = 1f
                v.scaleY = 1f
            }
        })
    }

    private fun reset(view: View, animate: Boolean) {
        if (!animate) {
            view.animate().cancel()
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(RELEASE_DURATION_MS)
            .setInterpolator(OvershootInterpolator(1.0f))
            .start()
    }

    private fun shouldAttach(view: View): Boolean {
        if (!view.isClickable) return false
        if (view is EditText || view is AutoCompleteTextView || view is AbsSeekBar) return false
        if (view is ThinkingLevelSlider) return false
        if (view.id == R.id.chat_drawer_panel || view.id == R.id.chat_drawer_overlay) return false
        if (view is ScrollView || view is HorizontalScrollView || view is RecyclerView || view is ListView) return false
        if (view is ViewGroup && view.isScrollContainer) return false
        if (view is TextView && view !is Button && view !is CompoundButton && view.movementMethod != null) return false
        return when (view) {
            is Button, is ImageButton, is CompoundButton, is TextView, is ImageView -> true
            is LinearLayout, is FrameLayout -> true
            else -> false
        }
    }
}
