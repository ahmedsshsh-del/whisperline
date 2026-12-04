package com.whisperline.app.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.whisperline.app.crypto.IdentityManager

class ServiceWatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val appContext = context.applicationContext
        val paired = try {
            IdentityManager(appContext).getPairedPeer() != null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read paired peer in watchdog: ${e.message}")
            false
        }
        if (!paired) {
            Log.d(TAG, "onReceive: no paired peer, cancelling watchdog alarm")
            cancel(appContext)
            return
        }

        val runningService = CallServiceHolder.service.value
        if (runningService == null) {
            Log.w(TAG, "onReceive: CallForegroundService not running, attempting restart")
            try {
                val serviceIntent = Intent(appContext, CallForegroundService::class.java)
                ContextCompat.startForegroundService(appContext, serviceIntent)
            } catch (e: Exception) {
                Log.w(TAG, "onReceive: failed to restart CallForegroundService: ${e.message}")
            }
        } else {
            Log.d(TAG, "onReceive: verifying relay health on active CallForegroundService")
            runningService.verifyRelayHealth()
        }
    }

    companion object {
        private const val TAG = "ServiceWatchdogReceiver"
        private const val REQUEST_CODE = 4101
        private const val WATCHDOG_INTERVAL_MS = AlarmManager.INTERVAL_FIFTEEN_MINUTES

        fun schedule(context: Context) {
            val appContext = context.applicationContext
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = PendingIntent.getBroadcast(
                appContext,
                REQUEST_CODE,
                Intent(appContext, ServiceWatchdogReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS,
                WATCHDOG_INTERVAL_MS,
                pi
            )
            Log.d(TAG, "schedule: 15-minute watchdog alarm scheduled")
        }

        fun cancel(context: Context) {
            val appContext = context.applicationContext
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = PendingIntent.getBroadcast(
                appContext,
                REQUEST_CODE,
                Intent(appContext, ServiceWatchdogReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                alarmManager.cancel(pi)
                pi.cancel()
                Log.d(TAG, "cancel: watchdog alarm cancelled")
            }
        }
    }
}
