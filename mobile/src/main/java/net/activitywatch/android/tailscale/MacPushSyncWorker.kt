package net.activitywatch.android.tailscale

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.activitywatch.android.MainActivity
import net.activitywatch.android.R
import net.activitywatch.android.ServerPort
import net.activitywatch.android.ensureDashboardApiKey
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.concurrent.TimeUnit

private const val TAG = "MacPushSyncWorker"
private const val CONNECT_TIMEOUT_MS = 3_000
private const val READ_TIMEOUT_MS = 30_000
private const val SYNC_PREFS = "aw_custom_sync"
private const val KEY_LAST_SYNC_MS = "last_successful_sync_ms"
private const val REMINDER_CHANNEL_ID = "aw_sync_reminder_channel"
private const val REMINDER_NOTIFICATION_ID = 5606

class MacPushSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val (ok, message) = withContext(Dispatchers.IO) {
            pushNow(applicationContext)
        }
        return if (ok) {
            Log.i(TAG, "Push sync succeeded: $message")
            Result.success()
        } else {
            Log.w(TAG, "Push sync failed, scheduling retry: $message")
            Result.retry()
        }
    }

    companion object {
        const val WORK_NAME = "MacPushSyncWorker"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresCharging(true)
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()
            val request = PeriodicWorkRequestBuilder<MacPushSyncWorker>(2, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            SyncReminderWorker.schedule(context)
            MorningSyncWorker.schedule(context)
        }

        fun getLastSyncMs(context: Context): Long =
            context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_SYNC_MS, 0L)

        private fun markSyncedNow(context: Context) {
            context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis())
                .apply()
        }

        fun pushNow(context: Context): Pair<Boolean, String> {
            return try {
                val exportBytes = fetchLocalExport(context)
                val errors = mutableListOf<String>()
                for (url in TailscaleConfig.MAC_IMPORT_URLS) {
                    try {
                        val (ok, msg) = postExportToUrl(url, exportBytes)
                        if (ok) {
                            markSyncedNow(context)
                            return true to "$url -> $msg"
                        }
                        errors.add("$url -> $msg")
                    } catch (e: Exception) {
                        errors.add("$url -> ${e.message ?: e::class.java.simpleName}")
                    }
                }
                false to errors.joinToString(" | ")
            } catch (e: Exception) {
                false to (e.message ?: e::class.java.simpleName)
            }
        }

        private fun fetchLocalExport(context: Context): ByteArray {
            val exportUrl = "http://127.0.0.1:${ServerPort.value}/api/0/export"
            val apiKey = ensureDashboardApiKey(context)
            val conn = (URL(exportUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                if (apiKey.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $apiKey")
                }
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    val errText = readResponseBody(conn, code)
                    throw IOException("Local export failed with HTTP $code: $errText")
                }
                return conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }

        private fun postExportToUrl(targetUrl: String, exportBytes: ByteArray): Pair<Boolean, String> {
            val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setFixedLengthStreamingMode(exportBytes.size)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer ${TailscaleConfig.DEFAULT_TOKEN}")
            }
            try {
                conn.outputStream.use { out ->
                    out.write(exportBytes)
                    out.flush()
                }
                val code = conn.responseCode
                val resp = readResponseBody(conn, code)
                return (code in 200..299) to "HTTP $code: $resp"
            } finally {
                conn.disconnect()
            }
        }

        private fun readResponseBody(conn: HttpURLConnection, code: Int): String {
            return try {
                val stream = if (code in 200..399) {
                    conn.inputStream
                } else {
                    conn.errorStream ?: conn.inputStream
                }
                stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            } catch (_: IOException) {
                ""
            }
        }
    }
}

class SyncReminderWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // First try one opportunistic sync right now (e.g. at 23:15 over Wi-Fi)
        val (syncedNow, _) = withContext(Dispatchers.IO) {
            MacPushSyncWorker.pushNow(applicationContext)
        }
        if (syncedNow) {
            return Result.success()
        }

        val lastSync = MacPushSyncWorker.getLastSyncMs(applicationContext)
        if (!syncedAfterToday2300(lastSync)) {
            showMissedSyncNotification(applicationContext)
        }
        return Result.success()
    }

    private fun syncedAfterToday2300(lastSyncMs: Long): Boolean {
        if (lastSyncMs <= 0L) return false
        val cutoff = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return lastSyncMs >= cutoff
    }

    private fun showMissedSyncNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                REMINDER_CHANNEL_ID,
                "Sync Reminders",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
        }
        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val syncNowIntent = PendingIntent.getService(
            context,
            5607,
            Intent(context, net.activitywatch.android.BackgroundService::class.java).apply {
                action = net.activitywatch.android.BackgroundService.ACTION_PUSH_SYNC_NOW
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle("ActivityWatch Sync Bekliyor")
            .setContentText("23:00 sonrası veri PC'ye aktarılmadı. Dokun veya şimdi gönder.")
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stat_notification, "Şimdi Sync Et", syncNowIntent)
            .setAutoCancel(true)
            .build()
        nm.notify(REMINDER_NOTIFICATION_ID, notif)
    }

    companion object {
        const val WORK_NAME = "SyncReminderWorker"

        fun schedule(context: Context) {
            val now = Calendar.getInstance()
            val target = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 23)
                set(Calendar.MINUTE, 15)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (before(now)) add(Calendar.DAY_OF_YEAR, 1)
            }
            val initialDelayMs = target.timeInMillis - now.timeInMillis
            val request = PeriodicWorkRequestBuilder<SyncReminderWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}


class MorningSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val (ok, _) = withContext(Dispatchers.IO) {
            MacPushSyncWorker.pushNow(applicationContext)
        }
        return if (ok) Result.success() else Result.retry()
    }

    companion object {
        const val WORK_NAME = "MorningSyncWorker"

        fun schedule(context: Context) {
            val now = Calendar.getInstance()
            val target = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 8)
                set(Calendar.MINUTE, 30)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (before(now)) add(Calendar.DAY_OF_YEAR, 1)
            }
            val initialDelayMs = target.timeInMillis - now.timeInMillis
            val request = PeriodicWorkRequestBuilder<MorningSyncWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
