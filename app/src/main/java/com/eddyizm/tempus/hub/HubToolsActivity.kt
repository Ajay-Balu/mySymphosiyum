package com.eddyizm.tempus.hub

import android.content.ComponentName
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import com.eddyizm.tempus.R
import com.eddyizm.tempus.helper.ThemeHelper
import com.eddyizm.tempus.navigation.setUpEdgeToEdge
import com.eddyizm.tempus.service.MediaService
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Library tools: AI explanation of your listening, duplicate finder. AI runs only on tap. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class HubToolsActivity : AppCompatActivity() {
    private lateinit var output: LinearLayout
    private lateinit var progress: LinearProgressIndicator
    private var browser: ListenableFuture<MediaBrowser>? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.enableThemeSwitch(this)
        setUpEdgeToEdge()
        super.onCreate(savedInstanceState)
        HubMotion.screenTransitions(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = MaterialToolbar(this).apply {
            setTitle(R.string.hub_tools_title)
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { finish() }
        }
        root.addView(toolbar)
        progress = LinearProgressIndicator(this).apply { isIndeterminate = true; visibility = View.GONE }
        root.addView(progress)
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(24)) }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        buttons.addView(MaterialButton(this).apply {
            setText(R.string.hub_tools_explain); setIconResource(R.drawable.ic_history); setOnClickListener { explain() }
        })
        buttons.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.hub_tools_duplicates); setOnClickListener { duplicates() }
        })
        buttons.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.hub_trash_title); setIconResource(R.drawable.ic_delete); setOnClickListener { recycleBin() }
        })
        buttons.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.hub_history_title); setOnClickListener { HubHistoryActivity.start(this@HubToolsActivity) }
        })
        body.addView(buttons)
        body.addView(TextView(this).apply {
            setText(R.string.hub_tools_hint); setPadding(0, dp(8), 0, dp(8))
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        })
        output = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(output)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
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

    private fun card(title: String, lines: List<String>, onClick: (() -> Unit)? = null): View {
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
            onClick?.let { c -> setOnClickListener { c() } }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12)) }
        col.addView(TextView(this).apply {
            text = title; setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
        })
        lines.forEach { l ->
            col.addView(TextView(this).apply {
                text = l; setPadding(0, dp(4), 0, 0)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            })
        }
        card.addView(col)
        return card
    }

    private fun run(block: suspend () -> Unit) {
        progress.visibility = View.VISIBLE
        output.removeAllViews()
        lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                output.addView(card(getString(R.string.hub_error), listOf(e.message ?: e.javaClass.simpleName)))
            }
            progress.visibility = View.GONE
        }
    }

    private fun explain() = run {
        val r = withContext(Dispatchers.IO) { HubApi.aiStatsBlocking() }
        output.addView(card(getString(R.string.hub_tools_your_listening), r.summary.orEmpty().map { "• " + it.trimStart('-', ' ', '•') }))
        if (!r.suggestions.isNullOrEmpty()) {
            output.addView(card(getString(R.string.hub_tools_suggestions), r.suggestions.map { "• " + it.trimStart('-', ' ', '•') }))
        }
        output.addView(TextView(this).apply {
            text = getString(R.string.hub_ai_by, r.model ?: "?"); setPadding(0, dp(8), 0, 0)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelSmall)
        })
    }

    /** One line inside a card: text, then small icon buttons. */
    private fun lineWithButtons(text: String, buttons: List<Pair<Int, () -> Unit>>, contentDesc: List<String>): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        row.addView(TextView(this).apply {
            this.text = text; setPadding(0, dp(4), dp(4), dp(4))
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        buttons.forEachIndexed { i, (icon, action) ->
            row.addView(android.widget.ImageButton(this).apply {
                setImageResource(icon)
                contentDescription = contentDesc.getOrNull(i)
                background = with(obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))) { getDrawable(0).also { recycle() } }
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        return row
    }

    private fun groupCard(title: String, lines: List<View>, footer: View? = null): View {
        val card = MaterialCardView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) } }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(6), dp(10)) }
        col.addView(TextView(this).apply {
            text = title; setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
        })
        lines.forEach { col.addView(it) }
        footer?.let { col.addView(it) }
        card.addView(col)
        return card
    }

    /** Copy to keep in a duplicate group: lossless first, then the highest bitrate, then the longest. */
    private fun best(g: List<DupSong>) = g.maxWith(compareBy<DupSong>(
        { if (it.suffix?.lowercase() in setOf("flac", "alac", "wav")) 1 else 0 }, { it.bitRate ?: 0 }, { it.duration ?: 0 }))

    private fun duplicates(): Unit = run {
        val d = withContext(Dispatchers.IO) { HubApi.duplicatesBlocking() }
        output.addView(TextView(this).apply {
            text = getString(R.string.hub_dupes_summary, d.groups.size, d.scanned)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        })
        val extras = d.groups.flatMap { g -> val keep = best(g); g.filter { it.id != keep.id } }
        if (extras.isNotEmpty()) {
            output.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.hub_dupes_delete_extras, extras.size)
                setIconResource(R.drawable.ic_delete)
                setOnClickListener {
                    HubDelete.confirmAndDelete(this@HubToolsActivity, extras.map { HubDelete.Song(it.id, it.title) }) { duplicates() }
                }
            })
        }
        d.groups.forEach { g ->
            val first = g.first()
            val keep = best(g)
            output.addView(groupCard("${first.title} — ${first.artist}", g.map { s ->
                val label = listOfNotNull(s.path, s.suffix?.uppercase(), s.bitRate?.let { "$it kbps" }).joinToString(" · ") +
                    if (s.id == keep.id) "  ★" else ""
                lineWithButtons(label, listOf(
                    R.drawable.ic_play to { HubPlayback.play(this, browser, s.id, getString(R.string.hub_tools_title)) },
                    R.drawable.ic_delete to {
                        HubDelete.confirmAndDelete(this, listOf(HubDelete.Song(s.id, s.title))) { duplicates() }
                    },
                ), listOf(getString(R.string.hub_action_play), getString(R.string.hub_song_delete)))
            }))
        }
        if (d.groups.isNotEmpty()) output.addView(TextView(this).apply {
            setText(R.string.hub_dupes_best_hint); setPadding(0, dp(10), 0, 0)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        })
    }

    private fun recycleBin(): Unit = run {
        val items = withContext(Dispatchers.IO) { HubApi.trashBlocking() }
        output.addView(TextView(this).apply {
            text = if (items.isEmpty()) getString(R.string.hub_trash_empty)
                   else resources.getQuantityString(R.plurals.hub_trash_summary, items.size, items.size)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        })
        val fmt = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
        items.forEach { t ->
            val label = listOfNotNull(t.artist, t.album).joinToString(" · ") + "\n" +
                getString(R.string.hub_trash_dates, fmt.format(java.util.Date(t.deletedAt)), fmt.format(java.util.Date(t.expiresAt)))
            output.addView(groupCard(t.title ?: t.relPath, listOf(lineWithButtons(label, listOf(
                R.drawable.ic_refresh to { HubDelete.restore(this, listOf(t)) { recycleBin() } },
                R.drawable.ic_close to {
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                        .setTitle(getString(R.string.hub_trash_purge_title, t.title ?: ""))
                        .setMessage(R.string.hub_trash_purge_message)
                        .setPositiveButton(R.string.hub_trash_purge) { _, _ ->
                            lifecycleScope.launch {
                                try {
                                    withContext(Dispatchers.IO) { HubApi.purgeBlocking(t.id) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    android.widget.Toast.makeText(this@HubToolsActivity, e.message, android.widget.Toast.LENGTH_LONG).show()
                                }
                                recycleBin()
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null).show()
                },
            ), listOf(getString(R.string.hub_trash_restore), getString(R.string.hub_trash_purge))))))
        }
    }
}
