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

    private fun duplicates() = run {
        val d = withContext(Dispatchers.IO) { HubApi.duplicatesBlocking() }
        output.addView(TextView(this).apply {
            text = getString(R.string.hub_dupes_summary, d.groups.size, d.scanned)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        })
        d.groups.forEach { g ->
            val first = g.first()
            output.addView(card("${first.title} — ${first.artist}", g.map { s ->
                listOfNotNull(s.path, s.suffix?.uppercase(), s.bitRate?.let { "$it kbps" }).joinToString(" · ")
            }) { HubPlayback.play(this, browser, first.id, getString(R.string.hub_tools_title)) })
        }
    }
}
