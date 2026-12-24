package com.whisperline.app.ui

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.whisperline.app.crypto.CallLogEntry
import com.whisperline.app.crypto.UsageFormatter
import com.whisperline.app.service.WhisperUiState
import com.whisperline.app.ui.theme.WhisperTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HomeScreen(
    state: WhisperUiState,
    needsFullScreenIntentPermission: Boolean = false,
    onOpenFullScreenIntentSettings: () -> Unit = {},
    needsOverlayPermission: Boolean = false,
    onOpenOverlaySettings: () -> Unit = {},
    needsBatteryOptimizationExemption: Boolean = false,
    onRequestBatteryOptimizationExemption: () -> Unit = {},
    onOpenQrPair: () -> Unit,
    onUnpair: () -> Unit,
    onRefreshPresence: () -> Unit,
    onStartCall: () -> Unit,
    onGenerateManualInvite: () -> Unit,
    onStartManualCall: (String) -> Unit,
    onSaveRelayAddress: (String) -> Unit,
    onRenamePartner: (String) -> Unit,
    onClearCallLog: () -> Unit = {},
    onDismissError: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var manualExpanded by remember { mutableStateOf(false) }
    var tokenInput by remember { mutableStateOf("") }
    var relayExpanded by remember { mutableStateOf(false) }
    var relayInput by remember(state.relayAddress) { mutableStateOf(state.relayAddress) }
    var usageExpanded by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameInput by remember { mutableStateOf("") }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header & Direct P2P Badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "WhisperLine",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Private 2-Person Voice",
                        style = MaterialTheme.typography.bodySmall,
                        color = WhisperTheme.colors.mutedText
                    )
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(WhisperTheme.colors.emerald)
                        )
                        Text(
                            text = "No Server • Direct P2P",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Full-screen incoming call permission banner (Android 14+)
            if (needsFullScreenIntentPermission) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = WhisperTheme.colors.amber.copy(alpha = 0.12f)
                    ),
                    border = BorderStroke(1.dp, WhisperTheme.colors.amber.copy(alpha = 0.30f)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Allow full-screen incoming calls so calls pop up on the lock screen.",
                            color = MaterialTheme.colorScheme.onBackground,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenFullScreenIntentSettings) {
                            Text(
                                text = "Enable",
                                color = WhisperTheme.colors.amber,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // Display over other apps permission banner
            if (needsOverlayPermission) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = WhisperTheme.colors.amber.copy(alpha = 0.12f)
                    ),
                    border = BorderStroke(1.dp, WhisperTheme.colors.amber.copy(alpha = 0.30f)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Allow \"Display over other apps\" so incoming calls appear over other apps.",
                            color = MaterialTheme.colorScheme.onBackground,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenOverlaySettings) {
                            Text(
                                text = "Enable",
                                color = WhisperTheme.colors.amber,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // Battery optimization exemption banner
            if (needsBatteryOptimizationExemption) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = WhisperTheme.colors.amber.copy(alpha = 0.12f)
                    ),
                    border = BorderStroke(1.dp, WhisperTheme.colors.amber.copy(alpha = 0.30f)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Disable battery optimization so the system doesn't kill WhisperLine in the background.",
                            color = MaterialTheme.colorScheme.onBackground,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onRequestBatteryOptimizationExemption) {
                            Text(
                                text = "Disable Battery Optimization",
                                color = WhisperTheme.colors.amber,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // Error banner
            if (!state.errorMessage.isNullOrBlank()) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.12f)
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.30f)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = state.errorMessage,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = onDismissError) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss error",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            val peer = state.pairedPeer
            if (peer == null) {
                // Unpaired Card
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, WhisperTheme.colors.cardBorder),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Shield,
                                contentDescription = null,
                                tint = WhisperTheme.colors.emerald,
                                modifier = Modifier.size(32.dp)
                            )
                        }

                        Text(
                            text = "Pair With Your Partner",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )

                        Text(
                            text = "WhisperLine works strictly between two paired devices. Scan each other's QR code to exchange Ed25519 & X25519 keys — no accounts, no phone numbers, no servers.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = WhisperTheme.colors.mutedText
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        Button(
                            onClick = onOpenQrPair,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Default.QrCode2, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Open QR Pairing", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            } else {
                // Paired Partner Card
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, WhisperTheme.colors.cardBorder),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.VerifiedUser,
                                    contentDescription = null,
                                    tint = WhisperTheme.colors.emerald
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = peer.label,
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Paired • End-to-End Encrypted",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WhisperTheme.colors.emerald
                                )
                            }
                            IconButton(
                                onClick = {
                                    renameInput = peer.label
                                    showRenameDialog = true
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = "Rename Partner",
                                    tint = WhisperTheme.colors.mutedText
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = onOpenQrPair,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.QrCode2,
                                    contentDescription = "My QR Code",
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("My QR Code")
                            }

                            TextButton(onClick = onUnpair) {
                                Icon(
                                    imageVector = Icons.Default.LinkOff,
                                    contentDescription = "Unpair",
                                    modifier = Modifier.size(18.dp),
                                    tint = WhisperTheme.colors.mutedText
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Unpair", color = WhisperTheme.colors.mutedText)
                            }
                        }

                        // 12-digit Safety Number
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    text = "SAFETY NUMBER",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WhisperTheme.colors.mutedText,
                                    letterSpacing = 1.1.sp
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = state.safetyNumber ?: "---- ---- ----",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))

                        // STUN / DHT Status + Refresh
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "P2P Network Status",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = WhisperTheme.colors.mutedText
                                )
                                Text(
                                    text = state.dhtStatus,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                state.stunEndpoint?.let { ep ->
                                    Text(
                                        text = "Public: ${ep.publicIp}:${ep.publicPort} • Local: ${ep.localIp ?: "?"}:${ep.localPort}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = WhisperTheme.colors.mutedText
                                    )
                                    if (ep.upnpOpen) {
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = WhisperTheme.colors.emerald.copy(alpha = 0.16f)
                                        ) {
                                            Text(
                                                text = "UPnP Port Open",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = WhisperTheme.colors.emerald,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                            )
                                        }
                                    } else if (ep.isSymmetricNat) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "Symmetric CGNAT detected — partner needs Cone NAT / UPnP Wi-Fi",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = WhisperTheme.colors.amber
                                        )
                                    } else {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "UPnP unavailable (Cone NAT)",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = WhisperTheme.colors.mutedText
                                        )
                                    }
                                }
                            }

                            IconButton(onClick = onRefreshPresence) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "Refresh STUN & DHT",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }

                // Big Call Button
                Button(
                    onClick = onStartCall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Icon(
                        imageVector = Icons.Default.Call,
                        contentDescription = null,
                        modifier = Modifier.size(26.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "Call ${peer.label}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Expandable Manual Invite Fallback
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, WhisperTheme.colors.cardBorder),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { manualExpanded = !manualExpanded },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Manual Invite Fallback",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Direct encrypted endpoint token if DHT is blocked",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WhisperTheme.colors.mutedText
                                )
                            }
                            Icon(
                                imageVector = if (manualExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = WhisperTheme.colors.mutedText
                            )
                        }

                        AnimatedVisibility(visible = manualExpanded) {
                            Column(
                                modifier = Modifier.padding(top = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                OutlinedButton(
                                    onClick = onGenerateManualInvite,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text("Generate My Invite Token")
                                }

                                if (!state.manualInviteToken.isNullOrBlank()) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                clipboard.setText(AnnotatedString(state.manualInviteToken))
                                            }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = state.manualInviteToken,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontFamily = FontFamily.Monospace,
                                                modifier = Modifier.weight(1f)
                                            )
                                            IconButton(
                                                onClick = {
                                                    clipboard.setText(AnnotatedString(state.manualInviteToken))
                                                }
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.ContentCopy,
                                                    contentDescription = "Copy token",
                                                    tint = WhisperTheme.colors.emerald
                                                )
                                            }
                                        }
                                    }
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                                OutlinedTextField(
                                    value = tokenInput,
                                    onValueChange = { tokenInput = it },
                                    label = { Text("Paste Partner's WL-INV:... Token") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )

                                Button(
                                    onClick = {
                                        if (tokenInput.isNotBlank()) {
                                            onStartManualCall(tokenInput.trim())
                                        }
                                    },
                                    enabled = tokenInput.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text("Call With Manual Token")
                                }
                            }
                        }
                    }
                }

                // Compact Relay Fallback (Optional) Card
                val relayBadgeText = when {
                    state.relayConnected -> "Relay Connected"
                    state.relayAddress.isNotBlank() -> "Relay Configured (Connecting...)"
                    else -> "Direct P2P Only"
                }
                val relayBadgeColor = when {
                    state.relayConnected -> WhisperTheme.colors.emerald
                    state.relayAddress.isNotBlank() -> WhisperTheme.colors.amber
                    else -> WhisperTheme.colors.mutedText
                }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, WhisperTheme.colors.cardBorder),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { relayExpanded = !relayExpanded },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "Relay Fallback (Optional)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = relayBadgeColor.copy(alpha = 0.16f)
                                ) {
                                    Text(
                                        text = relayBadgeText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = relayBadgeColor,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            Icon(
                                imageVector = if (relayExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = WhisperTheme.colors.mutedText
                            )
                        }

                        AnimatedVisibility(visible = relayExpanded) {
                            Column(
                                modifier = Modifier.padding(top = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "Stateless UDP relay used only if direct P2P hole-punching fails. All audio & keys remain end-to-end encrypted.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WhisperTheme.colors.mutedText
                                )
                                OutlinedTextField(
                                    value = relayInput,
                                    onValueChange = { relayInput = it },
                                    label = { Text("Relay Address (WSS or IP:PORT)") },
                                    placeholder = { Text("wss://your-relay.onrender.com or IP:51820") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Button(
                                    onClick = { onSaveRelayAddress(relayInput.trim()) },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text("Save")
                                }
                            }
                        }
                    }
                }
            }

            // Encrypted Call Usage & Log Card
            CallUsageLogCard(
                totalDurationSec = state.totalLoggedDurationSec,
                totalBytes = state.totalLoggedBytes,
                entries = state.callLogs,
                expanded = usageExpanded,
                onToggleExpanded = { usageExpanded = !usageExpanded },
                onClear = onClearCallLog
            )
        }

        if (showRenameDialog && state.pairedPeer != null) {
            AlertDialog(
                onDismissRequest = { showRenameDialog = false },
                title = { Text("Rename Partner") },
                text = {
                    OutlinedTextField(
                        value = renameInput,
                        onValueChange = { if (it.length <= 32) renameInput = it },
                        label = { Text("Partner Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val trimmed = renameInput.trim()
                            if (trimmed.isNotEmpty()) {
                                onRenamePartner(trimmed)
                                showRenameDialog = false
                            }
                        },
                        enabled = renameInput.trim().isNotEmpty()
                    ) {
                        Text("Save")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showRenameDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}

@Composable
private fun CallUsageLogCard(
    totalDurationSec: Long,
    totalBytes: Long,
    entries: List<CallLogEntry>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onClear: () -> Unit
) {
    val timeFormatter = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, WhisperTheme.colors.cardBorder),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleExpanded() },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Call Usage & Log",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (entries.isEmpty()) {
                            "Encrypted local call & data telemetry"
                        } else {
                            "${entries.size} recent ${if (entries.size == 1) "call" else "calls"} logged"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = WhisperTheme.colors.mutedText
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "Collapse call log" else "Expand call log",
                    tint = WhisperTheme.colors.mutedText
                )
            }

            // Prominent totals row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Text(
                            text = "TOTAL TIME",
                            style = MaterialTheme.typography.labelSmall,
                            color = WhisperTheme.colors.mutedText,
                            letterSpacing = 0.8.sp
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = UsageFormatter.formatDuration(totalDurationSec),
                            style = MaterialTheme.typography.titleMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = WhisperTheme.colors.emerald
                        )
                    }
                }

                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Text(
                            text = "TOTAL DATA",
                            style = MaterialTheme.typography.labelSmall,
                            color = WhisperTheme.colors.mutedText,
                            letterSpacing = 0.8.sp
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = UsageFormatter.formatBytes(totalBytes),
                            style = MaterialTheme.typography.titleMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Recent Calls",
                            style = MaterialTheme.typography.labelMedium,
                            color = WhisperTheme.colors.mutedText
                        )
                        TextButton(
                            onClick = onClear,
                            enabled = entries.isNotEmpty() || totalDurationSec > 0L || totalBytes > 0L
                        ) {
                            Text("Clear")
                        }
                    }

                    if (entries.isEmpty()) {
                        Text(
                            text = "No calls logged yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = WhisperTheme.colors.mutedText
                        )
                    } else {
                        entries.forEachIndexed { index, entry ->
                            if (index > 0) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = entry.partnerName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = if (entry.isOutgoing) "Outgoing" else "Incoming",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (entry.isOutgoing) WhisperTheme.colors.emerald else WhisperTheme.colors.amber
                                        )
                                        Text(
                                            text = "•",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = WhisperTheme.colors.mutedText
                                        )
                                        Text(
                                            text = if (entry.viaRelay) "Relay" else "Direct",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = WhisperTheme.colors.mutedText
                                        )
                                        if (entry.timestampMs > 0L) {
                                            Text(
                                                text = "• ${timeFormatter.format(Date(entry.timestampMs))}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = WhisperTheme.colors.mutedText
                                            )
                                        }
                                    }
                                }

                                Column(
                                    horizontalAlignment = Alignment.End,
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = UsageFormatter.formatDuration(entry.durationSec),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = UsageFormatter.formatBytes(entry.totalBytes),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = WhisperTheme.colors.mutedText
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
