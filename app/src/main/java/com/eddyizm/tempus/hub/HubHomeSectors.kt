package com.eddyizm.tempus.hub

import android.content.Context
import com.eddyizm.tempus.R
import com.eddyizm.tempus.model.HomeSector

/**
 * Each Home chart row is its own Home section, so it can be moved or hidden in "Reorganize"
 * like Tempus' own sections. Ids are "HUB_CHART_<shelf id from the hub>".
 */
object HubHomeSectors {
    const val PREFIX = "HUB_CHART_"

    private val CHARTS = listOf(
        "tamil_top50" to R.string.hub_chart_tamil_top50,
        "india_weekly" to R.string.hub_chart_india_weekly,
        "international_top50" to R.string.hub_chart_international_top50,
        "trending_today" to R.string.hub_chart_trending_today,
        "your_top_week" to R.string.hub_chart_your_top_week,
        "most_searched_tamil" to R.string.hub_chart_most_searched_tamil,
        "tamil_today" to R.string.hub_chart_tamil_today,
    )

    @JvmStatic
    fun sectorId(shelfId: String) = PREFIX + shelfId

    @JvmStatic
    fun isChart(sectorId: String?) = sectorId?.startsWith(PREFIX) == true

    @JvmStatic
    fun shelfId(sectorId: String) = sectorId.removePrefix(PREFIX)

    private fun sectors(ctx: Context) = CHARTS.mapIndexed { i, (id, title) ->
        HomeSector(sectorId(id), ctx.getString(title), true, i)
    }

    /** Default Home layout: chart rows first, then Tempus' sections. */
    @JvmStatic
    fun prependDefaults(ctx: Context, list: MutableList<HomeSector>) {
        list.addAll(0, sectors(ctx))
    }

    /**
     * Adds chart rows a saved layout doesn't know yet (at the top, in chart order).
     * Returns true when the list changed and should be saved.
     */
    @JvmStatic
    fun addMissing(ctx: Context, list: MutableList<HomeSector>?): Boolean {
        if (list == null) return false
        val have = list.map { it.id }.toSet()
        val missing = sectors(ctx).filter { it.id !in have }
        if (missing.isEmpty()) return false
        list.addAll(0, missing)
        return true
    }
}
