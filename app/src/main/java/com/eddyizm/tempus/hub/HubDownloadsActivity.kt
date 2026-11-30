package com.eddyizm.tempus.hub

import android.content.ComponentName
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.eddyizm.tempus.R
import com.eddyizm.tempus.helper.ThemeHelper
import com.eddyizm.tempus.navigation.setUpEdgeToEdge
import com.eddyizm.tempus.repository.SongRepository
import com.eddyizm.tempus.service.MediaManager
import com.eddyizm.tempus.service.MediaService
import com.google.android.material.appbar.MaterialToolbar
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Song Drop downloads started from the app, newest first. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class HubDownloadsActivity : AppCompatActivity(), HubRowListener {
    private lateinit var adapter: HubCatalogAdapter
    private lateinit var refresh: SwipeRefreshLayout
    private lateinit var empty: TextView
    private var browser: ListenableFuture<MediaBrowser>? = null
    private var pollJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.enableThemeSwitch(this)
        setUpEdgeToEdge()
        super.onCreate(savedInstanceState)
        HubMotion.screenTransitions(this)
        setContentView(R.layout.activity_hub_downloads)
        findViewById<MaterialToolbar>(R.id.hub_downloads_toolbar).setNavigationOnClickListener { finish() }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(android.R.id.content)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        adapter = HubCatalogAdapter(this)
        findViewById<RecyclerView>(R.id.hub_downloads_list).apply {
            layoutManager = LinearLayoutManager(this@HubDownloadsActivity)
            adapter = this@HubDownloadsActivity.adapter
            HubMotion.animateListOnce(this)
        }
        empty = findViewById(R.id.hub_downloads_empty)
        refresh = findViewById(R.id.hub_downloads_refresh)
        refresh.setOnRefreshListener { load() }
    }

    override fun onStart() {
        super.onStart()
        browser = MediaBrowser.Builder(this, SessionToken(this, ComponentName(this, MediaService::class.java))).buildAsync()
        load()
    }

    override fun onStop() {
        pollJob?.cancel()
        browser?.let { MediaBrowser.releaseFuture(it) }
        browser = null
        super.onStop()
    }

    private fun load() {
        if (!HubConfig.isConfigured()) {
            refresh.isRefreshing = false
            empty.setText(R.string.hub_not_configured)
            empty.visibility = View.VISIBLE
            return
        }
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            refresh.isRefreshing = adapter.itemCount == 0
            while (isActive) {
                val active = try {
                    val rows = HubApi.downloads()
                    adapter.submitList(rows.map { HubCatalogAdapter.fromDownload(it) })
                    empty.setText(R.string.hub_downloads_empty)
                    empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                    rows.any { it.isActive }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    empty.text = getString(R.string.hub_unreachable, e.message ?: "")
                    empty.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
                    true
                }
                refresh.isRefreshing = false
                if (!active) break
                delay(4_000)
            }
        }
    }

    override fun onHubRowClick(row: HubRow) {
        val id = row.ndSongId
        if (id == null) {
            if (row.state == "available") Toast.makeText(this, R.string.hub_not_in_navidrome_yet, Toast.LENGTH_SHORT).show()
            return
        }
        HubPlayback.play(this, browser, id, getString(R.string.hub_downloads_title))
    }

    override fun onHubRowAction(row: HubRow) {
        val d = row.download ?: return
        lifecycleScope.launch {
            try {
                HubApi.retryDownload(d.id)
                HubDownloadNotifier.watch(d.id)
                HubDownloadWorker.enqueue(applicationContext)
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(this@HubDownloadsActivity, e.message, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/** Play a Navidrome song by id (used for downloaded songs). */
object HubPlayback {
    @JvmStatic
    fun play(owner: LifecycleOwner, browser: ListenableFuture<MediaBrowser>?, navidromeSongId: String, sourceName: String?) {
        if (browser == null) return
        val live = SongRepository().getSong(navidromeSongId)
        live.observe(owner) { child ->
            if (child != null) {
                live.removeObservers(owner)
                HubPlaySource.next("search", null, sourceName)
                MediaManager.startQueue(browser, child)
            }
        }
    }
}
