package com.eddyizm.tempus.hub

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.eddyizm.tempus.R
import com.eddyizm.tempus.helper.ThemeHelper
import com.eddyizm.tempus.navigation.setUpEdgeToEdge
import com.eddyizm.tempus.service.MediaService
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A whole chart (Tamil Top 50, Top India this week, ...) in rank order, with play / shuffle / download. */
class HubChartActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_ID = "shelf_id"
        private const val EXTRA_TITLE = "shelf_title"

        @JvmStatic
        fun start(context: Context, shelfId: String, title: String?) {
            context.startActivity(Intent(context, HubChartActivity::class.java)
                .putExtra(EXTRA_ID, shelfId).putExtra(EXTRA_TITLE, title))
        }
    }

    private lateinit var shelfId: String
    private var shelf: ChartShelf? = null
    private var browser: ListenableFuture<MediaBrowser>? = null
    private lateinit var rows: HubCatalogAdapter
    private lateinit var refresh: SwipeRefreshLayout
    private var header: View? = null
    private var pollJob: Job? = null

    private val listener = object : HubRowListener {
        override fun onHubRowClick(row: HubRow) = handle(row)
        override fun onHubRowAction(row: HubRow) = handle(row)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.enableThemeSwitch(this)
        setUpEdgeToEdge()
        super.onCreate(savedInstanceState)
        HubMotion.screenTransitions(this)
        setContentView(R.layout.activity_hub_chart)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(android.R.id.content)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        shelfId = intent.getStringExtra(EXTRA_ID) ?: return finish()
        findViewById<MaterialToolbar>(R.id.hub_chart_toolbar).apply {
            title = intent.getStringExtra(EXTRA_TITLE)
            setNavigationOnClickListener { finish() }
        }
        rows = HubCatalogAdapter(listener)
        val headerAdapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = 1
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val v = LayoutInflater.from(parent.context).inflate(R.layout.hub_chart_header, parent, false)
                header = v
                v.findViewById<Chip>(R.id.hub_chart_play).setOnClickListener { play(shuffle = false) }
                v.findViewById<Chip>(R.id.hub_chart_shuffle).setOnClickListener { play(shuffle = true) }
                v.findViewById<Chip>(R.id.hub_chart_download_missing).setOnClickListener { downloadMissing() }
                return object : RecyclerView.ViewHolder(v) {}
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = bindHeader()
        }
        findViewById<RecyclerView>(R.id.hub_chart_list).apply {
            layoutManager = LinearLayoutManager(this@HubChartActivity)
            adapter = ConcatAdapter(headerAdapter, rows)
            HubMotion.animateListOnce(this)
        }
        refresh = findViewById(R.id.hub_chart_refresh)
        refresh.setOnRefreshListener { load() }
        refresh.isRefreshing = true
        load()
    }

    override fun onStart() {
        super.onStart()
        browser = MediaBrowser.Builder(this, SessionToken(this, ComponentName(this, MediaService::class.java))).buildAsync()
    }

    override fun onStop() {
        browser?.let { MediaBrowser.releaseFuture(it) }
        browser = null
        super.onStop()
    }

    private fun load(quiet: Boolean = false) {
        lifecycleScope.launch {
            try {
                show(withContext(Dispatchers.IO) { HubApi.chartBlocking(shelfId) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!quiet) Toast.makeText(this@HubChartActivity, e.message ?: getString(R.string.hub_error), Toast.LENGTH_LONG).show()
            }
            refresh.isRefreshing = false
        }
    }

    private fun show(s: ChartShelf) {
        shelf = s
        bindHeader()
        rows.submitList(s.items.map { toRow(it) })
        if (s.items.any { it.busy }) poll()
    }

    private fun bindHeader() {
        val h = header ?: return
        val s = shelf
        h.findViewById<TextView>(R.id.hub_chart_title).text = s?.title ?: intent.getStringExtra(EXTRA_TITLE)
        h.findViewById<TextView>(R.id.hub_chart_subtitle).text = s?.let {
            if (it.id == "your_top_week") it.subtitle else getString(R.string.hub_chart_subtitle, it.subtitle, it.inLibrary, it.total)
        } ?: ""
        val missing = s?.items?.count { it.state == "new" || it.state == "failed" } ?: 0
        h.findViewById<Chip>(R.id.hub_chart_download_missing).apply {
            visibility = if (missing > 0) View.VISIBLE else View.GONE
            text = getString(R.string.hub_chart_download_missing_n, missing)
        }
    }

    private fun toRow(it: ChartItem): HubRow {
        val title = "${it.rank}. ${it.title}"
        val sub = listOfNotNull(
            it.plays?.let { n -> resources.getQuantityString(R.plurals.hub_plays_n, n, n) },
            it.artist.ifBlank { null }, it.album.ifBlank { null }, it.duration.ifBlank { null },
        ).joinToString(" · ")
        return if (it.playable) {
            HubRow(key = it.key, title = title, subtitle = sub, thumb = it.thumb.ifBlank { null }, state = "library",
                lib = LibSong(id = it.ndSongId!!, title = it.title, artist = it.artist, album = it.album, coverArt = it.coverArt),
                coverArtId = it.coverArt)
        } else {
            HubRow(key = it.key, title = title, subtitle = sub, thumb = it.thumb, state = it.state,
                catalog = CatalogItem(id = it.videoId ?: it.key, title = it.title, artist = it.artist, album = it.album,
                    duration = it.duration, thumb = it.thumb, state = it.state, downloadId = it.downloadId, ndSongId = it.ndSongId))
        }
    }

    private fun itemOf(row: HubRow) = shelf?.items?.firstOrNull { it.key == row.key }

    private fun handle(row: HubRow) {
        val item = itemOf(row) ?: return
        val s = shelf ?: return
        when {
            item.playable -> HubChartActions.play(null, this, browser, s, s.items, item)
            HubDownloadStop.canStop(item.state) -> HubDownloadStop.confirm(this, item.title) {
                lifecycleScope.launch {
                    if (HubDownloadStop.stop(this@HubChartActivity, item.downloadId, item.title)) replace(item.copy(state = "new", downloadId = null))
                }
            }
            item.busy -> Toast.makeText(this, getString(R.string.hub_chart_downloading, item.title), Toast.LENGTH_SHORT).show()
            else -> lifecycleScope.launch {
                val updated = HubChartActions.download(this@HubChartActivity, item) ?: return@launch
                replace(updated)
                poll()
            }
        }
    }

    private fun replace(updated: ChartItem) {
        val s = shelf ?: return
        show(s.copy(items = s.items.map { if (it.key == updated.key) updated.copy(rank = it.rank) else it }))
    }

    private fun play(shuffle: Boolean) {
        val s = shelf ?: return
        HubChartActions.play(null, this, browser, s, s.items, null, shuffle)
    }

    private fun downloadMissing() {
        val s = shelf ?: return
        val todo = s.items.filter { it.state == "new" || it.state == "failed" }
        if (todo.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.hub_chart_download_missing_n, todo.size))
            .setMessage(getString(R.string.hub_chart_download_missing_confirm, todo.size, s.title))
            .setPositiveButton(R.string.hub_download) { _, _ ->
                lifecycleScope.launch {
                    var started = 0
                    for (item in todo) {
                        val updated = HubChartActions.download(this@HubChartActivity, item) ?: break
                        replace(updated)
                        started++
                    }
                    Toast.makeText(this@HubChartActivity, getString(R.string.hub_chart_downloads_started, started), Toast.LENGTH_SHORT).show()
                    poll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun poll() {
        if (pollJob?.isActive == true) return
        pollJob = lifecycleScope.launch {
            repeat(100) {
                delay(5_000)
                val fresh = try {
                    withContext(Dispatchers.IO) { HubApi.chartBlocking(shelfId) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@repeat
                }
                shelf = fresh
                bindHeader()
                rows.submitList(fresh.items.map { toRow(it) })
                if (fresh.items.none { it.busy }) return@launch
            }
        }
    }
}
