package com.eddyizm.tempus.hub

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.eddyizm.tempus.service.MediaManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * AI radio: when switched on (for this listening session only), keeps the queue going with songs
 * from your library picked by the hub's AI whenever fewer than two songs are left. Lives in the
 * playback service, so it also works from the lock screen and Android Auto.
 */
object HubRadio {
    private const val TAG = "HubRadio"
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO +
        CoroutineExceptionHandler { _, e -> Log.w(TAG, "radio error", e) })

    @Volatile
    private var enabled = false

    @Volatile
    private var busy = false
    private var playerRef: WeakReference<Player>? = null
    private var targetRef: WeakReference<MediaManager.QueueTarget>? = null

    @JvmStatic
    fun isEnabled() = enabled

    /** Turn radio on/off for this session. Returns the new state. */
    @JvmStatic
    fun toggle(): Boolean {
        enabled = !enabled
        if (enabled) main.post { playerRef?.get()?.let { maybeExtend(it) } }
        return enabled
    }

    /** [target] is the playback service: songs are queued through Tempus so its queue list stays in sync. */
    @JvmStatic
    fun attach(player: Player, target: MediaManager.QueueTarget) {
        playerRef = WeakReference(player)
        targetRef = WeakReference(target)
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = maybeExtend(player)
        })
    }

    /** Must run on the main thread (player access). */
    fun maybeExtend(player: Player) {
        if (!enabled || busy || !HubConfig.isConfigured() || player.mediaItemCount == 0) return
        val idx = player.currentMediaItemIndex
        if (player.mediaItemCount - idx - 1 > 1) return
        val all = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        val recent = all.subList(maxOf(0, idx - 5), idx + 1)
        busy = true
        scope.launch {
            try {
                val res = HubApi.radioBlocking(recent, all, 8)
                val children = HubSongs.childrenBlocking(res.library.map { it.id })
                main.post {
                    val target = targetRef?.get()
                    if (enabled && children.isNotEmpty() && target != null) {
                        HubPlaySource.addRadio(children.map { it.id })
                        MediaManager.enqueue(target, children, false)
                        Log.i(TAG, "AI radio added ${children.size} songs (${res.model ?: res.source})")
                    }
                    busy = false
                }
            } catch (e: Exception) {
                Log.w(TAG, "AI radio could not add songs: ${e.message}")
                busy = false
            }
        }
    }
}
