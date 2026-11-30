package com.eddyizm.tempus.hub

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.eddyizm.tempus.R
import com.eddyizm.tempus.helper.ThemeHelper
import com.eddyizm.tempus.navigation.setUpEdgeToEdge
import com.eddyizm.tempus.service.MediaManager
import com.eddyizm.tempus.service.MediaService
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Shows AI suggestions (similar songs, prompt-to-playlist, add similar to a playlist) and song
 * recognition results: songs already in Navidrome (play / queue / save as playlist) and songs
 * that can be downloaded with Song Drop.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class HubResultsActivity : AppCompatActivity() {

    companion object {
        const val MODE_SIMILAR_SONG = "similar_song"
        const val MODE_SIMILAR_PLAYLIST = "similar_playlist"
        const val MODE_SIMILAR_ALBUM = "similar_album"
        const val MODE_PROMPT = "prompt"
        const val MODE_RECOGNIZED = "recognized"
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_ID = "id"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_PROMPT = "prompt"

        private const val EXTRA_RESULT = "recognize_result"
        private const val EXTRA_AUTOPLAY = "autoplay"

        /** Opens a recognition result from a notification (the result travels in the intent). */
        @JvmStatic
        fun recognizedIntent(context: Context, rec: RecognizeResult, autoplay: Boolean): Intent =
            Intent(context, HubResultsActivity::class.java)
                .putExtra(EXTRA_MODE, MODE_RECOGNIZED)
                .putExtra(EXTRA_NAME, rec.match?.title)
                .putExtra(EXTRA_RESULT, com.google.gson.Gson().toJson(rec))
                .putExtra(EXTRA_AUTOPLAY, autoplay)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** Recognition result handed over from [HubRecognizeActivity]. */
        @Volatile
        var pendingRecognition: RecognizeResult? = null

        @JvmStatic
        @JvmOverloads
        fun start(context: Context, mode: String, id: String?, name: String?, prompt: String? = null) {
            context.startActivity(Intent(context, HubResultsActivity::class.java)
                .putExtra(EXTRA_MODE, mode).putExtra(EXTRA_ID, id).putExtra(EXTRA_NAME, name).putExtra(EXTRA_PROMPT, prompt))
        }
    }

    private lateinit var mode: String
    private var targetId: String? = null
    private var targetName: String? = null
    private var prompt: String? = null

    private lateinit var libAdapter: HubCatalogAdapter
    private lateinit var catAdapter: HubCatalogAdapter
    private var browser: ListenableFuture<MediaBrowser>? = null
    private var result: AiResult? = null
    private var catRows: List<HubRow> = emptyList()
    private var pollJob: Job? = null
    private var autoplayPending = false

    private val listener = object : HubRowListener {
        override fun onHubRowClick(row: HubRow) = handle(row)
        override fun onHubRowAction(row: HubRow) = handle(row)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.enableThemeSwitch(this)
        setUpEdgeToEdge()
        super.onCreate(savedInstanceState)
        HubMotion.screenTransitions(this)
        setContentView(R.layout.activity_hub_results)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(android.R.id.content)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_PROMPT
        targetId = intent.getStringExtra(EXTRA_ID)
        targetName = intent.getStringExtra(EXTRA_NAME)
        prompt = intent.getStringExtra(EXTRA_PROMPT)

        findViewById<MaterialToolbar>(R.id.hub_results_toolbar).apply {
            title = getString(when (mode) {
                MODE_SIMILAR_PLAYLIST -> R.string.hub_ai_add_similar_title
                MODE_PROMPT -> R.string.hub_ai_playlist_title
                MODE_RECOGNIZED -> R.string.hub_recognize_title
                else -> R.string.hub_ai_similar_title
            })
            setNavigationOnClickListener { finish() }
        }
        libAdapter = HubCatalogAdapter(listener)
        catAdapter = HubCatalogAdapter(listener)
        findViewById<RecyclerView>(R.id.hub_results_lib_list).apply {
            layoutManager = LinearLayoutManager(this@HubResultsActivity); adapter = libAdapter
            HubMotion.animateListOnce(this)
        }
        findViewById<RecyclerView>(R.id.hub_results_cat_list).apply {
            layoutManager = LinearLayoutManager(this@HubResultsActivity); adapter = catAdapter
            HubMotion.animateListOnce(this)
        }
        findViewById<MaterialButton>(R.id.hub_results_retry).setOnClickListener { load() }
        findViewById<Chip>(R.id.hub_results_play_all).setOnClickListener { playLibrary(0, queueOnly = false) }
        findViewById<Chip>(R.id.hub_results_queue_all).setOnClickListener { playLibrary(0, queueOnly = true) }
        findViewById<Chip>(R.id.hub_results_save).setOnClickListener { save() }
        load()
    }

    override fun onStart() {
        super.onStart()
        browser = MediaBrowser.Builder(this, SessionToken(this, ComponentName(this, MediaService::class.java))).buildAsync()
        if (autoplayPending) {
            autoplayPending = false
            playLibrary(0, queueOnly = false)
        }
    }

    override fun onStop() {
        browser?.let { MediaBrowser.releaseFuture(it) }
        browser = null
        super.onStop()
    }

    // ------------------------------------------------------------ loading
    private fun showLoading(message: String, error: Boolean = false) {
        findViewById<View>(R.id.hub_results_scroll).visibility = View.GONE
        findViewById<View>(R.id.hub_results_loading).visibility = View.VISIBLE
        findViewById<View>(R.id.hub_results_spinner).visibility = if (error) View.GONE else View.VISIBLE
        findViewById<View>(R.id.hub_results_retry).visibility = if (error && mode != MODE_RECOGNIZED) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.hub_results_message).text = message
    }

    private fun load() {
        if (mode == MODE_RECOGNIZED) {
            val rec = intent.getStringExtra(EXTRA_RESULT)
                ?.let { runCatching { com.google.gson.Gson().fromJson(it, RecognizeResult::class.java) }.getOrNull() }
                ?: pendingRecognition ?: return finish()
            autoplayPending = intent.getBooleanExtra(EXTRA_AUTOPLAY, false) && rec.library.isNotEmpty()
            show(AiResult(library = rec.library, catalog = rec.catalog, source = rec.engine), rec)
            return
        }
        showLoading(getString(if (mode == MODE_PROMPT) R.string.hub_ai_thinking_playlist else R.string.hub_ai_thinking))
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { fetch() }
                show(res, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Hub unreachable: try the AI key stored in the app (library songs only)
                if (e !is HubException && HubLocalAi.isConfigured()) {
                    try {
                        val local = withContext(Dispatchers.IO) { localFallback() }
                        show(local, null)
                        return@launch
                    } catch (e2: Exception) {
                        showLoading(getString(R.string.hub_ai_failed, e2.message ?: ""), error = true)
                        return@launch
                    }
                }
                showLoading(getString(R.string.hub_ai_failed, e.message ?: ""), error = true)
            }
        }
    }

    private fun fetch(): AiResult = when (mode) {
        MODE_SIMILAR_PLAYLIST -> HubApi.similarBlocking(playlistId = targetId, count = 20)
        MODE_SIMILAR_ALBUM -> HubApi.similarBlocking(albumId = targetId, count = 20)
        MODE_PROMPT -> HubApi.aiPlaylistBlocking(prompt.orEmpty(), 25)
        else -> HubApi.similarBlocking(songIds = listOfNotNull(targetId), count = 20)
    }

    private fun localFallback(): AiResult = when (mode) {
        MODE_PROMPT -> HubLocalAi.playlist(prompt.orEmpty())
        else -> HubLocalAi.similar(listOfNotNull(targetName))
    }

    private fun show(res: AiResult, rec: RecognizeResult?) {
        result = res
        findViewById<View>(R.id.hub_results_loading).visibility = View.GONE
        findViewById<View>(R.id.hub_results_scroll).visibility = View.VISIBLE

        val title = findViewById<TextView>(R.id.hub_results_title)
        HubMotion.fadeIn(title)
        val subtitle = findViewById<TextView>(R.id.hub_results_subtitle)
        val cover = findViewById<ImageView>(R.id.hub_results_cover)
        if (rec?.match != null) {
            val m = rec.match
            title.text = listOfNotNull(m.title, m.artist).joinToString(" — ")
            subtitle.text = getString(R.string.hub_recognized_by, listOfNotNull(m.album, m.year).filter { it.isNotBlank() }
                .joinToString(" · "), rec.engine ?: "")
            if (!m.cover.isNullOrBlank()) {
                cover.visibility = View.VISIBLE
                Glide.with(cover).load(m.cover).into(cover)
            }
        } else {
            title.text = when (mode) {
                MODE_PROMPT -> res.name ?: prompt
                MODE_SIMILAR_PLAYLIST -> getString(R.string.hub_ai_add_similar_for, targetName ?: "")
                else -> getString(R.string.hub_ai_similar_for, targetName ?: "")
            }
            subtitle.text = listOfNotNull(
                res.description,
                when {
                    res.source == "ai" && res.model != null -> getString(R.string.hub_ai_by, res.model)
                    res.source == "local_ai" -> getString(R.string.hub_ai_by_local, res.model ?: "")
                    res.source == "youtube_music" -> getString(R.string.hub_ai_fallback_yt)
                    else -> null
                },
            ).joinToString("\n")
        }

        libAdapter.submitList(res.library.map { HubCatalogAdapter.fromLib(it) })
        catRows = res.catalog.map { HubCatalogAdapter.fromCatalog(it) }
        catAdapter.submitList(catRows)
        findViewById<TextView>(R.id.hub_results_lib_label).apply {
            text = getString(R.string.hub_results_in_library, res.library.size)
            visibility = if (res.library.isEmpty()) View.GONE else View.VISIBLE
        }
        findViewById<TextView>(R.id.hub_results_cat_label).apply {
            text = getString(R.string.hub_results_downloadable, res.catalog.size)
            visibility = if (res.catalog.isEmpty()) View.GONE else View.VISIBLE
        }
        findViewById<View>(R.id.hub_results_actions).visibility = if (res.library.isEmpty()) View.GONE else View.VISIBLE
        findViewById<Chip>(R.id.hub_results_save).apply {
            visibility = if (mode == MODE_RECOGNIZED) View.GONE else View.VISIBLE
            text = if (mode == MODE_SIMILAR_PLAYLIST) getString(R.string.hub_add_to_this_playlist) else getString(R.string.hub_save_playlist)
        }
        findViewById<TextView>(R.id.hub_results_footer).text = when {
            res.library.isEmpty() && res.catalog.isEmpty() -> getString(R.string.hub_results_nothing)
            res.notFound.isNotEmpty() -> getString(R.string.hub_results_not_found,
                res.notFound.joinToString(", ") { "${it.title} – ${it.artist}" })
            else -> ""
        }
        if (catRows.any { it.isBusy() }) startPolling()
    }

    // ------------------------------------------------------------ actions
    private fun handle(row: HubRow) {
        val nd = row.ndSongId
        when {
            row.state == "library" -> {
                val idx = result?.library?.indexOfFirst { it.id == row.lib?.id } ?: 0
                playLibrary(maxOf(0, idx), queueOnly = false)
            }
            nd != null && (row.state == "available" || row.state == "in_library") ->
                HubPlayback.play(this, browser, nd, title.toString())
            row.state == "new" || row.state == "failed" || row.state == "in_library" -> download(row)
        }
    }

    private fun download(row: HubRow) {
        val item = row.catalog ?: return
        lifecycleScope.launch {
            try {
                val d = if (row.state == "failed" && item.downloadId != null) HubApi.retryDownload(item.downloadId)
                else HubApi.startDownload(item)
                HubDownloadNotifier.watch(d.id)
                HubDownloadWorker.enqueue(applicationContext)
                updateRow(item.id, d)
                startPolling()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(this@HubResultsActivity, e.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateRow(videoId: String, d: HubDownload) {
        catRows = catRows.map { r ->
            if (r.catalog?.id == videoId) r.copy(
                state = d.status, detail = if (d.status == "failed") d.error else d.progress,
                catalog = r.catalog!!.copy(state = d.status, downloadId = d.id, ndSongId = d.ndSongId), download = d,
            ) else r
        }
        catAdapter.submitList(catRows)
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = lifecycleScope.launch {
            while (isActive && catRows.any { it.isBusy() }) {
                delay(4_000)
                try {
                    val latest = HubApi.downloads().groupBy { it.videoId }.mapValues { (_, v) -> v.maxBy { it.id } }
                    catRows.forEach { r -> r.catalog?.let { c -> latest[c.id]?.let { if (it.status != r.state || it.progress != r.detail) updateRow(c.id, it) } } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // keep trying
                }
            }
        }
    }

    private fun playLibrary(startIndex: Int, queueOnly: Boolean) {
        val ids = result?.library?.map { it.id } ?: return
        val b = browser ?: return
        if (ids.isEmpty()) return
        lifecycleScope.launch {
            val children = HubSongs.children(ids)
            if (children.isEmpty()) {
                Toast.makeText(this@HubResultsActivity, R.string.hub_play_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (queueOnly) {
                MediaManager.enqueue(b, children, false)
                Toast.makeText(this@HubResultsActivity, getString(R.string.hub_queued, children.size), Toast.LENGTH_SHORT).show()
            } else {
                HubPlaySource.next("ai", null, findViewById<TextView>(R.id.hub_results_title).text.toString())
                MediaManager.startQueue(b, children, startIndex.coerceAtMost(children.size - 1))
            }
        }
    }

    private fun save() {
        val ids = result?.library?.map { it.id } ?: return
        if (ids.isEmpty()) return
        if (mode == MODE_SIMILAR_PLAYLIST && targetId != null) {
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { HubApi.addToPlaylistBlocking(targetId!!, ids) }
                    Toast.makeText(this@HubResultsActivity, getString(R.string.hub_added_to_playlist, ids.size, targetName ?: ""), Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@HubResultsActivity, e.message, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        val input = EditText(this).apply {
            setText(result?.name ?: findViewById<TextView>(R.id.hub_results_title).text)
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.hub_save_playlist)
            .setView(box)
            .setPositiveButton(R.string.hub_save) { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "AI mix" }
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { HubApi.createPlaylistBlocking(name, ids) }
                        Toast.makeText(this@HubResultsActivity, getString(R.string.hub_playlist_created, name, ids.size), Toast.LENGTH_LONG).show()
                    } catch (e: Exception) {
                        Toast.makeText(this@HubResultsActivity, e.message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/** Remembered for error messages that are not about the hub being offline. */
internal fun Throwable.isNetwork(): Boolean = this is IOException && this !is HubException
