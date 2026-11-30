package com.eddyizm.tempus.hub

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.eddyizm.tempus.App
import com.eddyizm.tempus.subsonic.models.Child
import com.eddyizm.tempus.util.Constants
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Where the current queue came from (playlist, album, artist, search...).
 *
 * UI code calls [next] right before MediaManager.startQueue(); startQueue calls [bind] with the
 * songs it is about to play. A song that is not part of the bound list (added later with
 * "play next" / "add to queue") is reported with source "queue".
 */
object HubPlaySource {
    data class Source(val type: String, val id: String?, val name: String?, val songIds: Set<String>)

    private data class Pending(val type: String, val id: String?, val name: String?, val at: Long)

    @Volatile private var pending: Pending? = null
    @Volatile private var current: Source? = null
    private val radioIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    /** Songs queued by AI radio are reported with source "radio". */
    @JvmStatic
    fun addRadio(ids: Collection<String>) {
        radioIds.addAll(ids)
        while (radioIds.size > 500) radioIds.remove(radioIds.first())
    }

    @JvmStatic
    fun next(type: String, id: String?, name: String?) {
        pending = Pending(type, id, name, SystemClock.elapsedRealtime())
    }

    @JvmStatic
    fun bind(songs: List<Child>?) {
        val p = pending
        pending = null
        val fresh = p != null && SystemClock.elapsedRealtime() - p.at < 10_000
        val ids = songs?.map { it.id }?.toSet() ?: emptySet()
        current = if (fresh) Source(p!!.type, p.id, p.name, ids) else Source("queue", null, null, ids)
    }

    fun forSong(songId: String): Source {
        val c = current
        if (c != null && songId in c.songIds) return c
        if (songId in radioIds) return Source("radio", null, "AI radio", emptySet())
        return Source("queue", null, null, emptySet())
    }
}

/**
 * Player listener that sends one play event per track to Symphony Hub (history, stats,
 * playlist sessions). Events are queued in a small file and sent in batches, so plays made
 * offline (car, no VPN) are delivered later.
 */
class HubPlayReporter(private val player: Player) : Player.Listener {
    private var item: MediaItem? = null
    private var playedMs = 0L
    private var playingSince = -1L

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) {
            if (item == null || item?.mediaId != player.currentMediaItem?.mediaId) {
                finish("stopped")
                begin(player.currentMediaItem)
            }
            playingSince = SystemClock.elapsedRealtime()
        } else {
            pauseClock()
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        val endReason = when (reason) {
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO, Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "completed"
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "skipped"
            else -> "stopped"
        }
        finish(endReason)
        begin(mediaItem)
        if (player.isPlaying) playingSince = SystemClock.elapsedRealtime()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED) {
            finish("completed")
        }
    }

    /** Call from the service's onDestroy / when the player is released. */
    fun release() {
        finish("stopped")
    }

    private fun begin(mediaItem: MediaItem?) {
        item = mediaItem
        playedMs = 0L
        playingSince = -1L
    }

    private fun pauseClock() {
        if (playingSince >= 0) {
            playedMs += SystemClock.elapsedRealtime() - playingSince
            playingSince = -1L
        }
    }

    private fun finish(reason: String) {
        val it = item ?: return
        pauseClock()
        val played = playedMs
        item = null
        playedMs = 0L
        if (played < 1_000) return
        val extras = it.mediaMetadata.extras ?: return
        if (extras.getString("type") != Constants.MEDIA_TYPE_MUSIC) return
        if (!HubConfig.reportPlays() || HubConfig.token().isEmpty()) return
        val songId = extras.getString("id") ?: it.mediaId
        val src = HubPlaySource.forSong(songId)
        val event = PlayEvent(
            song = PlaySong(
                id = songId,
                title = extras.getString("title"),
                artist = extras.getString("artist"),
                album = extras.getString("album"),
                albumId = extras.getString("albumId"),
                durationMs = extras.getInt("duration", 0).toLong().takeIf { d -> d > 0 }?.times(1000),
                coverArt = extras.getString("coverArtId"),
            ),
            playedMs = played,
            endReason = reason,
            sourceType = src.type,
            sourceId = src.id,
            sourceName = src.name,
            trackCount = src.songIds.size.takeIf { n -> n > 0 },
            endedAt = System.currentTimeMillis(),
        )
        HubPlayQueue.add(event)
    }
}

/** File-backed outbox of play events. */
object HubPlayQueue {
    private const val TAG = "HubPlayQueue"
    private const val MAX_EVENTS = 5_000
    // History must never take playback down: log and swallow anything that goes wrong here.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO +
        CoroutineExceptionHandler { _, e -> Log.w(TAG, "play outbox error", e) })
    private val mutex = Mutex()
    private val type = object : TypeToken<MutableList<PlayEvent>>() {}.type

    // App.getInstance() is a bare App() without a context in Tempus; App.getContext() is the real one.
    private val file: File get() = File(App.getContext().filesDir, "hub_pending_plays.json")

    fun add(event: PlayEvent) {
        scope.launch {
            mutex.withLock {
                val list = read()
                list.add(event)
                while (list.size > MAX_EVENTS) list.removeAt(0)
                write(list)
            }
            flush()
        }
    }

    /** Send everything queued. Safe to call any time (e.g. app start, network back). */
    @JvmStatic
    fun flushAsync() {
        scope.launch { flush() }
    }

    private suspend fun flush() {
        if (!HubConfig.isConfigured()) return
        mutex.withLock {
            val list = read()
            if (list.isEmpty()) return
            try {
                list.chunked(200).forEach { HubApi.postPlaysBlocking(it) }
                write(mutableListOf())
            } catch (e: Exception) {
                Log.d(TAG, "hub unreachable, keeping ${list.size} play(s) for later: ${e.message}")
            }
        }
    }

    private fun read(): MutableList<PlayEvent> = try {
        if (file.exists()) HubApi.fromJson(file.readText(), type) ?: mutableListOf() else mutableListOf()
    } catch (e: Exception) {
        mutableListOf()
    }

    private fun write(list: List<PlayEvent>) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(HubApi.toJson(list))
        tmp.renameTo(file)
    }
}
