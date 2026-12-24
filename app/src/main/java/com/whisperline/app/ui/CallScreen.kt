package com.whisperline.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.whisperline.app.crypto.UsageFormatter
import com.whisperline.app.network.CallConnectionState
import com.whisperline.app.service.WhisperUiState
import com.whisperline.app.ui.theme.WhisperTheme

@Composable
fun CallScreen(
    state: WhisperUiState,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onToggleNoiseSuppression: () -> Unit = {},
    onAcceptCall: () -> Unit,
    onRejectCall: () -> Unit,
    onHangup: () -> Unit
) {
    var showDiagnostics by remember { mutableStateOf(false) }
    val partnerLabel = state.pairedPeer?.label ?: "Partner"
    val statusText = when (state.callState) {
        CallConnectionState.IDLE -> "Ready"
        CallConnectionState.DISCOVERING -> "Discovering P2P Endpoint..."
        CallConnectionState.PUNCHING -> "Hole Punching NAT..."
        CallConnectionState.RINGING_OUT -> "Ringing..."
        CallConnectionState.RINGING_IN -> "Incoming E2EE Call"
        CallConnectionState.CONNECTED -> formatDuration(state.callDurationSec)
        CallConnectionState.ENDED -> "Call Ended"
    }

    val statusColor = when (state.callState) {
        CallConnectionState.CONNECTED -> WhisperTheme.colors.emerald
        CallConnectionState.RINGING_IN, CallConnectionState.RINGING_OUT -> WhisperTheme.colors.amber
        CallConnectionState.ENDED -> WhisperTheme.colors.danger
        else -> WhisperTheme.colors.mutedText
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top E2EE & Safety Number Pill
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, WhisperTheme.colors.cardBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = if (state.isUsingRelay) WhisperTheme.colors.amber else WhisperTheme.colors.emerald,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (state.isUsingRelay) {
                                "ChaCha20-Poly1305 • Encrypted Relay"
                            } else {
                                "ChaCha20-Poly1305 • Direct P2P"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }

                state.safetyNumber?.let { safety ->
                    Text(
                        text = "Safety Number: $safety",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = WhisperTheme.colors.mutedText
                    )
                }
            }

            // Center Avatar, Partner Name, State/Timer, Packet Telemetry & Optional Diagnostics Overlay
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(112.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = partnerLabel.firstOrNull()?.uppercaseChar()?.toString() ?: "W",
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                        color = WhisperTheme.colors.emerald
                    )
                }

                Text(
                    text = partnerLabel,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )

                Text(
                    text = statusText,
                    style = MaterialTheme.typography.titleLarge,
                    fontFamily = if (state.callState == CallConnectionState.CONNECTED) {
                        FontFamily.Monospace
                    } else {
                        FontFamily.Default
                    },
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor
                )

                if (state.callState == CallConnectionState.CONNECTED) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, WhisperTheme.colors.cardBorder),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.clickable { showDiagnostics = !showDiagnostics }
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Text(
                                    text = "TX: ${state.packetsSent} pkts",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = WhisperTheme.colors.mutedText
                                )
                                Text(
                                    text = "RX: ${state.packetsRx} pkts",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = WhisperTheme.colors.mutedText
                                )
                                Text(
                                    text = UsageFormatter.formatBytes(state.callBytesTotal),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    color = WhisperTheme.colors.emerald
                                )
                            }

                            if (showDiagnostics) {
                                val stats = state.callStats
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Text(
                                        text = "RTT: ${stats.rttMs}ms",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = WhisperTheme.colors.emerald
                                    )
                                    Text(
                                        text = "Jitter: %.1fms".format(stats.jitterMs),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = WhisperTheme.colors.mutedText
                                    )
                                    Text(
                                        text = "Loss: %.1f%%".format(stats.packetLossPct),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = if (stats.packetLossPct > 3f) WhisperTheme.colors.amber else WhisperTheme.colors.mutedText
                                    )
                                }
                                Text(
                                    text = "${stats.activeCodec} (${stats.bitrateKbps}kbps) • Route: ${stats.activeRoute}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = WhisperTheme.colors.mutedText
                                )
                            } else {
                                Text(
                                    text = "Route: ${state.callStats.activeRoute} • Tap for live diagnostics",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WhisperTheme.colors.mutedText
                                )
                            }
                        }
                    }
                }

                if (!state.errorMessage.isNullOrBlank()) {
                    Text(
                        text = state.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = WhisperTheme.colors.danger,
                        textAlign = TextAlign.Center
                    )
                }
            }

            // Bottom Controls
            if (state.callState == CallConnectionState.RINGING_IN) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        FloatingActionButton(
                            onClick = onRejectCall,
                            containerColor = WhisperTheme.colors.danger,
                            contentColor = Color.White,
                            shape = CircleShape,
                            modifier = Modifier.size(72.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CallEnd,
                                contentDescription = "Reject Call",
                                modifier = Modifier.size(32.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Reject", style = MaterialTheme.typography.labelLarge, color = WhisperTheme.colors.mutedText)
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        FloatingActionButton(
                            onClick = onAcceptCall,
                            containerColor = WhisperTheme.colors.emerald,
                            contentColor = Color.White,
                            shape = CircleShape,
                            modifier = Modifier.size(72.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Call,
                                contentDescription = "Accept Call",
                                modifier = Modifier.size(32.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Accept", style = MaterialTheme.typography.labelLarge, color = WhisperTheme.colors.mutedText)
                    }
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(28.dp),
                    modifier = Modifier.padding(bottom = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CallToggleCircle(
                            icon = if (state.isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                            label = if (state.isMuted) "Muted" else "Mute",
                            active = state.isMuted,
                            onClick = onToggleMute
                        )

                        CallToggleCircle(
                            icon = Icons.Default.GraphicEq,
                            label = if (state.isNoiseSuppressionEnabled) "NS On" else "NS Off",
                            active = state.isNoiseSuppressionEnabled,
                            onClick = onToggleNoiseSuppression
                        )

                        CallToggleCircle(
                            icon = Icons.AutoMirrored.Filled.VolumeUp,
                            label = "Speaker",
                            active = state.isSpeakerOn,
                            onClick = onToggleSpeaker
                        )
                    }

                    FloatingActionButton(
                        onClick = onHangup,
                        containerColor = WhisperTheme.colors.danger,
                        contentColor = Color.White,
                        shape = CircleShape,
                        modifier = Modifier.size(72.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CallEnd,
                            contentDescription = "Hang Up",
                            modifier = Modifier.size(32.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CallToggleCircle(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(
            onClick = onClick,
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(
                    if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
                )
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(28.dp)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = WhisperTheme.colors.mutedText,
            fontSize = 13.sp
        )
    }
}

private fun formatDuration(totalSeconds: Long): String {
    val mins = totalSeconds / 60L
    val secs = totalSeconds % 60L
    return "%02d:%02d".format(mins, secs)
}
