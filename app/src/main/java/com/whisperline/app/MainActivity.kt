package com.whisperline.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CallForegroundService.LocalBinder ?: return
            boundService = binder.getService()
            isBound = true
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
        enableEdgeToEdge()
        requestRequiredPermissions()
        startAndBindCallService()

        setContent {
            WhisperLineTheme {
                val serviceRef by CallServiceHolder.service.collectAsState()
                val uiState by CallServiceHolder.uiState.collectAsState()
                var currentRoute by remember { mutableStateOf(WhisperRoute.HOME) }

                val activeService = boundService ?: serviceRef
                val inCall = uiState.callState != CallConnectionState.IDLE &&
                    uiState.callState != CallConnectionState.ENDED

                if (inCall) {
                    CallScreen(
                        state = uiState,
                        onToggleMute = { activeService?.toggleMute() },
                        onToggleSpeaker = { activeService?.toggleSpeaker() },
                        onAcceptCall = { activeService?.acceptIncomingCall() },
                        onRejectCall = { activeService?.rejectIncomingCall() },
                        onHangup = { activeService?.hangup() }
                    )
                } else {
                    when (currentRoute) {
                        WhisperRoute.HOME -> {
                            HomeScreen(
                                state = uiState,
                                onOpenQrPair = { currentRoute = WhisperRoute.QR_PAIR },
                                onUnpair = { activeService?.unpair() },
                                onRefreshPresence = { activeService?.refreshPresence() },
                                onStartCall = { activeService?.startCall() },
                                onGenerateManualInvite = { activeService?.generateManualInvite() },
                                onStartManualCall = { token ->
                                    activeService?.startCallWithManualToken(token)
                                },
                                onSaveRelayAddress = { addr ->
                                    activeService?.updateRelayAddress(addr)
                                },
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
}
