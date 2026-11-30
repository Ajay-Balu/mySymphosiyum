package com.eddyizm.tempus.hub

import android.app.Activity
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.animation.AnimationUtils
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.view.animation.PathInterpolatorCompat
import androidx.recyclerview.widget.RecyclerView
import com.eddyizm.tempus.R

/** Small, quick animations used around the app. */
object HubMotion {
    /** Material "emphasized decelerate" curve. */
    @JvmField
    val EMPHASIZED = PathInterpolatorCompat.create(0.05f, 0.7f, 0.1f, 1f)

    /** Buttons shrink a little while pressed and spring back on release. Clicks work as before. */
    @JvmStatic
    fun pressable(vararg views: View?) {
        for (v in views) {
            v ?: continue
            v.setOnTouchListener { view, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.86f).scaleY(0.86f)
                        .setDuration(90).setInterpolator(DecelerateInterpolator()).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f)
                        .setDuration(320).setInterpolator(OvershootInterpolator(3f)).start()
                }
                false
            }
        }
    }

    /** Fade a view in while it rises a few dp. */
    @JvmStatic
    fun fadeIn(v: View?) {
        v ?: return
        v.alpha = 0f
        v.translationY = 10 * v.resources.displayMetrics.density
        v.animate().alpha(1f).translationY(0f).setDuration(280).setInterpolator(EMPHASIZED).start()
    }

    /** Rows slide in one after another the first time the list gets items. */
    @JvmStatic
    fun animateListOnce(rv: RecyclerView) {
        rv.layoutAnimation = AnimationUtils.loadLayoutAnimation(rv.context, R.anim.hub_list_layout)
        val adapter = rv.adapter ?: return
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                if (positionStart == 0 && adapter.itemCount == itemCount) {
                    rv.scheduleLayoutAnimation()
                    adapter.unregisterAdapterDataObserver(this)
                }
            }
        })
    }

    /**
     * Every page opened inside the main screen (album, artist, playlist, settings, ...) eases in:
     * a quick fade and a small rise. Dialog destinations (bottom sheets) are left alone.
     */
    @JvmStatic
    fun pageTransitions(nav: androidx.navigation.NavController, host: View?) {
        host ?: return
        var first = true
        nav.addOnDestinationChangedListener { _, destination, _ ->
            if (first) { first = false; return@addOnDestinationChangedListener }
            if (destination is androidx.navigation.fragment.DialogFragmentNavigator.Destination) return@addOnDestinationChangedListener
            host.animate().cancel()
            host.alpha = 0.4f
            host.translationY = 14 * host.resources.displayMetrics.density
            host.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(EMPHASIZED).start()
        }
    }

    /** Screens slide in from the right and slide back out when closed. Call right after super.onCreate. */
    @JvmStatic
    @Suppress("DEPRECATION")
    fun screenTransitions(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 34) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, R.anim.hub_screen_enter, R.anim.hub_screen_hold)
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, R.anim.hub_screen_return, R.anim.hub_screen_exit)
        } else {
            activity.overridePendingTransition(R.anim.hub_screen_enter, R.anim.hub_screen_hold)
        }
    }
}
