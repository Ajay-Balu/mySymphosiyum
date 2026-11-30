package com.eddyizm.tempus.hub

import android.content.Context
import android.graphics.Typeface
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.eddyizm.tempus.App
import com.eddyizm.tempus.R
import com.eddyizm.tempus.repository.LyricsRepository
import com.eddyizm.tempus.subsonic.models.Line
import com.eddyizm.tempus.subsonic.models.LyricsList
import com.eddyizm.tempus.subsonic.models.StructuredLyrics
import com.eddyizm.tempus.viewmodel.PlayerBottomSheetViewModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Lyrics accepted from the hub, kept on the phone until Navidrome serves them itself
 * (it only sees them after its rescan). Entries also expire after 14 days.
 */
object HubLyricsStore {
    private const val PREFS = "hub_lyrics_store"
    private const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
    private val TIME = Regex("""^\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

    private val prefs get() = App.getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun put(songId: String, text: String, synced: Boolean) {
        val json = JSONObject().put("t", text).put("s", synced).put("at", System.currentTimeMillis())
        prefs.edit().putString(songId, json.toString()).apply()
    }

    @JvmStatic
    fun clear(songId: String?) {
        if (songId != null && prefs.contains(songId)) prefs.edit().remove(songId).apply()
    }

    private fun get(songId: String?): Pair<String, Boolean>? {
        if (songId.isNullOrEmpty()) return null
        val raw = prefs.getString(songId, null) ?: return null
        return try {
            val j = JSONObject(raw)
            if (System.currentTimeMillis() - j.optLong("at") > MAX_AGE_MS) {
                clear(songId); null
            } else j.getString("t") to j.optBoolean("s")
        } catch (e: Exception) {
            clear(songId); null
        }
    }

    /** Stored lyrics as the structure the lyrics page shows (synced lines keep their times). */
    @JvmStatic
    fun listFor(songId: String?): LyricsList? {
        val (text, synced) = get(songId) ?: return null
        return toLyricsList(text, synced)
    }

    @JvmStatic
    fun textFor(songId: String?): String? = get(songId)?.first?.let { stripTimes(it) }

    /** Prefer what the server returns; once it has lyrics the local copy is no longer needed. */
    @JvmStatic
    fun resolve(songId: String?, server: LyricsList?): LyricsList? {
        if (hasLines(server)) {
            clear(songId); return server
        }
        return listFor(songId) ?: server
    }

    @JvmStatic
    fun resolveText(songId: String?, server: String?): String? {
        if (!server.isNullOrBlank()) {
            clear(songId); return server
        }
        return textFor(songId) ?: server
    }

    fun hasLines(l: LyricsList?): Boolean =
        l?.structuredLyrics?.firstOrNull()?.line?.isNotEmpty() == true

    fun stripTimes(text: String) = text.lines().joinToString("\n") { it.replace(Regex("""^(\[[0-9:.]+])+\s*"""), "") }

    fun toLyricsList(text: String, synced: Boolean): LyricsList {
        val lines = ArrayList<Line>()
        var anyTime = false
        for (raw in text.lines()) {
            val m = TIME.find(raw)
            if (synced && m != null) {
                val min = m.groupValues[1].toInt()
                val sec = m.groupValues[2].toInt()
                val frac = m.groupValues[3]
                val ms = when (frac.length) { 0 -> 0; 1 -> frac.toInt() * 100; 2 -> frac.toInt() * 10; else -> frac.take(3).toInt() }
                val value = raw.replace(Regex("""^(\[[0-9:.]+])+\s*"""), "")
                lines += Line().apply { start = (min * 60 + sec) * 1000 + ms; this.value = value }
                anyTime = true
            } else if (!synced) {
                if (raw.isNotBlank() || lines.isNotEmpty()) lines += Line().apply { value = raw }
            }
            // synced text: lines without a time ([ar:..] tags, blanks) are skipped
        }
        return LyricsList().apply {
            structuredLyrics = listOf(StructuredLyrics().apply {
                this.synced = synced && anyTime
                line = lines
            })
        }
    }
}

/** Find lyrics on LRCLIB through the hub, show them, and only write them into the file when accepted. */
object HubLyricsFlow {

    @JvmStatic
    fun findAndPreview(activity: FragmentActivity, songId: String, title: String?) {
        if (!HubConfig.isConfigured()) {
            Toast.makeText(activity, R.string.hub_not_configured, Toast.LENGTH_LONG).show()
            return
        }
        val wait = HubSongTools.progressDialog(activity, R.string.hub_lyrics_searching)
        activity.lifecycleScope.launch {
            val preview = try {
                withContext(Dispatchers.IO) { HubApi.lyricsBlocking(songId, save = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                wait.dismiss()
                Toast.makeText(activity, e.message ?: activity.getString(R.string.hub_error), Toast.LENGTH_LONG).show()
                return@launch
            }
            wait.dismiss()
            val text = preview.lyrics.orEmpty()
            if (text.isBlank()) {
                Toast.makeText(activity, R.string.hub_lyrics_none, Toast.LENGTH_LONG).show()
                return@launch
            }
            val pad = HubSongTools.dp(activity, 24)
            // Fixed height so long lyrics scroll inside the dialog and Accept/Reject stay visible.
            val maxH = (activity.resources.displayMetrics.heightPixels * 0.45f).toInt()
            val body = ScrollView(activity).apply {
                layoutParams = android.view.ViewGroup.LayoutParams(-1, maxH)
                isVerticalScrollBarEnabled = true
                addView(TextView(activity).apply {
                    this.text = HubLyricsStore.stripTimes(text)
                    setPadding(pad, HubSongTools.dp(activity, 4), pad, HubSongTools.dp(activity, 8))
                    setLineSpacing(0f, 1.2f)
                    setTextIsSelectable(true)
                })
            }
            val frame = android.widget.FrameLayout(activity).apply {
                addView(body, android.widget.FrameLayout.LayoutParams(-1, maxH))
            }
            MaterialAlertDialogBuilder(activity)
                .setTitle(if (preview.synced) R.string.hub_lyrics_found_synced else R.string.hub_lyrics_found_plain)
                .setMessage(activity.getString(R.string.hub_lyrics_found_detail, preview.matched ?: title ?: ""))
                .setView(frame)
                .setPositiveButton(R.string.hub_lyrics_accept) { _, _ -> accept(activity, songId) }
                .setNegativeButton(R.string.hub_lyrics_reject) { _, _ ->
                    Toast.makeText(activity, R.string.hub_lyrics_rejected, Toast.LENGTH_SHORT).show()
                }
                .show()
        }
    }

    private fun accept(activity: FragmentActivity, songId: String) {
        val wait = HubSongTools.progressDialog(activity, R.string.hub_lyrics_saving)
        activity.lifecycleScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val r = HubApi.lyricsBlocking(songId, save = true)
                    // Tempus' own cached copy would hide the new lyrics; drop it.
                    runCatching { LyricsRepository().delete(songId) }
                    r
                }
                saved.lyrics?.takeIf { it.isNotBlank() }?.let { HubLyricsStore.put(songId, it, saved.synced) }
                wait.dismiss()
                // Show them now on the lyrics page if this song is playing.
                runCatching {
                    ViewModelProvider(activity)[PlayerBottomSheetViewModel::class.java].applyHubLyrics(songId)
                }
                Toast.makeText(activity,
                    if (saved.synced) R.string.hub_lyrics_saved_synced else R.string.hub_lyrics_saved_plain,
                    Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                wait.dismiss()
                Toast.makeText(activity, e.message ?: activity.getString(R.string.hub_error), Toast.LENGTH_LONG).show()
            }
        }
    }
}
