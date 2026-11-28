package net.activitywatch.android.watcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.activitywatch.android.RustInterface
import org.json.JSONObject
import org.threeten.bp.Instant

class PowerStateWatcher(
    private val appContext: Context,
    private val rustProvider: () -> RustInterface?
) : BroadcastReceiver() {

    companion object {
        private const val TAG = "PowerStateWatcher"
        const val POWER_BUCKET_ID = "aw-watcher-android-power"
        const val POWER_BUCKET_TYPE = "os.power.charging"
        const val TRIGGER_BUCKET_ID = "aw-watcher-android-triggers"
        const val TRIGGER_BUCKET_TYPE = "os.notification.pickup"

        @JvmStatic
        fun intentFilter(): IntentFilter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
    }

    private val bucketsCreated = AtomicBoolean(false)
    private val bucketInitLock = Any()

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val eventName = when (action) {
            Intent.ACTION_POWER_CONNECTED -> "power_connected"
            Intent.ACTION_POWER_DISCONNECTED -> "power_disconnected"
            Intent.ACTION_SCREEN_ON -> "screen_on"
            Intent.ACTION_SCREEN_OFF -> "screen_off"
            Intent.ACTION_USER_PRESENT -> "user_present"
            else -> return
        }

        val batteryStatus = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = if (level >= 0 && scale > 0) {
            ((level * 100) / scale).coerceIn(0, 100)
        } else {
            0
        }
        val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val ri = rustProvider() ?: return@launch
                ensureBuckets(ri)

                val powerData = JSONObject().apply {
                    put("event", eventName)
                    put("charging", charging)
                    put("battery_pct", batteryPct)
                }
                ri.insertEvent(POWER_BUCKET_ID, Instant.now(), 0.0, powerData)

                if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                    val consumed = NotificationTriggerTracker.consumeRecentTrigger()
                    if (consumed != null) {
                        val (trigger, delayMs) = consumed
                        val triggerData = JSONObject().apply {
                            put("event", "notification_pickup")
                            put("trigger_app", trigger.appName)
                            put("trigger_package", trigger.packageName)
                            put("delay_ms", delayMs)
                            put("screen_action", eventName)
                        }
                        ri.insertEvent(TRIGGER_BUCKET_ID, Instant.now(), 0.0, triggerData)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to record power/trigger event for $eventName", e)
            } finally {
                pendingResult?.finish()
            }
        }
    }

    private fun ensureBuckets(ri: RustInterface) {
        if (bucketsCreated.get()) return
        synchronized(bucketInitLock) {
            if (bucketsCreated.get()) return
            ri.createBucketsHelper(
                mapOf(
                    POWER_BUCKET_ID to POWER_BUCKET_TYPE,
                    TRIGGER_BUCKET_ID to TRIGGER_BUCKET_TYPE
                ),
                "aw-android-custom"
            )
            bucketsCreated.set(true)
        }
    }
}
