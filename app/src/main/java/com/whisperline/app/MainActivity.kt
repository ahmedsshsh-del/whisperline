package com.whisperline.app

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.whisperline.app.network.CallConnectionState
import com.whisperline.app.service.CallForegroundService
import com.whisperline.app.service.CallServiceHolder
import com.whisperline.app.ui.CallScreen
import com.whisperline.app.ui.HomeScreen
import com.whisperline.app.ui.QrPairScreen
import com.whisperline.app.ui.theme.WhisperLineTheme

private enum class WhisperRoute {
    HOME,
    QR_PAIR
}

class MainActivity : ComponentActivity() {

    private var boundService: CallForegroundService? = null
    private var isBound = false
    private var pendingAcceptCall = false
    private var needsFullScreenIntentPermission by mutableStateOf(false)
    private var needsOverlayPermission by mutableStateOf(false)
    private var needsBatteryOptimizationExemption by mutableStateOf(false)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CallForegroundService.LocalBinder ?: return
            boundService = binder.getService()
            isBound = true
            if (pendingAcceptCall) {
                pendingAcceptCall = false
                boundService?.acceptIncomingCall()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            isBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val isIncoming = intent?.getBooleanExtra("incoming_call", false) == true
        val acceptFromIntent = intent?.getBooleanExtra("accept_call", false) == true
        applyLockscreenFlags(isRingingIn = isIncoming, inCall = isIncoming || acceptFromIntent)
        enableEdgeToEdge()
        requestRequiredPermissions()
        updateFullScreenIntentStatus()
        updateOverlayPermissionStatus()
        updateBatteryOptimizationStatus()
        startAndBindCallService()
        if (acceptFromIntent) {
            intent?.removeExtra("accept_call")
            val svc = boundService ?: CallServiceHolder.service.value
            if (svc != null) {
                svc.acceptIncomingCall()
            } else {
                pendingAcceptCall = true
            }
        }

        setContent {
            WhisperLineTheme {
                val serviceRef by CallServiceHolder.service.collectAsState()
                val uiState by CallServiceHolder.uiState.collectAsState()
                var currentRoute by remember { mutableStateOf(WhisperRoute.HOME) }

                val activeService = boundService ?: serviceRef
                val inCall = uiState.callState != CallConnectionState.IDLE &&
                    uiState.callState != CallConnectionState.ENDED

                LaunchedEffect(uiState.callState) {
                    val isRingingIn = uiState.callState == CallConnectionState.RINGING_IN
                    applyLockscreenFlags(isRingingIn = isRingingIn, inCall = inCall)
                }

                if (inCall) {
                    CallScreen(
                        state = uiState,
                        onToggleMute = { activeService?.toggleMute() },
                        onToggleSpeaker = { activeService?.toggleSpeaker() },
                        onToggleNoiseSuppression = { activeService?.toggleNoiseSuppression() },
                        onAcceptCall = { activeService?.acceptIncomingCall() },
                        onRejectCall = { activeService?.rejectIncomingCall() },
                        onHangup = { activeService?.hangup() }
                    )
                } else {
                    when (currentRoute) {
                        WhisperRoute.HOME -> {
                            HomeScreen(
                                state = uiState,
                                needsFullScreenIntentPermission = needsFullScreenIntentPermission,
                                onOpenFullScreenIntentSettings = { openFullScreenIntentSettings() },
                                needsOverlayPermission = needsOverlayPermission,
                                onOpenOverlaySettings = { openOverlayPermissionSettings() },
                                needsBatteryOptimizationExemption = needsBatteryOptimizationExemption,
                                onRequestBatteryOptimizationExemption = { requestBatteryOptimizationExemption() },
                                onOpenQrPair = { currentRoute = WhisperRoute.QR_PAIR },
                                onUnpair = { activeService?.unpair() },
                                onRefreshPresence = { activeService?.refreshPresence(forceFull = true) },
                                onStartCall = { activeService?.startCall() },
                                onGenerateManualInvite = { activeService?.generateManualInvite() },
                                onStartManualCall = { token ->
                                    activeService?.startCallWithManualToken(token)
                                },
                                onSaveRelayAddress = { addr ->
                                    activeService?.updateRelayAddress(addr)
                                },
                                onRenamePartner = { newName ->
                                    activeService?.updatePeerName(newName)
                                },
                                onClearCallLog = { activeService?.clearCallLog() },
                                onDismissError = { activeService?.clearError() }
                            )
                        }

                        WhisperRoute.QR_PAIR -> {
                            QrPairScreen(
                                myQrPayload = uiState.myQrPayload,
                                onQrScanned = { qrText ->
                                    val paired = activeService?.pairWithQr(qrText) == true
                                    if (paired) {
                                        currentRoute = WhisperRoute.HOME
                                    }
                                    paired
                                },
                                onRequestCameraPermission = {
                                    permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                                },
                                onBack = { currentRoute = WhisperRoute.HOME }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateFullScreenIntentStatus()
        updateOverlayPermissionStatus()
        updateBatteryOptimizationStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val isIncoming = intent.getBooleanExtra("incoming_call", false)
        val acceptFromIntent = intent.getBooleanExtra("accept_call", false)
        if (isIncoming || acceptFromIntent) {
            Log.d("MainActivity", "onNewIntent: launched for incoming=$isIncoming accept=$acceptFromIntent")
            applyLockscreenFlags(isRingingIn = isIncoming, inCall = true)
        }
        if (acceptFromIntent) {
            intent.removeExtra("accept_call")
            val svc = boundService ?: CallServiceHolder.service.value
            if (svc != null) {
                svc.acceptIncomingCall()
            } else {
                pendingAcceptCall = true
            }
        }
    }

    private fun applyLockscreenFlags(isRingingIn: Boolean, inCall: Boolean) {
        val showOverLock = isRingingIn || inCall
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(showOverLock)
            setTurnScreenOn(isRingingIn)
        }
        @Suppress("DEPRECATION")
        if (showOverLock) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        @Suppress("DEPRECATION")
        if (isRingingIn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        if (showOverLock) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onDestroy() {
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        super.onDestroy()
    }

    private fun startAndBindCallService() {
        val intent = Intent(this, CallForegroundService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun requestRequiredPermissions() {
        val needed = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun updateFullScreenIntentStatus() {
        needsFullScreenIntentPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = getSystemService(NotificationManager::class.java)
            nm != null && !nm.canUseFullScreenIntent()
        } else {
            false
        }
    }

    private fun openFullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
    }

    private fun updateOverlayPermissionStatus() {
        needsOverlayPermission = !Settings.canDrawOverlays(this)
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun updateBatteryOptimizationStatus() {
        val pm = getSystemService(PowerManager::class.java)
        needsBatteryOptimizationExemption = pm != null && !pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestBatteryOptimizationExemption() {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }
}
