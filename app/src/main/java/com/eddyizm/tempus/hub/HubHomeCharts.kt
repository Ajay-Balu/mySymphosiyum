package com.eddyizm.tempus.hub

import android.content.Context
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaBrowser
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.eddyizm.tempus.App
import com.eddyizm.tempus.R
import com.eddyizm.tempus.glide.CustomGlideRequest
import com.eddyizm.tempus.service.MediaManager
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared actions for chart songs: play the chart's library songs, or download a song with Song Drop. */
object HubChartActions {

    /** Set when a chart song was downloaded or played elsewhere; Home refreshes its rows on return. */
    @Volatile
    var homeStale = false

    /** Plays every playable song of [items] in chart order, starting at [start]. */
    fun play(owner: Fragment?, activity: androidx.fragment.app.FragmentActivity, browser: ListenableFuture<MediaBrowser>?,
             shelf: ChartShelf, items: List<ChartItem>, start: ChartItem?, shuffle: Boolean = false) {
        val b = browser ?: return
        val playable = items.filter { it.playable }
        if (playable.isEmpty()) {
            Toast.makeText(activity, R.string.hub_chart_nothing_to_play, Toast.LENGTH_SHORT).show()
            return
        }
        val scope = owner?.viewLifecycleOwner?.lifecycleScope ?: activity.lifecycleScope
        scope.launch {
            val ids = playable.map { it.ndSongId!! }
            var children = HubSongs.children(ids)
            if (children.isEmpty()) {
                Toast.makeText(activity, R.string.hub_play_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (shuffle) children = children.shuffled()
            val startIndex = if (start == null || shuffle) 0 else children.indexOfFirst { it.id == start.ndSongId }.coerceAtLeast(0)
            HubPlaySource.next("chart", shelf.id, shelf.title)
            MediaManager.startQueue(b, children, startIndex)
        }
    }

    /** Starts the download; returns the updated item (or null when it failed). */
    suspend fun download(context: Context, item: ChartItem): ChartItem? = try {
        val d = withContext(Dispatchers.IO) { HubApi.chartDownloadBlocking(item) }
        HubDownloadNotifier.watch(d.id)
        HubDownloadWorker.enqueue(context.applicationContext)
        homeStale = true
        item.copy(state = d.status, downloadId = d.id, videoId = d.videoId, ndSongId = d.ndSongId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Toast.makeText(context, e.message ?: context.getString(R.string.hub_error), Toast.LENGTH_LONG).show()
        null
    }

    fun loadCover(iv: ImageView, item: ChartItem) {
        if (item.coverArt != null) {
            CustomGlideRequest.Builder.from(iv.context, item.coverArt, CustomGlideRequest.ResourceType.Song).build().into(iv)
        } else {
            Glide.with(iv).load(item.thumb.ifBlank { null }).placeholder(R.drawable.ic_placeholder_song)
                .error(R.drawable.ic_placeholder_song).centerCrop().into(iv)
        }
    }
}

/** Horizontal cards: cover, rank, title, artist and a play / download / progress badge. */
class ChartCardAdapter(
    private val onClick: (ChartItem) -> Unit,
    private val onLongClick: (ChartItem) -> Unit,
) : RecyclerView.Adapter<ChartCardAdapter.VH>() {

    var items: List<ChartItem> = emptyList()
        private set

    fun submit(list: List<ChartItem>) {
        val old = items
        items = list
        if (old.size == list.size && old.map { it.key } == list.map { it.key }) {
            list.forEachIndexed { i, it -> if (it != old[i]) notifyItemChanged(i) }
        } else {
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
        }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.hub_card_cover)
        val rank: TextView = v.findViewById(R.id.hub_card_rank)
        val title: TextView = v.findViewById(R.id.hub_card_title)
        val artist: TextView = v.findViewById(R.id.hub_card_artist)
        val state: View = v.findViewById(R.id.hub_card_state)
        val icon: ImageView = v.findViewById(R.id.hub_card_state_icon)
        val progress: CircularProgressIndicator = v.findViewById(R.id.hub_card_progress)
    }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_hub_chart_card, parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val it = items[position]
        h.rank.text = it.rank.toString()
        h.title.text = it.title
        h.artist.text = it.plays?.let { n -> h.itemView.resources.getQuantityString(R.plurals.hub_plays_n, n, n) + " · " + it.artist }
            ?: it.artist
        HubChartActions.loadCover(h.cover, it)
        val stoppable = HubDownloadStop.canStop(it.state)
        h.progress.visibility = if (it.busy) View.VISIBLE else View.GONE
        h.icon.visibility = if (it.busy && !stoppable) View.GONE else View.VISIBLE
        val small = if (it.busy && stoppable) 0.6f else 1f
        h.icon.scaleX = small; h.icon.scaleY = small
        h.icon.setImageResource(when {
            stoppable -> R.drawable.ic_close
            it.playable -> R.drawable.ic_play
            it.state == "failed" -> R.drawable.ic_refresh
            it.state == "in_library" -> R.drawable.ic_check_circle
            else -> R.drawable.ic_download
        })
        h.itemView.contentDescription = "${it.rank}. ${it.title}, ${it.artist}"
        h.itemView.setOnClickListener { _ -> onClick(it) }
        h.itemView.setOnLongClickListener { _ -> onLongClick(it); true }
    }
}

/**
 * The chart shelves at the top of Home (Tamil Top 50, Top India this week, ...).
 * Shows the last copy instantly, then refreshes from the hub; hidden when the hub isn't set up.
 */
class HubHomeCharts(
    private val fragment: Fragment,
    private val browser: () -> ListenableFuture<MediaBrowser>?,
    /** Asks Home to lay its sections out again (a row appeared, disappeared or was rebuilt). */
    private val onRowsChanged: Runnable,
) {
    private val ctx = fragment.requireContext()
    private val prefs = App.getContext().getSharedPreferences("hub_home_charts", Context.MODE_PRIVATE)
    private var data: HomeCharts? = null
    private val adapters = HashMap<String, ChartCardAdapter>()
    private val subtitles = HashMap<String, TextView>()
    private val rowViews = LinkedHashMap<String, View>()
    private var showing = false
    private var loadedAt = 0L
    private var pollJob: Job? = null

    init {
        prefs.getString("json", null)?.let { json ->
            runCatching { HubApi.fromJson<HomeCharts>(json, HomeCharts::class.java) }.getOrNull()?.let { render(it, animate = false) }
        }
    }

    /** Called from onResume: refresh when the copy is older than a few minutes. */
    @JvmOverloads
    fun refresh(force: Boolean = false) {
        if (!HubConfig.isConfigured()) {
            setVisible(false); return
        }
        val stale = HubChartActions.homeStale
        if (!force && !stale && System.currentTimeMillis() - loadedAt < 5 * 60_000) return
        HubChartActions.homeStale = false
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) { HubApi.homeBlocking(limit = 20) }
                loadedAt = System.currentTimeMillis()
                prefs.edit().putString("json", HubApi.toJson(fresh)).apply()
                render(fresh, animate = data == null)
                if (fresh.shelves.any { s -> s.items.any { it.busy } }) poll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Hub unreachable: keep showing the last copy (if any).
            }
        }
    }

    private fun setVisible(v: Boolean) {
        if (showing != v) {
            showing = v
            onRowsChanged.run()
        }
    }

    /** The row for a Home section id ("HUB_CHART_tamil_top50"), or null when it has nothing to show. */
    fun viewFor(sectorId: String): View? {
        if (!showing) return null
        return rowViews[HubHomeSectors.shelfId(sectorId)]
    }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    private fun render(home: HomeCharts, animate: Boolean) {
        val sameShape = data?.shelves?.map { it.id } == home.shelves.map { it.id } && rowViews.isNotEmpty()
        data = home
        if (sameShape) {
            home.shelves.forEach {
                adapters[it.id]?.submit(it.items)
                subtitles[it.id]?.text = subtitleOf(it)
            }
            setVisible(home.shelves.isNotEmpty())
            return
        }
        rowViews.values.forEach { (it.parent as? ViewGroup)?.removeView(it) }
        rowViews.clear()
        adapters.clear()
        subtitles.clear()
        for (shelf in home.shelves) rowViews[shelf.id] = shelfView(shelf).also { if (animate) HubMotion.fadeIn(it) }
        showing = home.shelves.isNotEmpty()
        onRowsChanged.run()
    }

    private fun shelfView(shelf: ChartShelf): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(8), dp(4))
            background = with(ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))) {
                getDrawable(0).also { recycle() }
            }
            setOnClickListener { HubChartActivity.start(ctx, shelf.id, shelf.title) }
        }
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(ctx).apply {
            text = shelf.title
            setTextAppearance(R.style.TitleLarge)
        })
        texts.addView(TextView(ctx).apply {
            text = subtitleOf(shelf)
            setTextAppearance(R.style.BodySmall)
            alpha = 0.75f
            subtitles[shelf.id] = this
        })
        header.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_navigate_next)
            contentDescription = ctx.getString(R.string.hub_chart_see_all)
        }, LinearLayout.LayoutParams(dp(32), dp(32)))
        col.addView(header)

        val adapter = ChartCardAdapter(
            onClick = { item -> onCard(shelf.id, item) },
            onLongClick = { _ -> HubChartActivity.start(ctx, shelf.id, shelf.title) },
        )
        adapters[shelf.id] = adapter
        adapter.submit(shelf.items)
        col.addView(RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx, RecyclerView.HORIZONTAL, false)
            this.adapter = adapter
            clipToPadding = false
            setPadding(dp(16), dp(8), dp(4), dp(8))
            isNestedScrollingEnabled = false
            itemAnimator = null
        }, LinearLayout.LayoutParams(-1, -2))
        return col
    }

    private fun subtitleOf(shelf: ChartShelf) = if (shelf.id == "your_top_week") shelf.subtitle
        else ctx.getString(R.string.hub_chart_subtitle, shelf.subtitle, shelf.inLibrary, shelf.total)

    private fun shelfOf(id: String) = data?.shelves?.firstOrNull { it.id == id }

    private fun onCard(shelfId: String, item: ChartItem) {
        val shelf = shelfOf(shelfId) ?: return
        val activity = fragment.activity ?: return
        when {
            item.playable -> HubChartActions.play(fragment, activity, browser(), shelf, shelf.items, item)
            HubDownloadStop.canStop(item.state) -> HubDownloadStop.confirm(activity, item.title) {
                fragment.viewLifecycleOwner.lifecycleScope.launch {
                    if (HubDownloadStop.stop(ctx, item.downloadId, item.title)) replace(item.copy(state = "new", downloadId = null))
                }
            }
            item.busy -> Toast.makeText(ctx, ctx.getString(R.string.hub_chart_downloading, item.title), Toast.LENGTH_SHORT).show()
            else -> fragment.viewLifecycleOwner.lifecycleScope.launch {
                val updated = HubChartActions.download(ctx, item) ?: return@launch
                Toast.makeText(ctx, ctx.getString(R.string.hub_download_started, item.title), Toast.LENGTH_SHORT).show()
                replace(updated)
                poll()
            }
        }
    }

    /** Same song can sit in several charts: update it everywhere. */
    private fun replace(updated: ChartItem) {
        val d = data ?: return
        data = d.copy(shelves = d.shelves.map { s ->
            s.copy(items = s.items.map { if (it.key == updated.key) updated.copy(rank = it.rank) else it })
        })
        data!!.shelves.forEach { adapters[it.id]?.submit(it.items) }
    }

    /** While downloads run, refresh every few seconds so the badges turn into play buttons. */
    private fun poll() {
        if (pollJob?.isActive == true) return
        pollJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            repeat(60) {
                delay(6_000)
                val fresh = try {
                    withContext(Dispatchers.IO) { HubApi.homeBlocking(limit = 20) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@repeat
                }
                loadedAt = System.currentTimeMillis()
                prefs.edit().putString("json", HubApi.toJson(fresh)).apply()
                render(fresh, animate = false)
                if (fresh.shelves.none { s -> s.items.any { it.busy } }) return@launch
            }
        }
    }
}
