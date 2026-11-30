package com.eddyizm.tempus.hub

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout
import kotlin.math.abs

/**
 * Root of the now playing controller. A clear upward swipe anywhere on it calls [onSwipeUp]
 * (opens the queue). Horizontal moves, taps and the seek bar are left alone, and the check runs
 * before children see the move, so it also works when the swipe starts on a button or the cover.
 */
class SwipeUpLinearLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    var onSwipeUp: Runnable? = null
    /** Returns false while swiping should do nothing (lyrics full screen). */
    var swipeAllowed: (() -> Boolean)? = null

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var fired = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                fired = false
                tracking = onSwipeUp != null && (swipeAllowed?.invoke() ?: true)
            }
            MotionEvent.ACTION_MOVE -> if (tracking && !fired) {
                val dy = ev.y - downY
                val dx = ev.x - downX
                if (dy < -slop * 4 && abs(dy) > abs(dx) * 1.5f) {
                    fired = true
                    tracking = false
                    onSwipeUp?.run()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> tracking = false
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (fired) return true
        return super.onTouchEvent(ev)
    }
}
