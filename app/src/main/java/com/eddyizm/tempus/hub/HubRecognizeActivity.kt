package com.eddyizm.tempus.hub

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.eddyizm.tempus.R
import com.eddyizm.tempus.helper.ThemeHelper
import com.eddyizm.tempus.navigation.setUpEdgeToEdge
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** "What's this song?": records ~10 s from the mic and asks the hub (ShazamIO -> AcoustID -> AudD). */
class HubRecognizeActivity : AppCompatActivity() {
    companion object {
        private const val SECONDS = 10
    }

    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var ring: CircularProgressIndicator
    private lateinit var button: MaterialButton
    private var recorder: MediaRecorder? = null
    private var running = false

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) listen() else status.setText(R.string.hub_recognize_need_mic)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.enableThemeSwitch(this)
        setUpEdgeToEdge()
        super.onCreate(savedInstanceState)
        HubMotion.screenTransitions(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(MaterialToolbar(this).apply {
            setTitle(R.string.hub_recognize_title)
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { finish() }
        })
        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        ring = CircularProgressIndicator(this).apply {
            isIndeterminate = false; max = SECONDS * 10; indicatorSize = dp(180); trackThickness = dp(8); progress = 0
        }
        center.addView(ring)
        button = MaterialButton(this).apply {
            setText(R.string.hub_recognize_start)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(24) }
            setOnClickListener { start() }
        }
        center.addView(button)
        status = TextView(this).apply {
            setText(R.string.hub_recognize_hint); gravity = Gravity.CENTER; setPadding(0, dp(20), 0, 0)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
        }
        detail = TextView(this).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        }
        center.addView(status)
        center.addView(detail)
        root.addView(center, LinearLayout.LayoutParams(-1, -1))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        start()
    }

    override fun onStop() {
        stopRecorder()
        super.onStop()
    }

    private fun start() {
        if (running) return
        if (!HubConfig.isConfigured()) {
            status.setText(R.string.hub_not_configured); return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askMic.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            listen()
        }
    }

    /** Material refuses to switch modes while the indicator is visible. */
    private fun setSpinning(on: Boolean) {
        if (ring.isIndeterminate == on) return
        ring.visibility = View.INVISIBLE
        ring.isIndeterminate = on
        ring.visibility = View.VISIBLE
    }

    private fun stopRecorder() {
        try {
            recorder?.stop()
        } catch (e: Exception) {
            // nothing recorded yet
        }
        recorder?.release()
        recorder = null
    }

    @Suppress("DEPRECATION")
    private fun listen() {
        running = true
        button.visibility = View.INVISIBLE
        detail.text = ""
        val file = File(cacheDir, "hub_clip.m4a")
        try {
            recorder = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(44_100)
                setAudioEncodingBitRate(128_000)
                setAudioChannels(1)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
        } catch (e: Exception) {
            running = false
            status.text = getString(R.string.hub_recognize_failed, e.message ?: "")
            button.visibility = View.VISIBLE
            return
        }
        status.setText(R.string.hub_recognize_listening)
        lifecycleScope.launch {
            for (i in 0..SECONDS * 10) {
                ring.progress = i
                delay(100)
            }
            stopRecorder()
            status.setText(R.string.hub_recognize_identifying)
            setSpinning(true)
            try {
                val r = withContext(Dispatchers.IO) { HubApi.recognizeBlocking(file) }
                setSpinning(false)
                if (r.match != null) {
                    HubResultsActivity.pendingRecognition = r
                    HubResultsActivity.start(this@HubRecognizeActivity, HubResultsActivity.MODE_RECOGNIZED, null, r.match.title)
                    finish()
                    return@launch
                }
                status.setText(R.string.hub_recognize_no_match)
                detail.text = r.tried.orEmpty().joinToString(" · ")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setSpinning(false)
                if (HubIdentifyQueue.isOffline(e)) {
                    // Hub unreachable: keep the clip and identify it once the hub is back.
                    val kept = withContext(Dispatchers.IO) { HubIdentifyQueue.keepForLater(applicationContext, file) }
                    status.setText(if (kept) R.string.hub_identify_saved_title else R.string.hub_identify_queue_full_title)
                    detail.text = if (kept) getString(R.string.hub_identify_saved_detail)
                    else getString(R.string.hub_identify_queue_full, HubIdentifyQueue.MAX_QUEUE)
                } else {
                    status.text = getString(R.string.hub_recognize_failed, e.message ?: "")
                }
            }
            ring.progress = 0
            running = false
            button.setText(R.string.hub_recognize_again)
            button.visibility = View.VISIBLE
        }
    }
}
