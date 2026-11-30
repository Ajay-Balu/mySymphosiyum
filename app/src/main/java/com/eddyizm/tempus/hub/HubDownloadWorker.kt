package com.eddyizm.tempus.hub

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.eddyizm.tempus.App
import com.eddyizm.tempus.R
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

/**
 * Follows active Song Drop downloads on the hub and notifies when a song lands in Navidrome
 * (or fails). Runs while downloads are active, then stops; restarts itself if a run times out.
 */
class HubDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!HubConfig.isConfigured()) return Result.success()
        val deadline = System.currentTimeMillis() + 8 * 60_000  // WorkManager allows ~10 min per run
        var failures = 0
        while (System.currentTimeMillis() < deadline) {
            val rows = try {
                HubApi.downloadsBlocking(activeOnly = false).also { failures = 0 }
            } catch (e: Exception) {
                if (++failures >= 5) return Result.retry()
                delay(10_000)
                continue
            }
            HubDownloadNotifier.process(applicationContext, rows)
            if (rows.none { it.isActive }) return Result.success()
            delay(5_000)
        }
        enqueue(applicationContext, delayed = true)
        return Result.success()
    }

    companion object {
        private const val WORK = "hub-download-watch"

        @JvmStatic
        fun enqueue(context: Context, delayed: Boolean = false) {
            val req = OneTimeWorkRequestBuilder<HubDownloadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .apply { if (delayed) setInitialDelay(5, TimeUnit.SECONDS) }
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK, if (delayed) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP, req)
        }
    }
}

/** Posts one notification per download that became available/failed since it was started. */
object HubDownloadNotifier {
    private const val CHANNEL = "hub_downloads"
    private const val KEY_SEEN = "hub_downloads_notified"

    /** Download ids the app started and still has to report on. */
    private const val KEY_WATCH = "hub_downloads_watch"

    private val prefs get() = App.getInstance().preferences

    @JvmStatic
    fun watch(id: Long) {
        val set = prefs.getStringSet(KEY_WATCH, emptySet())!!.toMutableSet()
        set.add(id.toString())
        prefs.edit().putStringSet(KEY_WATCH, set).apply()
    }

    fun process(context: Context, rows: List<HubDownload>) {
        val watch = prefs.getStringSet(KEY_WATCH, emptySet())!!.toMutableSet()
        if (watch.isEmpty()) return
        val seen = prefs.getStringSet(KEY_SEEN, emptySet())!!.toMutableSet()
        var changed = false
        for (r in rows) {
            val key = r.id.toString()
            if (key !in watch || r.isActive || key in seen) continue
            notify(context, r)
            seen.add(key)
            watch.remove(key)
            changed = true
        }
        if (changed) {
            prefs.edit()
                .putStringSet(KEY_WATCH, watch)
                .putStringSet(KEY_SEEN, seen.toList().takeLast(300).toSet())
                .apply()
        }
    }

    private fun notify(context: Context, r: HubDownload) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = NotificationManagerCompat.from(context)
        if (Build.VERSION.SDK_INT >= 26) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.hub_downloads_channel), NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, HubDownloadsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val ok = r.status == "available"
        val title = context.getString(if (ok) R.string.hub_download_ready else R.string.hub_download_failed)
        val text = listOfNotNull(r.title, r.artist?.takeIf { it.isNotBlank() }).joinToString(" · ")
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(if (ok) R.drawable.ic_check_circle else R.drawable.ic_error)
            .setContentTitle(title)
            .setContentText(if (ok) text else "$text — ${r.error ?: ""}")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(9100 + (r.id % 1000).toInt(), n)
        } catch (e: SecurityException) {
            // notification permission revoked meanwhile
        }
    }
}
