package com.eddyizm.tempus.hub

import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.eddyizm.tempus.R
import com.eddyizm.tempus.repository.LyricsRepository
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Per-song hub actions: fetch + embed lyrics, edit tags (with AI suggestions). */
object HubSongTools {

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    private fun progressDialog(activity: FragmentActivity, message: Int): AlertDialog {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(activity, 24), dp(activity, 20), dp(activity, 24), dp(activity, 8))
            addView(CircularProgressIndicator(activity).apply { isIndeterminate = true })
            addView(TextView(activity).apply { setText(message); setPadding(dp(activity, 16), dp(activity, 8), 0, 0) })
        }
        return MaterialAlertDialogBuilder(activity).setView(row).setCancelable(true).show()
    }

    // ------------------------------------------------------------ lyrics
    @JvmStatic
    fun fetchLyrics(activity: FragmentActivity, songId: String, title: String?) {
        val wait = progressDialog(activity, R.string.hub_lyrics_searching)
        activity.lifecycleScope.launch {
            try {
                val r = withContext(Dispatchers.IO) { HubApi.lyricsBlocking(songId, save = true) }
                // Drop Tempus' cached copy so the player asks Navidrome again after its rescan
                withContext(Dispatchers.IO) { runCatching { LyricsRepository().delete(songId) } }
                wait.dismiss()
                val text = r.lyrics.orEmpty().lines().joinToString("\n") { it.replace(Regex("^\\[[0-9:.]+]\\s*"), "") }
                val scroll = ScrollView(activity).apply {
                    addView(TextView(activity).apply {
                        this.text = text
                        setPadding(dp(activity, 24), dp(activity, 8), dp(activity, 24), dp(activity, 8))
                        setTextIsSelectable(true)
                    })
                }
                MaterialAlertDialogBuilder(activity)
                    .setTitle(activity.getString(if (r.synced) R.string.hub_lyrics_saved_synced else R.string.hub_lyrics_saved_plain))
                    .setMessage(activity.getString(R.string.hub_lyrics_saved_detail, r.matched ?: title ?: ""))
                    .setView(scroll)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                wait.dismiss()
                Toast.makeText(activity, e.message ?: activity.getString(R.string.hub_error), Toast.LENGTH_LONG).show()
            }
        }
    }

    // ------------------------------------------------------------ tag editor
    private val FIELDS = listOf(
        "title" to R.string.hub_tag_title, "artist" to R.string.hub_tag_artist, "album" to R.string.hub_tag_album,
        "albumartist" to R.string.hub_tag_albumartist, "tracknumber" to R.string.hub_tag_track,
        "discnumber" to R.string.hub_tag_disc, "date" to R.string.hub_tag_year, "genre" to R.string.hub_tag_genre,
    )

    @JvmStatic
    fun editTags(activity: FragmentActivity, songId: String) {
        val wait = progressDialog(activity, R.string.hub_tags_loading)
        activity.lifecycleScope.launch {
            val tags = try {
                withContext(Dispatchers.IO) { HubApi.tagsBlocking(songId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                wait.dismiss()
                Toast.makeText(activity, e.message, Toast.LENGTH_LONG).show()
                return@launch
            }
            wait.dismiss()
            showEditor(activity, songId, tags)
        }
    }

    private fun showEditor(activity: FragmentActivity, songId: String, tags: Map<String, Any?>) {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 8), dp(activity, 20), 0)
        }
        val inputs = LinkedHashMap<String, TextInputEditText>()
        val original = HashMap<String, String>()
        for ((key, label) in FIELDS) {
            val value = (tags[key] ?: "").toString()
            original[key] = value
            val layout = TextInputLayout(activity, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
                hint = activity.getString(label)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(activity, 6) }
            }
            val edit = TextInputEditText(layout.context).apply {
                setText(value)
                inputType = if (key == "tracknumber" || key == "discnumber" || key == "date") InputType.TYPE_CLASS_TEXT
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            }
            layout.addView(edit)
            col.addView(layout)
            inputs[key] = edit
        }
        val note = TextView(activity).apply {
            text = activity.getString(R.string.hub_tags_file, (tags["_path"] ?: "").toString(), (tags["_format"] ?: "").toString())
            setPadding(0, dp(activity, 8), 0, dp(activity, 8))
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        }
        col.addView(note)
        val scroll = ScrollView(activity).apply { addView(col) }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.hub_edit_tags)
            .setView(scroll)
            .setPositiveButton(R.string.hub_save, null)
            .setNeutralButton(R.string.hub_tags_ai_suggest, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { btn ->
            btn.isEnabled = false
            note.setText(R.string.hub_tags_ai_thinking)
            activity.lifecycleScope.launch {
                try {
                    val s = withContext(Dispatchers.IO) { HubApi.aiMetadataBlocking(songId) }
                    var changed = 0
                    s.suggestion.orEmpty().forEach { (k, v) ->
                        val edit = inputs[k] ?: return@forEach
                        if (v.isNotBlank() && edit.text.toString() != v) {
                            edit.setText(v); changed++
                            (edit.parent?.parent as? TextInputLayout)?.helperText = activity.getString(R.string.hub_tags_was, original[k] ?: "")
                        }
                    }
                    note.text = activity.getString(R.string.hub_tags_ai_done, changed, s.reason ?: "", s.model ?: "")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    note.text = e.message
                }
                btn.isEnabled = true
            }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val changes = inputs.mapValues { it.value.text.toString().trim() }.filter { (k, v) -> v != original[k] }
            if (changes.isEmpty()) {
                dialog.dismiss(); return@setOnClickListener
            }
            it.isEnabled = false
            activity.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { HubApi.putTagsBlocking(songId, changes) }
                    Toast.makeText(activity, activity.getString(R.string.hub_tags_saved, changes.size), Toast.LENGTH_LONG).show()
                    dialog.dismiss()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    it.isEnabled = true
                    note.text = e.message
                }
            }
        }
    }

    /** "Played 12 times · last played 2 days ago" for the song menu (null when the hub has no data). */
    fun statsLine(context: Context, st: SongStats?): String? {
        if (st == null || (st.plays == 0 && st.skips == 0)) return context.getString(R.string.hub_never_played)
        val last = st.lastPlayed?.let {
            android.text.format.DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(),
                android.text.format.DateUtils.MINUTE_IN_MILLIS).toString()
        } ?: "—"
        return context.getString(R.string.hub_song_stats_line, st.plays, st.skips, last)
    }

    fun gone(v: View?) {
        v?.visibility = View.GONE
    }
}
