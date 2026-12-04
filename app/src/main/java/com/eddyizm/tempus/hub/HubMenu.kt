package com.eddyizm.tempus.hub

import android.content.Intent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.eddyizm.tempus.R
import com.eddyizm.tempus.subsonic.models.Child
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Entry points from Tempus menus into hub features. */
object HubMenu {

    private fun needsHub(activity: FragmentActivity): Boolean {
        if (HubConfig.isConfigured()) return false
        Toast.makeText(activity, R.string.hub_not_configured, Toast.LENGTH_LONG).show()
        return true
    }

    /** Main toolbar overflow. Returns true when the item was handled. */
    @JvmStatic
    fun onMainMenu(activity: FragmentActivity, itemId: Int): Boolean {
        when (itemId) {
            R.id.action_hub_ask_ai -> askAi(activity)
            R.id.action_hub_identify -> if (!needsHub(activity)) activity.startActivity(Intent(activity, HubRecognizeActivity::class.java))
            R.id.action_hub_history -> if (!needsHub(activity)) HubHistoryActivity.start(activity)
            R.id.action_hub_tools -> if (!needsHub(activity)) activity.startActivity(Intent(activity, HubToolsActivity::class.java))
            R.id.action_hub_downloads -> activity.startActivity(Intent(activity, HubDownloadsActivity::class.java))
            else -> return false
        }
        return true
    }

    @JvmStatic
    fun askAi(activity: FragmentActivity) {
        if (needsHub(activity) && !HubLocalAi.isConfigured()) return
        val input = EditText(activity).apply {
            setHint(R.string.hub_ask_ai_hint)
            minLines = 2
        }
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val box = FrameLayout(activity).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.hub_ask_ai_title)
            .setView(box)
            .setPositiveButton(R.string.hub_ask_ai_go) { _, _ ->
                val prompt = input.text.toString().trim()
                if (prompt.isNotEmpty()) HubResultsActivity.start(activity, HubResultsActivity.MODE_PROMPT, null, null, prompt)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------ song bottom sheet
    /**
     * Wires the "Symphony Hub" rows of the song menu: play count, songs like this (AI), fetch lyrics,
     * edit tags, play history. [dismiss] closes the sheet.
     */
    @JvmStatic
    fun bindSongSheet(fragment: Fragment, root: View, song: Child, dismiss: Runnable) {
        val activity = fragment.requireActivity()
        val stats = root.findViewById<TextView>(R.id.hub_song_stats_text_view)
        val section = root.findViewById<View>(R.id.hub_song_actions)
        if (!HubConfig.isConfigured()) {
            section.visibility = View.GONE
            return
        }
        section.visibility = View.VISIBLE
        stats.text = activity.getString(R.string.hub_loading)
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            stats.text = try {
                val st = withContext(Dispatchers.IO) { HubApi.songStatsBlocking(listOf(song.id))[song.id] }
                HubSongTools.statsLine(activity, st)
            } catch (e: Exception) {
                activity.getString(R.string.hub_unreachable, e.message ?: "")
            }
        }
        root.findViewById<View>(R.id.hub_song_similar_text_view).setOnClickListener {
            HubResultsActivity.start(activity, HubResultsActivity.MODE_SIMILAR_SONG, song.id, song.title)
            dismiss.run()
        }
        root.findViewById<View>(R.id.hub_song_lyrics_text_view).setOnClickListener {
            dismiss.run()
            HubSongTools.fetchLyrics(activity, song.id, song.title)
        }
        root.findViewById<View>(R.id.hub_song_tags_text_view).setOnClickListener {
            dismiss.run()
            HubSongTools.editTags(activity, song.id)
        }
        root.findViewById<View>(R.id.hub_song_history_text_view).setOnClickListener {
            HubHistoryActivity.startForSong(activity, song.id, song.title)
            dismiss.run()
        }
        root.findViewById<View>(R.id.hub_song_delete_text_view).setOnClickListener {
            dismiss.run()
            HubDelete.deleteOne(activity, song.id, song.title)
        }
    }

    // ------------------------------------------------------------ playlist / album pages
    @JvmStatic
    fun similarForPlaylist(activity: FragmentActivity, playlistId: String, name: String?) {
        if (!needsHub(activity)) HubResultsActivity.start(activity, HubResultsActivity.MODE_SIMILAR_PLAYLIST, playlistId, name)
    }

    @JvmStatic
    fun similarForAlbum(activity: FragmentActivity, albumId: String, name: String?) {
        if (!needsHub(activity)) HubResultsActivity.start(activity, HubResultsActivity.MODE_SIMILAR_ALBUM, albumId, name)
    }

    @JvmStatic
    fun historyFor(activity: FragmentActivity, sourceType: String, id: String, name: String?) {
        if (!needsHub(activity)) HubHistoryActivity.startForSource(activity, sourceType, id, name)
    }

    /** Appends "Played 3 times · last week" to a playlist/album header label. */
    @JvmStatic
    fun showSourcePlays(fragment: Fragment, sourceType: String, id: String, target: TextView?) {
        if (target == null || !HubConfig.isConfigured()) return
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val st = withContext(Dispatchers.IO) { HubApi.sourceStatsBlocking(sourceType, listOf(id))[id] } ?: return@launch
                val last = st.lastPlayed?.let {
                    android.text.format.DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(),
                        android.text.format.DateUtils.MINUTE_IN_MILLIS).toString()
                }
                val line = if (st.plays == 0) fragment.getString(R.string.hub_source_never)
                else fragment.getString(R.string.hub_source_plays_line, st.plays, last ?: "—")
                // Appended under the existing label text (kept in a tag so re-binding doesn't stack lines)
                val base = (target.getTag(R.id.hub_plays_tag) as? CharSequence) ?: target.text
                target.setTag(R.id.hub_plays_tag, base)
                target.text = "$base\n$line"
                target.visibility = View.VISIBLE
            } catch (e: Exception) {
                // hub offline: just don't show the line
            }
        }
    }

    // ------------------------------------------------------------ player
    @JvmStatic
    fun toggleRadio(activity: FragmentActivity) {
        if (needsHub(activity)) return
        val on = HubRadio.toggle()
        Toast.makeText(activity, if (on) R.string.hub_radio_on else R.string.hub_radio_off, Toast.LENGTH_SHORT).show()
    }
}
