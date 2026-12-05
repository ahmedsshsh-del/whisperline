package com.whisperline.app.service

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.whisperline.app.MainActivity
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

        // Re-schedule the next 15-minute Doze-resilient alarm
        schedule(appContext)

        val runningService = CallServiceHolder.service.value
        if (runningService == null) {
            Log.w(TAG, "onReceive: CallForegroundService not running, attempting restart")
            try {
                val serviceIntent = Intent(appContext, CallForegroundService::class.java)
                ContextCompat.startForegroundService(appContext, serviceIntent)
            } catch (e: Exception) {
                Log.w(TAG, "onReceive: failed to restart CallForegroundService: ${e.message}")
                postTapToResumeNotification(appContext)
            }
        } else {
            Log.d(TAG, "onReceive: verifying relay health on active CallForegroundService")
            runningService.verifyRelayHealth()
        }
    }

    private fun postTapToResumeNotification(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_WATCHDOG,
                "WhisperLine Service Recovery",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Alerts when WhisperLine needs a tap to resume background listening"
            }
            nm.createNotificationChannel(channel)

            val openIntent = PendingIntent.getActivity(
                context,
                REQUEST_CODE_RESUME,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_WATCHDOG)
                .setSmallIcon(android.R.drawable.ic_menu_call)
                .setContentTitle("WhisperLine paused in background")
                .setContentText("Tap to resume listening for incoming calls")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .build()

            nm.notify(NOTIFICATION_ID_RESUME, notification)
        } catch (e: Exception) {
            Log.w(TAG, "postTapToResumeNotification failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "ServiceWatchdogReceiver"
        private const val REQUEST_CODE = 4101
        private const val REQUEST_CODE_RESUME = 4102
        private const val NOTIFICATION_ID_RESUME = 1003
        private const val CHANNEL_WATCHDOG = "whisperline_watchdog"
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
            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS,
                    pi
                )
                Log.d(TAG, "schedule: 15-minute Doze-resilient watchdog alarm scheduled")
            } catch (e: Exception) {
                Log.w(TAG, "schedule: failed to schedule watchdog alarm: ${e.message}")
            }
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
