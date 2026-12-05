package com.whisperline.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.whisperline.app.crypto.IdentityManager

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val paired = try {
            IdentityManager(context.applicationContext).getPairedPeer() != null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read paired peer on $action: ${e.message}")
            false
        }
        if (!paired) {
            Log.d(TAG, "onReceive($action): no paired peer, skipping service start")
            return
        }
        Log.d(TAG, "onReceive($action): paired peer present, starting CallForegroundService")
        ServiceWatchdogReceiver.schedule(context.applicationContext)
        try {
            val serviceIntent = Intent(context.applicationContext, CallForegroundService::class.java)
            ContextCompat.startForegroundService(context.applicationContext, serviceIntent)
        } catch (e: Exception) {
            Log.w(TAG, "onReceive($action): failed to start CallForegroundService: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
