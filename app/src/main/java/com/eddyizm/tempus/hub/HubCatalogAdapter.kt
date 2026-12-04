package com.eddyizm.tempus.hub

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.eddyizm.tempus.R
import com.eddyizm.tempus.glide.CustomGlideRequest
import com.google.android.material.progressindicator.CircularProgressIndicator
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/** One row model shared by the search section and the Downloads screen. */
data class HubRow(
    val key: String,
    val title: String,
    val subtitle: String,
    val thumb: String?,
    /** new | in_library | queued | downloading | scanning | available | failed */
    val state: String,
    val detail: String? = null,
    val catalog: CatalogItem? = null,
    val download: HubDownload? = null,
    /** A song already in Navidrome (AI results, recognition): state "library". */
    val lib: LibSong? = null,
    /** Navidrome cover art id (used instead of [thumb] when set). */
    val coverArtId: String? = null,
) {
    val ndSongId: String? get() = lib?.id ?: catalog?.ndSongId ?: download?.ndSongId
}

interface HubRowListener {
    /** Tap on the row (play when available). */
    fun onHubRowClick(row: HubRow)

    /** Tap on the trailing button (download / retry). */
    fun onHubRowAction(row: HubRow)
}

class HubCatalogAdapter(private val listener: HubRowListener) :
    ListAdapter<HubRow, HubCatalogAdapter.VH>(DIFF) {

    /** Stop button on queued / downloading rows: cancels the Song Drop job and shows the row as stopped. */
    private fun stop(h: VH, row: HubRow) {
        val ctx = h.itemView.context
        val id = row.download?.id ?: row.catalog?.downloadId
        var c: android.content.Context? = ctx
        while (c != null && c !is androidx.lifecycle.LifecycleOwner) c = (c as? android.content.ContextWrapper)?.baseContext
        val scope = (c as? androidx.lifecycle.LifecycleOwner)?.lifecycleScope ?: return
        scope.launch {
            if (HubDownloadStop.stop(ctx, id, row.title)) {
                val stopped = if (row.catalog == null) row.copy(state = "cancelled", detail = null)
                    else row.copy(state = "new", detail = null, download = null, catalog = row.catalog.copy(state = "new", ndSongId = null))
                submitList(currentList.map { if (it.key == row.key) stopped else it })
            }
        }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.hub_item_cover)
        val title: TextView = v.findViewById(R.id.hub_item_title)
        val subtitle: TextView = v.findViewById(R.id.hub_item_subtitle)
        val status: TextView = v.findViewById(R.id.hub_item_status)
        val progress: CircularProgressIndicator = v.findViewById(R.id.hub_item_progress)
        val action: ImageButton = v.findViewById(R.id.hub_item_action)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_hub_catalog_song, parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val row = getItem(position)
        val ctx = h.itemView.context
        h.title.text = row.title
        h.subtitle.text = row.subtitle
        if (row.coverArtId != null) {
            CustomGlideRequest.Builder.from(ctx, row.coverArtId, CustomGlideRequest.ResourceType.Song).build().into(h.cover)
        } else {
            Glide.with(h.cover).load(row.thumb).placeholder(R.drawable.ic_placeholder_song)
                .error(R.drawable.ic_placeholder_song).into(h.cover)
        }

        val (statusText, busy, icon, actionable) = when (row.state) {
            "queued" -> Quad(ctx.getString(R.string.hub_state_queued), false, R.drawable.ic_close, true)
            "downloading" -> Quad(row.detail?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.hub_state_downloading), false, R.drawable.ic_close, true)
            "cancelled" -> Quad(ctx.getString(R.string.hub_state_cancelled), false, R.drawable.ic_refresh, true)
            "deleted" -> Quad(ctx.getString(R.string.hub_state_deleted), false, R.drawable.ic_delete, false)
            "scanning" -> Quad(ctx.getString(R.string.hub_state_scanning), true, 0, false)
            // Finished download: the button removes it again (asks first; goes to the recycle bin).
            "available" -> Quad(ctx.getString(R.string.hub_state_available), false, R.drawable.ic_delete,
                (row.download?.id ?: row.catalog?.downloadId) != null)
            "in_library" -> Quad(ctx.getString(R.string.hub_state_in_library), false, R.drawable.ic_check_circle, false)
            "failed" -> Quad(row.detail?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.hub_state_failed), false, R.drawable.ic_refresh, true)
            "library" -> Quad(row.detail?.takeIf { it.isNotBlank() }, false, R.drawable.ic_play, true)
            else -> Quad(null, false, R.drawable.ic_download, true)
        }
        h.status.visibility = if (statusText != null) View.VISIBLE else View.GONE
        h.status.text = statusText
        h.progress.visibility = if (busy) View.VISIBLE else View.GONE
        h.action.visibility = if (busy) View.GONE else View.VISIBLE
        if (icon != 0) h.action.setImageResource(icon)
        h.action.isEnabled = actionable
        h.action.contentDescription = ctx.getString(
            when (row.state) {
                "failed", "cancelled" -> R.string.hub_action_retry
                "queued", "downloading" -> R.string.hub_stop
                "available" -> R.string.hub_remove_download
                "library" -> R.string.hub_action_play
                else -> R.string.hub_action_download
            }
        )
        h.action.setOnClickListener {
            when {
                HubDownloadStop.canStop(row.state) -> stop(h, row)
                row.state == "available" -> {
                    val act = h.itemView.context.let { c ->
                        var x: android.content.Context? = c
                        while (x != null && x !is android.app.Activity) x = (x as? android.content.ContextWrapper)?.baseContext
                        x as? android.app.Activity
                    }
                    if (act != null) HubDownloadStop.confirmRemove(act, row.title) { stop(h, row) }
                }
                actionable -> listener.onHubRowAction(row)
            }
        }
        h.itemView.setOnClickListener { listener.onHubRowClick(row) }
    }

    private data class Quad(val text: String?, val busy: Boolean, val icon: Int, val actionable: Boolean)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<HubRow>() {
            override fun areItemsTheSame(a: HubRow, b: HubRow) = a.key == b.key
            override fun areContentsTheSame(a: HubRow, b: HubRow) = a == b
        }

        fun fromCatalog(item: CatalogItem): HubRow = HubRow(
            key = "yt:" + item.id,
            title = item.title,
            subtitle = listOf(item.artist, item.album, item.duration).filter { it.isNotBlank() }.joinToString(" · "),
            thumb = item.thumb,
            state = item.state,
            catalog = item,
        )

        fun fromLib(s: LibSong): HubRow = HubRow(
            key = "nd:" + s.id,
            title = s.title.orEmpty(),
            subtitle = listOfNotNull(s.artist, s.album).filter { it.isNotBlank() }.joinToString(" · "),
            thumb = null,
            state = "library",
            detail = s.reason,
            lib = s,
            coverArtId = s.coverArt,
        )

        fun fromDownload(d: HubDownload): HubRow = HubRow(
            key = "yt:" + d.videoId,
            title = d.title.orEmpty(),
            subtitle = listOfNotNull(d.artist, d.album).filter { it.isNotBlank() }.joinToString(" · "),
            thumb = d.thumb,
            state = d.status,
            detail = if (d.status == "failed") d.error else d.progress,
            download = d,
        )
    }
}
