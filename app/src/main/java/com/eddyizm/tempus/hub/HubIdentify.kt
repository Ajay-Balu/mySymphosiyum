package com.eddyizm.tempus.hub

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.eddyizm.tempus.R
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Song identification that works without opening the app:
 * home-screen widget → [HubIdentifyService] records 10 s → hub recognises it → notification.
 * When the hub can't be reached the clip is kept (up to [MAX_QUEUE]) and [HubIdentifyWorker]
 * sends the clips one by one, oldest first, once the hub is reachable again.
 */
object HubIdentifyQueue {
    const val MAX_QUEUE = 10
    private const val TAG = "HubIdentify"
    private const val CHANNEL = "hub_identify"
    private const val NOTE_LISTENING = 9300
    private const val NOTE_STATUS = 9301
    private const val NOTE_RESULT_BASE = 9310

    enum class Outcome { DONE, OFFLINE }

    fun dir(ctx: Context) = File(ctx.filesDir, "hub_identify_queue").apply { mkdirs() }

    /** Clips waiting for the hub, oldest first. */
    @JvmStatic
    fun pending(ctx: Context): List<File> =
        dir(ctx).listFiles { f -> f.name.endsWith(".m4a") }.orEmpty().sortedBy { it.name }

    @JvmStatic
    fun pendingCount(ctx: Context) = pending(ctx).size

    /** Network trouble or a hub that is down (proxy 502-504) means "try later"; anything else is final. */
    @JvmStatic
    fun isOffline(e: Exception) = when (e) {
        is HubException -> e.code in listOf(502, 503, 504)
        is IOException -> true
        else -> false
    }

    /** Identify one clip; notifies the result. The clip is deleted unless the hub was unreachable. */
    fun process(ctx: Context, clip: File): Outcome {
        val rec = try {
            HubApi.recognizeBlocking(clip)
        } catch (e: Exception) {
            if (isOffline(e)) return Outcome.OFFLINE
            Log.w(TAG, "recognition failed", e)
            notifyText(ctx, NOTE_RESULT_BASE + (clip.name.hashCode() and 0x3f),
                ctx.getString(R.string.hub_identify_failed_title), e.message ?: "", clipTime(clip))
            clip.delete()
            return Outcome.DONE
        }
        notifyResult(ctx, rec, clip)
        clip.delete()
        return Outcome.DONE
    }

    /** A fresh recording from the widget: identify now, or keep it for later. */
    fun handleNew(ctx: Context, recording: File) {
        when (process(ctx, recording)) {
            Outcome.DONE -> Unit
            Outcome.OFFLINE -> {
                val waiting = pendingCount(ctx)
                if (waiting >= MAX_QUEUE) {
                    recording.delete()
                    notifyText(ctx, NOTE_STATUS, ctx.getString(R.string.hub_identify_queue_full_title),
                        ctx.getString(R.string.hub_identify_queue_full, MAX_QUEUE), null)
                } else {
                    val kept = File(dir(ctx), recording.name.replace(".rec", ".m4a"))
                    recording.renameTo(kept)
                    notifyText(ctx, NOTE_STATUS, ctx.getString(R.string.hub_identify_saved_title),
                        ctx.resources.getQuantityString(R.plurals.hub_identify_waiting, waiting + 1, waiting + 1), null)
                    HubIdentifyWorker.enqueue(ctx)
                }
            }
        }
        HubIdentifyWidget.updateAll(ctx)
    }

    /** Keep a clip recorded in the app for later. Returns false when [MAX_QUEUE] clips already wait. */
    @JvmStatic
    fun keepForLater(ctx: Context, clip: File): Boolean {
        if (pendingCount(ctx) >= MAX_QUEUE) return false
        val kept = File(dir(ctx), "clip_${System.currentTimeMillis()}.m4a")
        clip.copyTo(kept, overwrite = true)
        HubIdentifyWorker.enqueue(ctx)
        HubIdentifyWidget.updateAll(ctx)
        return true
    }

    private fun clipTime(clip: File): String? {
        val ts = clip.name.substringAfter("clip_").substringBefore(".").toLongOrNull() ?: return null
        return ctxTime(ts)
    }

    private fun ctxTime(ts: Long): String =
        java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(ts))

    // ------------------------------------------------------------ notifications
    fun channel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, ctx.getString(R.string.hub_identify_channel), NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    fun listeningNotification(ctx: Context) = NotificationCompat.Builder(ctx, CHANNEL)
        .setSmallIcon(R.drawable.ic_hub_mic)
        .setContentTitle(ctx.getString(R.string.hub_identify_listening))
        .setContentText(ctx.getString(R.string.hub_identify_listening_detail))
        .setOngoing(true)
        .setSilent(true)
        .build()

    const val LISTENING_ID = NOTE_LISTENING

    private fun canNotify(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun notifyText(ctx: Context, id: Int, title: String, text: String, sub: String?, open: PendingIntent? = null) {
        if (!canNotify(ctx)) return
        channel(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_hub_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSubText(sub)
            .setAutoCancel(true)
            .apply { if (open != null) setContentIntent(open) }
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(id, n)
        } catch (e: SecurityException) {
            // permission revoked meanwhile
        }
    }

    private fun notifyResult(ctx: Context, rec: RecognizeResult, clip: File) {
        if (!canNotify(ctx)) return
        channel(ctx)
        val id = NOTE_RESULT_BASE + (clip.name.hashCode() and 0x3f)
        val when_ = clipTime(clip)
        val m = rec.match
        if (m == null) {
            notifyText(ctx, id, ctx.getString(R.string.hub_identify_no_match_title),
                rec.tried.orEmpty().joinToString(" · ").ifEmpty { ctx.getString(R.string.hub_recognize_no_match) }, when_)
            return
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(ctx, id, HubResultsActivity.recognizedIntent(ctx, rec, false), flags)
        val title = listOfNotNull(m.title, m.artist?.takeIf { it.isNotBlank() }).joinToString(" — ")
        val inLibrary = rec.library.isNotEmpty()
        val b = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_hub_mic)
            .setContentTitle(title)
            .setContentText(ctx.getString(if (inLibrary) R.string.hub_identify_in_library else R.string.hub_identify_not_in_library))
            .setSubText(listOfNotNull(when_, rec.engine).joinToString(" · "))
            .setContentIntent(open)
            .setAutoCancel(true)
        if (inLibrary) {
            val play = PendingIntent.getActivity(ctx, id + 1000, HubResultsActivity.recognizedIntent(ctx, rec, true), flags)
            b.addAction(R.drawable.ic_play, ctx.getString(R.string.hub_play), play)
        } else {
            rec.catalog.firstOrNull { it.state == "new" || it.state == "failed" }?.let { item ->
                val dl = PendingIntent.getBroadcast(ctx, id + 2000,
                    Intent(ctx, HubIdentifyActionReceiver::class.java)
                        .setAction(HubIdentifyActionReceiver.ACTION_DOWNLOAD)
                        .putExtra(HubIdentifyActionReceiver.EXTRA_ITEM, Gson().toJson(item))
                        .putExtra(HubIdentifyActionReceiver.EXTRA_NOTE, id), flags)
                b.addAction(R.drawable.ic_download, ctx.getString(R.string.hub_download), dl)
            }
        }
        try {
            NotificationManagerCompat.from(ctx).notify(id, b.build())
        } catch (e: SecurityException) {
            // permission revoked meanwhile
        }
    }
}

/** Records 10 seconds from the microphone (started from the widget) and hands the clip to the queue. */
class HubIdentifyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var recorder: MediaRecorder? = null
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        HubIdentifyQueue.channel(this)
        try {
            ServiceCompat.startForeground(this, HubIdentifyQueue.LISTENING_ID, HubIdentifyQueue.listeningNotification(this),
                if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        } catch (e: Exception) {
            Log.w("HubIdentify", "cannot start microphone service", e)
            openAppInstead()
            stopSelf()
            return START_NOT_STICKY
        }
        if (busy) return START_NOT_STICKY
        if (!HubConfig.isConfigured()) {
            HubIdentifyQueue.notifyText(this, 9301, getString(R.string.hub_identify_failed_title), getString(R.string.hub_not_configured), null)
            finish(); return START_NOT_STICKY
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            openAppInstead()
            finish(); return START_NOT_STICKY
        }
        busy = true
        record()
        return START_NOT_STICKY
    }

    /** Without microphone permission (or when Android refuses the service) the in-app screen asks for it. */
    private fun openAppInstead() {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, HubRecognizeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        HubIdentifyQueue.notifyText(this, 9301, getString(R.string.hub_identify_failed_title),
            getString(R.string.hub_identify_need_app), null, open)
    }

    @Suppress("DEPRECATION")
    private fun record() {
        val file = File(HubIdentifyQueue.dir(this), "clip_${System.currentTimeMillis()}.rec")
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
            Log.w("HubIdentify", "recorder", e)
            file.delete()
            HubIdentifyQueue.notifyText(this, 9301, getString(R.string.hub_identify_failed_title), e.message ?: "", null)
            finish(); return
        }
        HubIdentifyWidget.updateAll(this, listening = true)
        scope.launch {
            delay(10_000)
            stopRecorder()
            HubIdentifyWidget.updateAll(this@HubIdentifyService, identifying = true)
            withContext(Dispatchers.IO) { HubIdentifyQueue.handleNew(applicationContext, file) }
            finish()
        }
    }

    private fun stopRecorder() {
        try { recorder?.stop() } catch (_: Exception) { }
        recorder?.release()
        recorder = null
    }

    private fun finish() {
        busy = false
        HubIdentifyWidget.updateAll(this)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopRecorder()
        scope.cancel()
        super.onDestroy()
    }
}

/** Sends saved clips to the hub one by one once it can be reached. */
class HubIdentifyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!HubConfig.isConfigured()) return Result.success()
        for (clip in HubIdentifyQueue.pending(applicationContext)) {
            val outcome = HubIdentifyQueue.process(applicationContext, clip)
            HubIdentifyWidget.updateAll(applicationContext)
            if (outcome == HubIdentifyQueue.Outcome.OFFLINE) return Result.retry()
        }
        return Result.success()
    }

    companion object {
        private const val WORK = "hub-identify-queue"

        @JvmStatic
        fun enqueue(context: Context) {
            val req = OneTimeWorkRequestBuilder<HubIdentifyWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, req)
        }
    }
}

/** "Download" button on a result notification. */
class HubIdentifyActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_DOWNLOAD = "com.ajay.mysymphosiyum.hub.IDENTIFY_DOWNLOAD"
        const val EXTRA_ITEM = "item"
        const val EXTRA_NOTE = "note"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DOWNLOAD) return
        val item = runCatching { Gson().fromJson(intent.getStringExtra(EXTRA_ITEM), CatalogItem::class.java) }.getOrNull() ?: return
        val note = intent.getIntExtra(EXTRA_NOTE, 0)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val d = HubApi.startDownloadBlocking(item)
                HubDownloadNotifier.watch(d.id)
                HubDownloadWorker.enqueue(context.applicationContext)
                NotificationManagerCompat.from(context).cancel(note)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, context.getString(R.string.hub_download_started, item.title), android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, e.message ?: context.getString(R.string.hub_error), android.widget.Toast.LENGTH_LONG).show()
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/** Home-screen widget: one tap identifies the song playing around you. */
class HubIdentifyWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context, manager, ids, listening = false, identifying = false)
        if (HubIdentifyQueue.pendingCount(context) > 0) HubIdentifyWorker.enqueue(context)
    }

    companion object {
        @JvmStatic
        @JvmOverloads
        fun updateAll(context: Context, listening: Boolean = false, identifying: Boolean = false) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, HubIdentifyWidget::class.java))
            if (ids.isNotEmpty()) render(context, manager, ids, listening, identifying)
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray, listening: Boolean, identifying: Boolean) {
            val waiting = HubIdentifyQueue.pendingCount(context)
            val status = when {
                listening -> context.getString(R.string.hub_identify_listening)
                identifying -> context.getString(R.string.hub_recognize_identifying)
                waiting > 0 -> context.resources.getQuantityString(R.plurals.hub_identify_waiting, waiting, waiting)
                else -> context.getString(R.string.hub_identify_widget_hint)
            }
            val svc = Intent(context, HubIdentifyService::class.java)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val tap = if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(context, 0, svc, flags)
            else PendingIntent.getService(context, 0, svc, flags)
            for (id in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_hub_identify)
                views.setTextViewText(R.id.hub_widget_status, status)
                views.setImageViewResource(R.id.hub_widget_icon, if (listening) R.drawable.ic_hub_mic_active else R.drawable.ic_hub_mic)
                views.setOnClickPendingIntent(R.id.hub_widget_root, tap)
                manager.updateAppWidget(id, views)
            }
        }
    }
}
