package com.eddyizm.tempus.hub

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.eddyizm.tempus.R
import com.eddyizm.tempus.glide.CustomGlideRequest
import com.eddyizm.tempus.helper.ThemeHelper
import com.eddyizm.tempus.navigation.setUpEdgeToEdge
import com.eddyizm.tempus.service.MediaService
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.tabs.TabLayout
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Listening history and play counts from Symphony Hub.
 *  - default: tabs Songs / Playlists & albums / Top
 *  - for one song (EXTRA_SONG_ID): its play count and every play
 *  - for one playlist/album (EXTRA_SOURCE_TYPE + EXTRA_SOURCE_ID): its play count and sessions
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class HubHistoryActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_SONG_ID = "song_id"
        private const val EXTRA_SOURCE_TYPE = "source_type"
        private const val EXTRA_SOURCE_ID = "source_id"
        private const val EXTRA_NAME = "name"

        @JvmStatic
        fun start(context: Context) = context.startActivity(Intent(context, HubHistoryActivity::class.java))

        @JvmStatic
        fun startForSong(context: Context, songId: String, title: String?) = context.startActivity(
            Intent(context, HubHistoryActivity::class.java).putExtra(EXTRA_SONG_ID, songId).putExtra(EXTRA_NAME, title))

        @JvmStatic
        fun startForSource(context: Context, sourceType: String, sourceId: String, name: String?) = context.startActivity(
            Intent(context, HubHistoryActivity::class.java).putExtra(EXTRA_SOURCE_TYPE, sourceType)
                .putExtra(EXTRA_SOURCE_ID, sourceId).putExtra(EXTRA_NAME, name))
    }

    data class Row(
        val key: String,
        val title: String,
        val subtitle: String,
        val trailing: String = "",
        val coverArtId: String? = null,
        val songId: String? = null,
        val header: Boolean = false,
    )

    private val adapter = RowAdapter { row -> row.songId?.let { HubPlayback.play(this, browser, it, getString(R.string.hub_history_title)) } }
    private lateinit var refresh: SwipeRefreshLayout
    private lateinit var empty: TextView
    private lateinit var summary: TextView
    private var browser: ListenableFuture<MediaBrowser>? = null
    private var tab = 0
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.enableThemeSwitch(this)
        setUpEdgeToEdge()
        super.onCreate(savedInstanceState)
        HubMotion.screenTransitions(this)
        setContentView(R.layout.activity_hub_history)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(android.R.id.content)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val toolbar = findViewById<MaterialToolbar>(R.id.hub_history_toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        intent.getStringExtra(EXTRA_NAME)?.let { toolbar.subtitle = it }
        findViewById<RecyclerView>(R.id.hub_history_list).apply {
            layoutManager = LinearLayoutManager(this@HubHistoryActivity)
            adapter = this@HubHistoryActivity.adapter
            HubMotion.animateListOnce(this)
        }
        refresh = findViewById(R.id.hub_history_refresh)
        empty = findViewById(R.id.hub_history_empty)
        summary = findViewById(R.id.hub_history_summary)
        refresh.setOnRefreshListener { load() }

        val tabs = findViewById<TabLayout>(R.id.hub_history_tabs)
        if (intent.hasExtra(EXTRA_SONG_ID) || intent.hasExtra(EXTRA_SOURCE_ID)) {
            tabs.visibility = View.GONE
        } else {
            listOf(R.string.hub_history_tab_songs, R.string.hub_history_tab_sessions, R.string.hub_history_tab_top)
                .forEach { tabs.addTab(tabs.newTab().setText(it)) }
            tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(t: TabLayout.Tab) { tab = t.position; load() }
                override fun onTabUnselected(t: TabLayout.Tab) {}
                override fun onTabReselected(t: TabLayout.Tab) {}
            })
        }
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

    private fun load() {
        if (!HubConfig.isConfigured()) {
            empty.setText(R.string.hub_not_configured); empty.visibility = View.VISIBLE; refresh.isRefreshing = false
            return
        }
        job?.cancel()
        refresh.isRefreshing = true
        job = lifecycleScope.launch {
            try {
                val (rows, head) = withContext(Dispatchers.IO) { build() }
                adapter.submit(rows)
                summary.text = head
                summary.visibility = if (head.isNullOrBlank()) View.GONE else View.VISIBLE
                empty.setText(R.string.hub_history_empty)
                empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                empty.text = getString(R.string.hub_unreachable, e.message ?: "")
                empty.visibility = View.VISIBLE
            }
            refresh.isRefreshing = false
        }
    }

    private fun build(): Pair<List<Row>, String?> {
        val songId = intent.getStringExtra(EXTRA_SONG_ID)
        val sourceType = intent.getStringExtra(EXTRA_SOURCE_TYPE)
        val sourceId = intent.getStringExtra(EXTRA_SOURCE_ID)
        return when {
            songId != null -> {
                val st = HubApi.songStatsBlocking(listOf(songId))[songId] ?: SongStats()
                songRows(HubApi.songHistoryBlocking(200, songId = songId)) to songSummary(st)
            }
            sourceType != null && sourceId != null -> {
                val st = HubApi.sourceStatsBlocking(sourceType, listOf(sourceId))[sourceId] ?: SourceStats()
                sessionRows(HubApi.sessionHistoryBlocking(sourceType, sourceId, 200)) to sourceSummary(st)
            }
            tab == 1 -> sessionRows(HubApi.sessionHistoryBlocking(limit = 200).filter { it.sourceType != "queue" }) to null
            tab == 2 -> topRows() to getString(R.string.hub_top_period)
            else -> songRows(HubApi.songHistoryBlocking(200)) to null
        }
    }

    // ------------------------------------------------------------ row builders
    private fun ago(ms: Long?) = if (ms == null || ms == 0L) "—"
    else DateUtils.getRelativeTimeSpanString(ms, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

    private fun mins(ms: Long) = if (ms >= 3_600_000) "%.1f h".format(ms / 3_600_000.0) else "${ms / 60_000} min"

    private fun sourceLabel(type: String?, name: String?) = when (type) {
        "playlist" -> getString(R.string.hub_src_playlist, name ?: "")
        "album" -> getString(R.string.hub_src_album, name ?: "")
        "artist" -> getString(R.string.hub_src_artist, name ?: "")
        "search" -> getString(R.string.hub_src_search)
        "ai" -> getString(R.string.hub_src_ai, name ?: "")
        "radio" -> getString(R.string.hub_src_radio)
        "chart" -> getString(R.string.hub_src_chart, name ?: "")
        else -> getString(R.string.hub_src_queue)
    }

    private fun songRows(plays: List<PlayRow>) = plays.map { p ->
        val state = when {
            p.counted == 1 -> getString(R.string.hub_play_counted)
            p.skipped == 1 -> getString(R.string.hub_play_skipped, p.playedMs / 1000)
            else -> getString(R.string.hub_play_partial, p.playedMs / 1000)
        }
        Row("p${p.id}", p.title ?: p.songId, listOfNotNull(p.artist, sourceLabel(p.sourceType, p.sourceName), state)
            .joinToString(" · "), ago(p.endedAt), p.coverArt, p.songId)
    }

    private fun sessionRows(sessions: List<SessionRow>) = sessions.map { s ->
        val pct = s.completion?.let { " · " + getString(R.string.hub_session_completion, (it * 100).toInt()) } ?: ""
        Row("s${s.id}", sourceLabel(s.sourceType, s.sourceName),
            getString(R.string.hub_session_detail, s.songsPlayed, s.songsSkipped, mins(s.listenedMs)) + pct +
                if (s.counted == 1) " · " + getString(R.string.hub_session_counted) else "",
            ago(s.endedAt))
    }

    private fun topRows(): List<Row> {
        val rows = mutableListOf<Row>()
        val songs = HubApi.topBlocking("songs", 90, 25)
        if (songs.isNotEmpty()) rows += Row("h1", getString(R.string.hub_top_songs), "", header = true)
        rows += songs.mapIndexed { i, t ->
            Row("ts${t.id}", "${i + 1}. ${t.title ?: t.id}", t.artist.orEmpty(), resources.getQuantityString(R.plurals.hub_plays_n, t.plays, t.plays),
                t.coverArt, t.id)
        }
        for ((kind, label) in listOf("playlists" to R.string.hub_top_playlists, "albums" to R.string.hub_top_albums,
                                      "artists" to R.string.hub_top_artists)) {
            val top = HubApi.topBlocking(kind, 90, 10)
            if (top.isNotEmpty()) rows += Row("h$kind", getString(label), "", header = true)
            rows += top.mapIndexed { i, t ->
                Row("t$kind${t.id}", "${i + 1}. ${t.name ?: t.id}", mins(t.listenedMs), resources.getQuantityString(R.plurals.hub_plays_n, t.plays, t.plays))
            }
        }
        return rows
    }

    private fun songSummary(st: SongStats) = getString(R.string.hub_song_summary, st.plays, st.skips, mins(st.listenedMs), ago(st.lastPlayed))

    private fun sourceSummary(st: SourceStats) = getString(R.string.hub_source_summary, st.plays, st.sessions, mins(st.listenedMs), ago(st.lastPlayed))

    // ------------------------------------------------------------ adapter
    class RowAdapter(private val onClick: (Row) -> Unit) : RecyclerView.Adapter<RowAdapter.VH>() {
        private var rows: List<Row> = emptyList()

        fun submit(newRows: List<Row>) {
            rows = newRows
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val header: TextView = v.findViewById(R.id.hub_hist_header)
            val cover: ImageView = v.findViewById(R.id.hub_hist_cover)
            val texts: View = v.findViewById(R.id.hub_hist_texts)
            val title: TextView = v.findViewById(R.id.hub_hist_title)
            val subtitle: TextView = v.findViewById(R.id.hub_hist_subtitle)
            val trailing: TextView = v.findViewById(R.id.hub_hist_trailing)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_hub_history, parent, false))

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val r = rows[position]
            h.header.visibility = if (r.header) View.VISIBLE else View.GONE
            h.texts.visibility = if (r.header) View.GONE else View.VISIBLE
            h.trailing.visibility = if (r.header) View.GONE else View.VISIBLE
            h.header.text = r.title
            h.title.text = r.title
            h.subtitle.text = r.subtitle
            h.subtitle.visibility = if (r.subtitle.isBlank()) View.GONE else View.VISIBLE
            h.trailing.text = r.trailing
            if (!r.header && r.coverArtId != null) {
                h.cover.visibility = View.VISIBLE
                CustomGlideRequest.Builder.from(h.itemView.context, r.coverArtId, CustomGlideRequest.ResourceType.Song)
                    .build().into(h.cover)
            } else {
                h.cover.visibility = if (r.header) View.GONE else View.INVISIBLE
            }
            h.itemView.isClickable = r.songId != null
            h.itemView.setOnClickListener { if (r.songId != null) onClick(r) }
        }
    }
}
