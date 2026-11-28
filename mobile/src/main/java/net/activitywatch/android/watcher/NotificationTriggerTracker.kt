package net.activitywatch.android.watcher

import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.StatusBarNotification

data class NotificationTrigger(
    val packageName: String,
    val appName: String,
    val timestampMs: Long
)

object NotificationTriggerTracker {
    @Volatile
    private var lastNotification: NotificationTrigger? = null

    private val lock = Any()

    fun recordNotification(context: Context, sbn: StatusBarNotification?) {
        if (sbn == null || sbn.isOngoing) return
        val pkg: String? = sbn.packageName
        if (pkg.isNullOrBlank()) return
        if (pkg == context.packageName || pkg == "android" || pkg == "com.android.systemui") {
            return
        }

        val appName = try {
            val pm = context.packageManager
            pm.getApplicationLabel(
                pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA)
            ).toString().ifBlank { pkg }
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        } catch (e: Exception) {
            pkg
        }

        val trigger = NotificationTrigger(
            packageName = pkg,
            appName = appName,
            timestampMs = System.currentTimeMillis()
        )
        synchronized(lock) {
            lastNotification = trigger
        }
    }

    fun consumeRecentTrigger(
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = 15_000L
    ): Pair<NotificationTrigger, Long>? {
        synchronized(lock) {
            val trigger = lastNotification ?: return null
            val delayMs = nowMs - trigger.timestampMs
            if (delayMs in 0..windowMs) {
                lastNotification = null
                return Pair(trigger, delayMs)
            }
            return null
        }
    }
}
