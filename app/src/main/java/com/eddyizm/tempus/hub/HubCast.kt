package com.eddyizm.tempus.hub

import android.util.Log
import android.view.Menu
import androidx.core.view.MenuItemCompat
import androidx.fragment.app.FragmentActivity
import androidx.mediarouter.app.MediaRouteActionProvider
import androidx.mediarouter.media.MediaRouter
import com.eddyizm.tempus.R

/**
 * Cast lives in the overflow menu. A route provider only draws itself as a toolbar button, so the
 * hidden route item keeps the provider (Cast + UPnP selector) and this opens the same dialogs the
 * button would have opened.
 */
object HubCast {
    private const val TAG = "HubCast"
    private const val CHOOSER_TAG = "android.support.v7.mediarouter:MediaRouteChooserDialogFragment"
    private const val CONTROLLER_TAG = "android.support.v7.mediarouter:MediaRouteControllerDialogFragment"

    @JvmStatic
    fun moveToOverflow(menu: Menu, castAvailable: Boolean) {
        menu.findItem(R.id.media_route_menu_item)?.isVisible = false
        menu.findItem(R.id.action_hub_cast)?.isVisible = castAvailable
    }

    @JvmStatic
    fun show(activity: FragmentActivity, menu: Menu?): Boolean {
        val item = menu?.findItem(R.id.media_route_menu_item) ?: return false
        val provider = MenuItemCompat.getActionProvider(item) as? MediaRouteActionProvider ?: return false
        return try {
            val selector = provider.routeSelector
            val factory = provider.dialogFactory
            val fm = activity.supportFragmentManager
            if (fm.findFragmentByTag(CHOOSER_TAG) != null || fm.findFragmentByTag(CONTROLLER_TAG) != null) return true
            val route = MediaRouter.getInstance(activity).selectedRoute
            if (route.isDefaultOrBluetooth || !route.matchesSelector(selector)) {
                val f = factory.onCreateChooserDialogFragment()
                f.routeSelector = selector
                f.show(fm, CHOOSER_TAG)
            } else {
                factory.onCreateControllerDialogFragment().show(fm, CONTROLLER_TAG)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "cast dialog", e)
            false
        }
    }
}
