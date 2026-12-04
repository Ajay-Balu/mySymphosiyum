package com.eddyizm.tempus.hub

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.eddyizm.tempus.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Deleting songs from the server: always asks first, moves the files to the hub's recycle bin
 * (restorable for 30 days) and offers Undo right away, so a stray tap can't lose a song.
 */
object HubDelete {

    data class Song(val id: String, val title: String?)

    /** Listeners that should drop deleted songs from what they show (song lists, charts, ...). */
    private val listeners = mutableListOf<(Set<String>) -> Unit>()

    @JvmStatic
    fun addListener(l: (Set<String>) -> Unit) { listeners += l }

    @JvmStatic
    fun removeListener(l: (Set<String>) -> Unit) { listeners -= l }

    @JvmStatic
    fun deleteOne(activity: FragmentActivity, id: String, title: String?) =
        confirmAndDelete(activity, listOf(Song(id, title)), null)

    /** Asks, deletes, then shows "Moved to recycle bin · Undo". [onDeleted] gets the ids that went. */
    @JvmStatic
    @JvmOverloads
    fun confirmAndDelete(activity: FragmentActivity, songs: List<Song>, onDeleted: ((Set<String>) -> Unit)? = null) {
        if (songs.isEmpty()) return
        if (!HubConfig.isConfigured()) {
            Toast.makeText(activity, R.string.hub_not_configured, Toast.LENGTH_LONG).show()
            return
        }
        val one = songs.size == 1
        MaterialAlertDialogBuilder(activity)
            .setIcon(R.drawable.ic_delete)
            .setTitle(if (one) activity.getString(R.string.hub_delete_one_title, songs[0].title ?: "")
                      else activity.resources.getQuantityString(R.plurals.hub_delete_many_title, songs.size, songs.size))
            .setMessage(R.string.hub_delete_message)
            .setPositiveButton(R.string.hub_delete_confirm) { _, _ -> run(activity, songs, onDeleted) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun run(activity: FragmentActivity, songs: List<Song>, onDeleted: ((Set<String>) -> Unit)?) {
        val wait = HubSongTools.progressDialog(activity, R.string.hub_delete_working)
        activity.lifecycleScope.launch {
            val res = try {
                withContext(Dispatchers.IO) { HubApi.deleteSongsBlocking(songs.map { it.id }) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                wait.dismiss()
                Toast.makeText(activity, e.message ?: activity.getString(R.string.hub_error), Toast.LENGTH_LONG).show()
                return@launch
            }
            wait.dismiss()
            val gone = res.deleted.mapNotNull { it.songId }.toSet()
            if (gone.isNotEmpty()) {
                HubChartActions.homeStale = true
                onDeleted?.invoke(gone)
                listeners.toList().forEach { it(gone) }
            }
            val msg = when {
                res.failed.isNotEmpty() && gone.isEmpty() -> activity.getString(R.string.hub_delete_failed, res.failed[0].error)
                res.failed.isNotEmpty() -> activity.getString(R.string.hub_delete_partly, gone.size, res.failed.size)
                else -> activity.resources.getQuantityString(R.plurals.hub_deleted_n, gone.size, gone.size)
            }
            val root = activity.findViewById<View>(android.R.id.content)
            val bar = Snackbar.make(root, msg, 12_000)
            // Keep Undo above the bottom tabs, so reaching for it can't hit a tab instead.
            activity.findViewById<View>(R.id.bottom_navigation)?.takeIf { it.isShown }?.let { bar.anchorView = it }
            if (res.deleted.isNotEmpty()) {
                bar.setAction(R.string.hub_undo) { restore(activity, res.deleted) }
            }
            bar.show()
        }
    }

    /** Puts songs back from the recycle bin. */
    @JvmStatic
    fun restore(activity: FragmentActivity, items: List<TrashItem>, onDone: (() -> Unit)? = null) {
        activity.lifecycleScope.launch {
            var ok = 0
            var error: String? = null
            for (t in items) {
                try {
                    withContext(Dispatchers.IO) { HubApi.restoreBlocking(t.id) }
                    ok++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message
                }
            }
            HubChartActions.homeStale = true
            Toast.makeText(activity,
                if (error != null && ok == 0) error
                else activity.resources.getQuantityString(R.plurals.hub_restored_n, ok, ok),
                Toast.LENGTH_LONG).show()
            onDone?.invoke()
        }
    }
}

/** Stopping a Song Drop download (queued or downloading). */
object HubDownloadStop {

    fun canStop(state: String) = state == "queued" || state == "downloading"

    /** Stops [downloadId]; returns true when the hub confirmed. */
    suspend fun stop(context: Context, downloadId: Long?, title: String?): Boolean {
        if (downloadId == null) return false
        return try {
            withContext(Dispatchers.IO) { HubApi.cancelDownloadBlocking(downloadId) }
            HubChartActions.homeStale = true
            Toast.makeText(context, context.getString(R.string.hub_download_stopped, title ?: ""), Toast.LENGTH_SHORT).show()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Toast.makeText(context, e.message ?: context.getString(R.string.hub_error), Toast.LENGTH_LONG).show()
            false
        }
    }

    /** "Remove the download of X?" — for a download that already finished. */
    fun confirmRemove(activity: Activity, title: String?, onRemove: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setIcon(R.drawable.ic_delete)
            .setTitle(activity.getString(R.string.hub_remove_title, title ?: ""))
            .setMessage(R.string.hub_remove_message)
            .setPositiveButton(R.string.hub_remove_download) { _, _ -> onRemove() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** "Stop downloading X?" — used where a tap could start/stop by accident (chart cards). */
    fun confirm(activity: Activity, title: String?, onStop: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.hub_stop_title, title ?: ""))
            .setMessage(R.string.hub_stop_message)
            .setPositiveButton(R.string.hub_stop) { _, _ -> onStop() }
            .setNegativeButton(R.string.hub_keep_downloading, null)
            .show()
    }
}
