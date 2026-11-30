package com.eddyizm.tempus.hub

import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavController
import androidx.navigation.fragment.DialogFragmentNavigator
import com.eddyizm.tempus.ui.activity.MainActivity
import androidx.media3.common.Player
import com.eddyizm.tempus.R
import com.eddyizm.tempus.glide.CustomGlideRequest
import com.eddyizm.tempus.subsonic.models.Child
import com.eddyizm.tempus.ui.fragment.bottomsheetdialog.SongBottomSheetDialog
import com.eddyizm.tempus.util.Constants
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.LinearProgressIndicator

/**
 * Additions to the now playing screen:
 *  - top-right ⋮ opens the song menu for the current song
 *  - output device icon (phone speaker / Bluetooth / headphones); tap shows the volume panel
 *  - lyrics full screen with a mini player bar while the lyrics page is open
 */
class NowPlayingExtras(
    private val fragment: Fragment,
    private val root: View,
    private val player: () -> Player?,
    private val currentSong: () -> Child?,
    private val showCover: Runnable,
) {
    private val ctx = fragment.requireContext()
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private val deviceButton: ImageButton? = root.findViewById(R.id.player_output_device_button)
    private val songMenuButton: ImageButton? = root.findViewById(R.id.player_song_menu_button)
    private val pager: View? = root.findViewById(R.id.player_media_cover_view_pager)
    private val miniBar: View? = root.findViewById(R.id.player_lyrics_mini_bar)
    private val miniCover: ImageView? = root.findViewById(R.id.player_lyrics_mini_cover)
    private val miniTitle: TextView? = root.findViewById(R.id.player_lyrics_mini_title)
    private val miniArtist: TextView? = root.findViewById(R.id.player_lyrics_mini_artist)
    private val miniPlay: ImageButton? = root.findViewById(R.id.player_lyrics_mini_play)
    private val miniNext: ImageButton? = root.findViewById(R.id.player_lyrics_mini_next)
    private val miniProgress: LinearProgressIndicator? = root.findViewById(R.id.player_lyrics_mini_progress)

    private var savedPagerParams: ConstraintLayout.LayoutParams? = null
    private var savedPagerBackground: android.graphics.drawable.Drawable? = null
    private var lyricsMode = false
    private var miniCoverId: String? = null
    private var miniPlaying: Boolean? = null

    val isLyricsFullScreen: Boolean get() = lyricsMode

    init {
        HubMotion.pressable(
            root.findViewById(androidx.media3.ui.R.id.exo_play_pause), root.findViewById(R.id.exo_prev),
            root.findViewById(R.id.exo_next), root.findViewById(R.id.exo_shuffle), root.findViewById(R.id.exo_repeat_toggle),
            root.findViewById(R.id.button_favorite), root.findViewById(R.id.player_open_lyrics_button),
            root.findViewById(R.id.player_open_queue_button), root.findViewById(R.id.player_sleep_timer_button),
            root.findViewById(R.id.player_overflow_button), root.findViewById(R.id.player_info_track),
            songMenuButton, deviceButton, miniPlay, miniNext,
        )
        songMenuButton?.setOnClickListener { openSongMenu() }
        deviceButton?.setOnClickListener {
            audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
        }
        miniBar?.setOnClickListener { showCover.run() }
        miniPlay?.setOnClickListener {
            val p = player() ?: return@setOnClickListener
            if (p.isPlaying) p.pause() else { if (p.playbackState == Player.STATE_IDLE) p.prepare(); p.play() }
            handler.postDelayed({ updateMini() }, 150)
        }
        miniNext?.setOnClickListener {
            player()?.seekToNext()
            handler.postDelayed({ updateMini() }, 300)
        }
    }

    // ---- lifecycle -------------------------------------------------------------------------

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refreshDeviceSoon()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refreshDeviceSoon()
    }

    fun start() {
        if (deviceButton != null) {
            audio?.registerAudioDeviceCallback(deviceCallback, handler)
            updateDevice()
        }
        if (lyricsMode) handler.post(tick)
    }

    fun stop() {
        audio?.unregisterAudioDeviceCallback(deviceCallback)
        handler.removeCallbacksAndMessages(null)
    }

    // ---- song menu -------------------------------------------------------------------------

    private fun openSongMenu() {
        val song = currentSong()
        if (song == null) {
            Toast.makeText(ctx, R.string.hub_nothing_playing, Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = SongBottomSheetDialog()
        dialog.arguments = Bundle().apply { putParcelable(Constants.TRACK_OBJECT, song) }

        // "Go to album/artist" navigate behind the player: fold the player away when a page opens.
        val main = fragment.activity as? MainActivity
        val nav = main?.navController
        if (nav != null) {
            // The listener is called once straight away with the current page; skip that call.
            var first = true
            val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
                if (first) first = false
                else if (destination !is DialogFragmentNavigator.Destination) main.collapseBottomSheetDelayed()
            }
            nav.addOnDestinationChangedListener(listener)
            dialog.lifecycle.addObserver(LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY) nav.removeOnDestinationChangedListener(listener)
            })
        }
        dialog.show(fragment.requireActivity().supportFragmentManager, null)
    }

    // ---- output device ---------------------------------------------------------------------

    private enum class Out { SPEAKER, BLUETOOTH, HEADPHONES }

    private fun refreshDeviceSoon() {
        // Routing settles a moment after a device connects or drops.
        handler.removeCallbacks(deviceRunnable)
        handler.postDelayed(deviceRunnable, 400)
    }

    private val deviceRunnable = Runnable { updateDevice() }

    private fun kindOf(type: Int): Out? = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        26 /* BLE_HEADSET */, 27 /* BLE_SPEAKER */, 30 /* BLE_BROADCAST */,
        23 /* HEARING_AID */ -> Out.BLUETOOTH
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
        22 /* USB_HEADSET */, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
        19 /* AUX_LINE */ -> Out.HEADPHONES
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> Out.SPEAKER
        else -> null
    }

    private fun currentOutput(): Pair<Out, String> {
        val am = audio ?: return Out.SPEAKER to ""
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val routed = am.getAudioDevicesForAttributes(attrs)
                for (d in routed) {
                    val k = kindOf(d.type) ?: continue
                    return k to d.productName.toString()
                }
            } catch (_: Throwable) {
                // fall through to the connected-device guess
            }
        }
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        outs.firstOrNull { kindOf(it.type) == Out.BLUETOOTH }?.let { return Out.BLUETOOTH to it.productName.toString() }
        outs.firstOrNull { kindOf(it.type) == Out.HEADPHONES }?.let { return Out.HEADPHONES to it.productName.toString() }
        return Out.SPEAKER to ""
    }

    fun updateDevice() {
        val b = deviceButton ?: return
        val (kind, name) = currentOutput()
        when (kind) {
            Out.SPEAKER -> {
                b.setImageResource(R.drawable.ic_hub_speaker)
                b.contentDescription = ctx.getString(R.string.hub_output_phone_speaker)
            }
            Out.BLUETOOTH -> {
                b.setImageResource(R.drawable.ic_hub_bluetooth)
                b.contentDescription = ctx.getString(R.string.hub_output_bluetooth, name)
            }
            Out.HEADPHONES -> {
                b.setImageResource(R.drawable.ic_hub_headphones)
                b.contentDescription = ctx.getString(R.string.hub_output_headphones, name)
            }
        }
        if (Build.VERSION.SDK_INT >= 26) b.tooltipText = b.contentDescription
    }

    // ---- lyrics full screen ----------------------------------------------------------------

    /** Called when the cover/lyrics pager changes page. */
    fun onLyricsPage(lyrics: Boolean) {
        val p = pager ?: return
        val bar = miniBar ?: return
        if (lyrics == lyricsMode) return
        lyricsMode = lyrics
        val lp = p.layoutParams as ConstraintLayout.LayoutParams
        val z = 8 * ctx.resources.displayMetrics.density
        if (lyrics) {
            savedPagerParams = ConstraintLayout.LayoutParams(lp)
            savedPagerBackground = p.background
            lp.topToBottom = ConstraintLayout.LayoutParams.UNSET
            lp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
            lp.bottomToTop = R.id.player_lyrics_mini_bar
            p.layoutParams = lp
            p.setBackgroundColor(MaterialColors.getColor(p, com.google.android.material.R.attr.colorSurface))
            p.isClickable = true
            p.translationZ = z
            bar.translationZ = z
            bar.animate().cancel()
            bar.visibility = View.VISIBLE
            // Lyrics fade up over the controls while the mini player slides in from the bottom.
            p.alpha = 0f; p.scaleX = 0.97f; p.scaleY = 0.97f
            p.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(HubMotion.EMPHASIZED).start()
            bar.alpha = 0f; bar.translationY = 72 * ctx.resources.displayMetrics.density
            bar.animate().alpha(1f).translationY(0f).setStartDelay(60).setDuration(340).setInterpolator(HubMotion.EMPHASIZED).start()
            miniCoverId = null
            miniPlaying = null
            updateMini()
            handler.removeCallbacks(tick)
            handler.post(tick)
        } else {
            savedPagerParams?.let { p.layoutParams = it }
            savedPagerParams = null
            p.background = savedPagerBackground
            p.isClickable = false
            p.translationZ = 0f
            // Cover eases back in; the mini player drops away.
            p.alpha = 0f; p.scaleX = 0.97f; p.scaleY = 0.97f
            p.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(HubMotion.EMPHASIZED).start()
            bar.animate().cancel()
            bar.animate().alpha(0f).translationY(72 * ctx.resources.displayMetrics.density).setStartDelay(0)
                .setDuration(200).withEndAction {
                    bar.visibility = View.GONE
                    bar.translationZ = 0f
                    bar.translationY = 0f
                    bar.alpha = 1f
                }.start()
            handler.removeCallbacks(tick)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!lyricsMode) return
            updateMini()
            handler.postDelayed(this, 500)
        }
    }

    private fun updateMini() {
        val p = player() ?: return
        val md = p.mediaMetadata
        val song = currentSong()
        val title = md.title ?: song?.title ?: ""
        val artist = md.artist ?: song?.artist ?: ""
        if (miniTitle?.text?.toString() != title.toString()) miniTitle?.text = title
        if (miniArtist?.text?.toString() != artist.toString()) miniArtist?.text = artist

        val coverId = song?.coverArtId
        if (coverId != miniCoverId && miniCover != null) {
            miniCoverId = coverId
            CustomGlideRequest.Builder
                .from(ctx, coverId, CustomGlideRequest.ResourceType.Song)
                .build()
                .into(miniCover)
        }

        val playing = p.isPlaying || (p.playWhenReady && p.playbackState == Player.STATE_BUFFERING)
        if (playing != miniPlaying) {
            miniPlaying = playing
            miniPlay?.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        }

        val dur = p.duration
        val pos = p.currentPosition
        val progress = if (dur > 0) ((pos * 1000) / dur).toInt().coerceIn(0, 1000) else 0
        miniProgress?.setProgressCompat(progress, false)
    }
}
