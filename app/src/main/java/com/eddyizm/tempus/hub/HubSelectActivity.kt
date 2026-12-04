package com.eddyizm.tempus.hub

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.eddyizm.tempus.R
import com.eddyizm.tempus.glide.CustomGlideRequest
import com.eddyizm.tempus.helper.ThemeHelper
import com.eddyizm.tempus.navigation.setUpEdgeToEdge
import com.eddyizm.tempus.service.MediaManager
import com.eddyizm.tempus.service.MediaService
import com.eddyizm.tempus.subsonic.models.Child
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.common.util.concurrent.ListenableFuture

/**
 * Pick several songs from a playlist, album, list or search and act on them together:
 * play, add to queue, or delete from the server (recycle bin, with confirmation and Undo).
 */
class HubSelectActivity : AppCompatActivity() {

    companion object {
        /** Song lists can be long; hand them over in memory instead of in the Intent. */
        private var pending: List<Child> = emptyList()
        private const val EXTRA_TITLE = "title"

        @JvmStatic
        fun start(context: Context, songs: List<Child>?, title: String?) {
            val list = songs.orEmpty().filter { it.id.isNotBlank() }
            if (list.isEmpty()) {
                Toast.makeText(context, R.string.hub_select_nothing, Toast.LENGTH_SHORT).show()
                return
            }
            pending = list
            context.startActivity(Intent(context, HubSelectActivity::class.java).putExtra(EXTRA_TITLE, title))
        }
    }

    private var songs: List<Child> = emptyList()
    private val selected = LinkedHashSet<String>()
    private lateinit var toolbar: MaterialToolbar
    private lateinit var adapter: Adapter
    private var browser: ListenableFuture<MediaBrowser>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.enableThemeSwitch(this)
        setUpEdgeToEdge()
        super.onCreate(savedInstanceState)
        HubMotion.screenTransitions(this)
        setContentView(R.layout.activity_hub_select)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(android.R.id.content)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        songs = pending
        if (songs.isEmpty()) return finish()
        toolbar = findViewById(R.id.hub_select_toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.menu.add(Menu.NONE, 1, Menu.NONE, R.string.hub_select_all).setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.setOnMenuItemClickListener {
            if (selected.size == songs.size) selected.clear() else songs.forEach { s -> selected.add(s.id) }
            adapter.notifyDataSetChanged()
            update()
            true
        }
        adapter = Adapter()
        findViewById<RecyclerView>(R.id.hub_select_list).apply {
            layoutManager = LinearLayoutManager(this@HubSelectActivity)
            adapter = this@HubSelectActivity.adapter
        }
        findViewById<MaterialButton>(R.id.hub_select_play).setOnClickListener { play(queueOnly = false) }
        findViewById<MaterialButton>(R.id.hub_select_queue).setOnClickListener { play(queueOnly = true) }
        findViewById<MaterialButton>(R.id.hub_select_delete).setOnClickListener { delete() }
        update()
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

    private fun chosen() = songs.filter { it.id in selected }

    private fun update() {
        val n = selected.size
        toolbar.title = if (n == 0) intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.hub_select_title)
                        else resources.getQuantityString(R.plurals.hub_selected_n, n, n)
        toolbar.menu.findItem(1)?.setTitle(if (n == songs.size) R.string.hub_select_none else R.string.hub_select_all)
        listOf(R.id.hub_select_play, R.id.hub_select_queue, R.id.hub_select_delete).forEach { findViewById<View>(it).isEnabled = n > 0 }
        findViewById<MaterialButton>(R.id.hub_select_delete).text =
            if (n > 0) getString(R.string.hub_select_delete_n, n) else getString(R.string.hub_delete_confirm)
    }

    private fun play(queueOnly: Boolean) {
        val b = browser ?: return
        val list = chosen()
        if (list.isEmpty()) return
        if (queueOnly) {
            MediaManager.enqueue(b, list, false)
            Toast.makeText(this, getString(R.string.hub_queued, list.size), Toast.LENGTH_SHORT).show()
        } else {
            MediaManager.startQueue(b, list, 0)
        }
        finish()
    }

    private fun delete() {
        val list = chosen()
        HubDelete.confirmAndDelete(this, list.map { HubDelete.Song(it.id, it.title) }) { gone ->
            songs = songs.filter { it.id !in gone }
            selected.removeAll(gone)
            adapter.notifyDataSetChanged()
            update()
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val check: MaterialCheckBox = v.findViewById(R.id.hub_select_check)
            val cover: ImageView = v.findViewById(R.id.hub_select_cover)
            val title: TextView = v.findViewById(R.id.hub_select_title)
            val subtitle: TextView = v.findViewById(R.id.hub_select_subtitle)
        }

        override fun getItemCount() = songs.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_hub_select_song, parent, false))

        override fun onBindViewHolder(h: VH, position: Int) {
            val s = songs[position]
            h.title.text = s.title
            h.subtitle.text = listOfNotNull(s.artist, s.album).filter { it.isNotBlank() }.joinToString(" · ")
            CustomGlideRequest.Builder.from(this@HubSelectActivity, s.coverArtId, CustomGlideRequest.ResourceType.Song).build().into(h.cover)
            h.check.isChecked = s.id in selected
            h.itemView.setOnClickListener {
                if (!selected.add(s.id)) selected.remove(s.id)
                h.check.isChecked = s.id in selected
                update()
            }
        }
    }
}
