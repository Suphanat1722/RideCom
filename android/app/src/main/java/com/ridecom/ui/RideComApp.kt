package com.ridecom.ui

import android.app.Activity
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Air
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ridecom.R
import com.ridecom.audio.AudioRoute
import com.ridecom.audio.WindMode
import com.ridecom.data.RideComPrefs
import com.ridecom.network.DiscoveredPeer
import com.ridecom.network.PeerDiscovery
import com.ridecom.protocol.JitterPreset
import com.ridecom.service.IntercomService
import com.ridecom.service.IntercomState
import java.util.Locale

private val BgDeep = Color(0xFF05080D)
private val BgGlowTop = Color(0xFF0A1626)
private val PanelBg = Color(0xFF0D141F)
private val PanelElevated = Color(0xFF131D2B)
private val PanelBorder = Color(0xFF1F2F46)
private val NeonEmerald = Color(0xFF00F59B)
private val NeonCyan = Color(0xFF00D8FF)
private val NeonAmber = Color(0xFFFFB800)
private val NeonCrimson = Color(0xFFFF3B5C)
private val TextMuted = Color(0xFF8A9BB2)

@Composable
fun RideComApp(
    prefs: RideComPrefs,
    peerDiscovery: PeerDiscovery,
    isBatteryOptimizationIgnored: () -> Boolean,
    onRequestIgnoreBatteryOpt: () -> Unit
) {
    val context = LocalContext.current
    val state by IntercomService.state.collectAsState()
    val peers by peerDiscovery.peers.collectAsState()

    var showSettings by remember { mutableStateOf(false) }
    var deviceName by remember { mutableStateOf(prefs.deviceName) }
    var manualIp by remember { mutableStateOf(prefs.lastPeerIp) }
    var localIp by remember { mutableStateOf(PeerDiscovery.getLocalWifiIp()) }
    var batteryIgnored by remember { mutableStateOf(isBatteryOptimizationIgnored()) }

    LaunchedEffect(state.active) {
        if (state.active) {
            peerDiscovery.stop()
        } else if (deviceName.isNotBlank()) {
            peerDiscovery.start(deviceName.trim())
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                localIp = PeerDiscovery.getLocalWifiIp()
                batteryIgnored = isBatteryOptimizationIgnored()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val appAudioLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            IntercomService.instance?.startAppAudioShare(result.resultCode, data)
        }
    }

    Scaffold(containerColor = BgDeep) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(BgGlowTop, BgDeep, BgDeep)
                    )
                )
                .padding(padding)
        ) {
            when {
                showSettings -> SettingsScreen(
                    deviceName = deviceName,
                    state = state,
                    onDeviceNameChange = {
                        deviceName = it
                        prefs.deviceName = it
                    },
                    onPresetChange = { IntercomService.updateJitterPreset(prefs, it) },
                    onBitrateChange = { IntercomService.updateBitrateKbps(prefs, it) },
                    onAudioCuesChange = { IntercomService.updateAudioCues(prefs, it) },
                    onBack = {
                        showSettings = false
                        if (!state.active && deviceName.isNotBlank()) {
                            peerDiscovery.start(deviceName.trim())
                        }
                    }
                )
                state.active -> ActiveCallScreen(
                    state = state,
                    onToggleAppAudio = {
                        if (state.appAudioSharing) {
                            IntercomService.instance?.stopAppAudioShare()
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                            appAudioLauncher.launch(mpm.createScreenCaptureIntent())
                        }
                    },
                    onOpenSettings = { showSettings = true },
                    onDisconnect = { IntercomService.stop(context) }
                )
                else -> LobbyScreen(
                    deviceName = deviceName,
                    localIp = localIp,
                    lastPeerIp = prefs.lastPeerIp,
                    lastPeerName = prefs.lastPeerName,
                    peers = peers,
                    manualIp = manualIp,
                    batteryIgnored = batteryIgnored,
                    errorMessage = state.errorMessage,
                    onManualIpChange = { manualIp = it },
                    onRefreshIp = {
                        localIp = PeerDiscovery.getLocalWifiIp()
                        batteryIgnored = isBatteryOptimizationIgnored()
                        peerDiscovery.start(deviceName)
                    },
                    onConnect = { ip, expectedName ->
                        prefs.lastPeerIp = ip
                        IntercomService.start(context, ip, deviceName, expectedPeerName = expectedName)
                    },
                    onHostListen = {
                        IntercomService.start(context, null, deviceName)
                    },
                    onOpenSettings = { showSettings = true },
                    onRequestBatteryOpt = onRequestIgnoreBatteryOpt
                )
            }
        }
    }
}

@Composable
private fun LobbyScreen(
    deviceName: String,
    localIp: String?,
    lastPeerIp: String,
    lastPeerName: String,
    peers: List<DiscoveredPeer>,
    manualIp: String,
    batteryIgnored: Boolean,
    errorMessage: String?,
    onManualIpChange: (String) -> Unit,
    onRefreshIp: () -> Unit,
    onConnect: (String, String?) -> Unit,
    onHostListen: () -> Unit,
    onOpenSettings: () -> Unit,
    onRequestBatteryOpt: () -> Unit
) {
    val context = LocalContext.current
    val gatewayIp = remember(localIp) { PeerDiscovery.getDefaultGatewayIp(context, localIp) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Top Cockpit Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(PanelElevated)
                        .border(1.5.dp, NeonEmerald.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ridecom_logo),
                        contentDescription = "RideCom Logo",
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(11.dp))
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "RIDECOM",
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 1.sp,
                            color = Color.White
                        )
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            color = NeonCyan.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "HUD v1.3.3",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = NeonCyan,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = "$deviceName • 48kHz Dual-Stream",
                        fontSize = 11.sp,
                        color = TextMuted
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                IconButton(
                    onClick = onRefreshIp,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(PanelBg)
                        .border(1.dp, PanelBorder, CircleShape)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = Color.White, modifier = Modifier.size(19.dp))
                }
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(PanelBg)
                        .border(1.dp, PanelBorder, CircleShape)
                ) {
                    Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Color.White, modifier = Modifier.size(19.dp))
                }
            }
        }

        // Compact Network Status Pill Strip
        Card(
            colors = CardDefaults.cardColors(containerColor = PanelBg),
            border = BorderStroke(1.dp, if (localIp != null) NeonEmerald.copy(alpha = 0.35f) else NeonCrimson.copy(alpha = 0.4f)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background((if (localIp != null) NeonEmerald else NeonCrimson).copy(alpha = 0.14f))
                ) {
                    Icon(
                        Icons.Default.Wifi,
                        contentDescription = null,
                        tint = if (localIp != null) NeonEmerald else NeonCrimson,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = localIp?.let { "LOCAL IP • $it" } ?: "NO WI-FI / HOTSPOT",
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 13.sp,
                        letterSpacing = 0.5.sp,
                        color = Color.White
                    )
                    Text(
                        text = "UDP :50000 • Zero-Touch Broadcast + Dual Redundancy",
                        fontSize = 11.sp,
                        color = TextMuted
                    )
                }
                Surface(
                    color = (if (localIp != null) NeonEmerald else NeonCrimson).copy(alpha = 0.18f),
                    shape = RoundedCornerShape(50)
                ) {
                    Text(
                        text = if (localIp != null) "ONLINE" else "OFFLINE",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Black,
                        color = if (localIp != null) NeonEmerald else NeonCrimson,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }

        if (!errorMessage.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = NeonCrimson.copy(alpha = 0.14f)),
                border = BorderStroke(1.dp, NeonCrimson.copy(alpha = 0.55f)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = errorMessage,
                    color = NeonCrimson,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        if (!batteryIgnored) {
            Card(
                colors = CardDefaults.cardColors(containerColor = NeonAmber.copy(alpha = 0.12f)),
                border = BorderStroke(1.dp, NeonAmber.copy(alpha = 0.45f)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onRequestBatteryOpt() }
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.BatteryChargingFull, contentDescription = null, tint = NeonAmber)
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Unlock Background Battery", fontWeight = FontWeight.Bold, color = NeonAmber, fontSize = 13.sp)
                        Text("Tap to prevent lock-screen voice sleep while riding", fontSize = 11.sp, color = Color(0xFFD6DCE5))
                    }
                }
            }
        }

        // Hero Card: 1-Tap Zero-Touch Auto-Link Intercom
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.Transparent),
            border = BorderStroke(1.5.dp, NeonEmerald.copy(alpha = 0.55f)),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(
                    Brush.linearGradient(
                        colors = listOf(Color(0xFF08281D), Color(0xFF0C1826))
                    )
                )
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(NeonEmerald.copy(alpha = 0.18f))
                    ) {
                        Icon(Icons.Default.Podcasts, contentDescription = null, tint = NeonEmerald, modifier = Modifier.size(26.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "ZERO-TOUCH AUTO INTERCOM",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 0.5.sp,
                            color = Color.White
                        )
                        Text(
                            text = "Auto-discovers & links with any rider on this Hotspot",
                            fontSize = 12.sp,
                            color = TextMuted
                        )
                    }
                }

                Button(
                    onClick = onHostListen,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = NeonEmerald, contentColor = Color(0xFF001F10))
                ) {
                    Icon(Icons.Default.Radar, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("START RIDE INTERCOM", fontSize = 15.sp, fontWeight = FontWeight.Black, letterSpacing = 0.5.sp)
                }
            }
        }

        // 2-Column Quick Link Tiles (Last Rider + Hotspot Host)
        if (lastPeerIp.isNotBlank() || gatewayIp != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (lastPeerIp.isNotBlank()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = PanelBg),
                        border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.45f)),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onConnect(lastPeerIp, lastPeerName.ifBlank { null }) }
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.History, contentDescription = null, tint = NeonCyan, modifier = Modifier.size(18.dp))
                                Text("RECONNECT", fontSize = 10.sp, fontWeight = FontWeight.Black, color = NeonCyan)
                            }
                            Text(
                                text = lastPeerName.ifBlank { "Last Rider" },
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 14.sp,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(lastPeerIp, fontSize = 11.sp, color = TextMuted)
                        }
                    }
                }

                if (gatewayIp != null) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = PanelBg),
                        border = BorderStroke(1.dp, NeonEmerald.copy(alpha = 0.45f)),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onConnect(gatewayIp, null) }
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Router, contentDescription = null, tint = NeonEmerald, modifier = Modifier.size(18.dp))
                                Text("HOTSPOT HOST", fontSize = 10.sp, fontWeight = FontWeight.Black, color = NeonEmerald)
                            }
                            Text(
                                text = "Join Host",
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 14.sp,
                                color = Color.White,
                                maxLines = 1
                            )
                            Text(gatewayIp, fontSize = 11.sp, color = TextMuted)
                        }
                    }
                }
            }
        }

        // Nearby Riders Radar List
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "NEARBY RIDERS RADAR",
                fontSize = 11.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.2.sp,
                color = TextMuted
            )
            Text(
                "${peers.size} FOUND",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = if (peers.isNotEmpty()) NeonEmerald else TextMuted
            )
        }

        if (peers.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = PanelBg),
                border = BorderStroke(1.dp, PanelBorder),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Radar, contentDescription = null, tint = TextMuted, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Scanning local subnet via Bonjour & UDP Beacon...",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                }
            }
        } else {
            peers.forEach { peer ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = PanelElevated),
                    border = BorderStroke(1.dp, NeonEmerald.copy(alpha = 0.5f)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onConnect(peer.host, peer.name) }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(NeonEmerald)
                            )
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(peer.name, fontWeight = FontWeight.ExtraBold, color = Color.White, fontSize = 15.sp)
                                Text("${peer.host}:${peer.port}", fontSize = 11.sp, color = TextMuted)
                            }
                        }
                        Surface(color = NeonEmerald, shape = RoundedCornerShape(8.dp)) {
                            Text(
                                "LINK",
                                color = Color(0xFF001F10),
                                fontWeight = FontWeight.Black,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }

        // Direct IP Entry Bar
        Card(
            colors = CardDefaults.cardColors(containerColor = PanelBg),
            border = BorderStroke(1.dp, PanelBorder),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = manualIp,
                    onValueChange = onManualIpChange,
                    label = { Text("Direct Rider IP") },
                    placeholder = { Text("192.168.43.1") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = PanelBorder
                    ),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { if (manualIp.isNotBlank()) onConnect(manualIp.trim(), null) },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = Color.Black),
                    modifier = Modifier.height(54.dp)
                ) {
                    Text("JOIN", fontWeight = FontWeight.Black)
                }
            }
        }
    }
}

@Composable
private fun ActiveCallScreen(
    state: IntercomState,
    onToggleAppAudio: () -> Unit,
    onOpenSettings: () -> Unit,
    onDisconnect: () -> Unit
) {
    val normLevel = ((state.inputLevelDb + 70f) / 70f).coerceIn(0f, 1f)
    val normGate = ((state.effectiveGateDb + 70f) / 70f).coerceIn(0f, 1f)
    val isAlwaysOpen = state.voxThresholdDb <= -68f
    val isTransmitting = !state.muted && (if (state.pttMode) state.pttPressed else state.voxOpen)

    val pulseScale by animateFloatAsState(
        targetValue = if (isTransmitting) 1.0f + (normLevel * 0.14f) else 1.0f,
        animationSpec = tween(durationMillis = 90),
        label = "orbPulse"
    )
    val ringColor by animateColorAsState(
        targetValue = when {
            state.muted -> NeonCrimson
            isTransmitting -> NeonEmerald
            state.pttMode -> NeonCyan
            else -> Color(0xFF28463A)
        },
        label = "ringColor"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Top HUD Header: Rider Link + Live Music Pill + Settings
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(if (state.peerConnected) NeonEmerald else NeonAmber)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (state.peerConnected) state.peerName.ifBlank { "RIDER LINKED" } else "SCANNING RIDER...",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Black,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (state.remoteMusicPlaying || (state.appAudioSharing && state.appAudioActiveSignal)) {
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                color = NeonCyan.copy(alpha = 0.2f),
                                shape = RoundedCornerShape(50)
                            ) {
                                Text(
                                    text = "MUSIC LIVE",
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Black,
                                    color = NeonCyan,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = state.peerIp.ifBlank { "Auto-Link Broadcast on UDP :50000" },
                        fontSize = 11.sp,
                        color = TextMuted
                    )
                }
            }
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(PanelBg)
                    .border(1.dp, PanelBorder, CircleShape)
            ) {
                Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Color.White, modifier = Modifier.size(18.dp))
            }
        }

        // 4-Cell Glass Telemetry HUD Strip
        Card(
            colors = CardDefaults.cardColors(containerColor = PanelBg),
            border = BorderStroke(1.dp, PanelBorder),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 10.dp, horizontal = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudMetricCell("PING", "${state.rttMs} ms", if (state.rttMs in 1..60) NeonEmerald else Color.White)
                HudDivider()
                HudMetricCell("LOSS", String.format(Locale.US, "%.1f%%", state.packetLossPct), if (state.packetLossPct < 3f) NeonEmerald else NeonAmber)
                HudDivider()
                HudMetricCell("BUFFER", "${state.bufferMs} ms", NeonCyan)
                HudDivider()
                HudMetricCell("AUDIO", if (state.audioRoute == AudioRoute.BLUETOOTH_HFP) "BT HFP" else state.audioRoute.label, Color.White)
            }
        }

        // Centerpiece Dual-Ring Tactical HUD Intercom Orb
        val coreBrush = when {
            state.muted -> Brush.radialGradient(listOf(Color(0xFF421822), Color(0xFF1A0D12)))
            state.pttMode && state.pttPressed -> Brush.radialGradient(listOf(NeonEmerald, Color(0xFF007A42)))
            state.pttMode -> Brush.radialGradient(listOf(Color(0xFF17263B), Color(0xFF0C131F)))
            isTransmitting -> Brush.radialGradient(listOf(Color(0xFF00D684), Color(0xFF04422B)))
            else -> Brush.radialGradient(listOf(Color(0xFF122C22), Color(0xFF091712)))
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(214.dp)
        ) {
            // Outer pulsing halo when transmitting
            if (isTransmitting) {
                Box(
                    modifier = Modifier
                        .size(200.dp)
                        .scale(pulseScale)
                        .clip(CircleShape)
                        .background(NeonEmerald.copy(alpha = 0.16f))
                )
            }

            // 360° Segmented dB Arc Ring around the Orb
            Canvas(modifier = Modifier.size(204.dp)) {
                val strokeWidth = 6.dp.toPx()
                val arcOffset = strokeWidth / 2f
                val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
                // Background track arc
                drawArc(
                    color = PanelBorder,
                    startAngle = 135f,
                    sweepAngle = 270f,
                    useCenter = false,
                    topLeft = Offset(arcOffset, arcOffset),
                    size = arcSize,
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                )
                // Active dB sweep arc
                drawArc(
                    color = ringColor,
                    startAngle = 135f,
                    sweepAngle = 270f * normLevel,
                    useCenter = false,
                    topLeft = Offset(arcOffset, arcOffset),
                    size = arcSize,
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                )
            }

            // Glove-friendly interactive Core Orb
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(174.dp)
                    .clip(CircleShape)
                    .background(coreBrush)
                    .border(2.dp, ringColor, CircleShape)
                    .pointerInput(state.pttMode) {
                        if (state.pttMode) {
                            detectTapGestures(
                                onPress = {
                                    IntercomService.instance?.setPttPressed(true)
                                    try {
                                        tryAwaitRelease()
                                    } finally {
                                        IntercomService.instance?.setPttPressed(false)
                                    }
                                }
                            )
                        } else {
                            detectTapGestures(
                                onTap = { IntercomService.instance?.toggleMute() }
                            )
                        }
                    }
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = if (state.muted) Icons.Default.MicOff else Icons.Default.Mic,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(52.dp)
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = when {
                            state.muted -> "MIC MUTED"
                            state.pttMode && state.pttPressed -> "TALKING"
                            state.pttMode -> "HOLD TO TALK"
                            isAlwaysOpen -> "ALWAYS OPEN"
                            state.voxOpen -> "LIVE • VOX"
                            else -> "STANDBY MIC"
                        },
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.5.sp
                    )
                    Text(
                        text = if (state.pttMode) "Press & Hold Orb" else "${state.inputLevelDb.toInt()} dB • Tap to Mute",
                        color = Color.White.copy(alpha = 0.75f),
                        fontSize = 11.sp
                    )
                }
            }
        }

        // Mode Switcher Segmented Control
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(PanelBg)
                .border(1.dp, PanelBorder, RoundedCornerShape(14.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            ModeSegment("Open Mic (VOX)", selected = !state.pttMode, modifier = Modifier.weight(1f)) {
                IntercomService.instance?.setPttMode(false)
            }
            ModeSegment("Push-To-Talk (PTT)", selected = state.pttMode, modifier = Modifier.weight(1f)) {
                IntercomService.instance?.setPttMode(true)
            }
        }

        // Unified Wind-Killer DSP & Smart VOX Deck
        Card(
            colors = CardDefaults.cardColors(containerColor = PanelBg),
            border = BorderStroke(1.dp, if (state.windMode != WindMode.OFF) NeonCyan.copy(alpha = 0.4f) else PanelBorder),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Air, contentDescription = null, tint = NeonCyan, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("WIND-KILLER DSP", color = Color.White, fontWeight = FontWeight.Black, fontSize = 12.sp, letterSpacing = 0.5.sp)
                    }
                    Text(
                        text = "Wind Floor: ${state.noiseFloorDb.toInt()} dB",
                        color = NeonCyan,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp
                    )
                }

                // 3-Way Speed Selector
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    WindMode.entries.forEach { mode ->
                        val selected = state.windMode == mode
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) NeonCyan else BgDeep)
                                .border(1.dp, if (selected) NeonCyan else PanelBorder, RoundedCornerShape(10.dp))
                                .clickable { IntercomService.instance?.setWindMode(mode) }
                                .padding(vertical = 8.dp)
                        ) {
                            Text(
                                text = mode.shortLabel,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = if (selected) Color(0xFF001824) else TextMuted
                            )
                        }
                    }
                }

                if (!state.pttMode) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = when {
                                isAlwaysOpen -> "VOX Gate: ALWAYS OPEN (No Cut)"
                                state.windMode == WindMode.OFF -> "Manual Gate: ${state.voxThresholdDb.toInt()} dB"
                                else -> "Smart Gate: ${state.effectiveGateDb.toInt()} dB"
                            },
                            color = if (isAlwaysOpen) NeonEmerald else Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                        Text(
                            text = "Mic: ${state.inputLevelDb.toInt()} dB",
                            color = if (state.voxOpen) NeonEmerald else TextMuted,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 12.sp
                        )
                    }

                    // 24-Segment LED Level Meter with Gate Threshold Marker
                    SegmentedLedMeter(
                        levelFraction = normLevel,
                        gateFraction = if (isAlwaysOpen) 0f else normGate,
                        isGateOpen = state.voxOpen
                    )

                    Slider(
                        value = state.voxThresholdDb,
                        onValueChange = { IntercomService.instance?.setVoxThreshold(it) },
                        valueRange = -70f..-10f,
                        colors = SliderDefaults.colors(
                            thumbColor = NeonEmerald,
                            activeTrackColor = NeonEmerald,
                            inactiveTrackColor = PanelBorder
                        ),
                        modifier = Modifier.height(28.dp)
                    )
                    Text(
                        text = "Tip: Slide all the way left (-70 dB) for Always-Open Mic in extreme fan test",
                        fontSize = 10.sp,
                        color = TextMuted
                    )
                }
            }
        }

        // Dual-Stream 48kHz App Audio Sharing Deck (Spotify / YouTube)
        Card(
            colors = CardDefaults.cardColors(containerColor = PanelBg),
            border = BorderStroke(1.dp, if (state.appAudioSharing) NeonCyan.copy(alpha = 0.6f) else PanelBorder),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(NeonCyan.copy(alpha = 0.15f))
                        ) {
                            Icon(
                                if (state.appAudioSharing && state.appAudioActiveSignal) Icons.Default.GraphicEq else Icons.Default.MusicNote,
                                contentDescription = null,
                                tint = NeonCyan,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                text = when {
                                    state.appAudioSharing && state.appAudioActiveSignal -> "STREAMING MUSIC • 48kHz HI-FI"
                                    state.appAudioSharing -> "SHARING ON (Play Spotify / YouTube)"
                                    else -> "SHARE APP AUDIO (RideDJ)"
                                },
                                color = Color.White,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (state.appAudioSharing) {
                                    "Dedicated music channel • Auto-ducks on voice"
                                } else {
                                    "Stream Spotify, YouTube & music apps in sync"
                                },
                                color = if (state.appAudioSharing && state.appAudioActiveSignal) NeonCyan else TextMuted,
                                fontSize = 11.sp
                            )
                        }
                    }

                    Button(
                        onClick = onToggleAppAudio,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (state.appAudioSharing) NeonCrimson else NeonCyan,
                            contentColor = if (state.appAudioSharing) Color.White else Color(0xFF001824)
                        )
                    ) {
                        Text(
                            if (state.appAudioSharing) "STOP" else "SHARE",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Black
                        )
                    }
                }

                if (state.appAudioSharing) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Mix ${(state.musicVolume * 100).toInt()}%",
                            color = NeonCyan,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            modifier = Modifier.width(64.dp)
                        )
                        Slider(
                            value = state.musicVolume,
                            onValueChange = { IntercomService.instance?.setMusicVolume(it) },
                            valueRange = 0.10f..2.00f,
                            colors = SliderDefaults.colors(
                                thumbColor = NeonCyan,
                                activeTrackColor = NeonCyan,
                                inactiveTrackColor = PanelBorder
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(26.dp)
                        )
                    }
                }
            }
        }

        // Bottom Glove-Friendly Action Dock
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = { IntercomService.instance?.toggleAudioRoute() },
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, PanelBorder),
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
            ) {
                Icon(
                    if (state.preferBluetooth) Icons.Default.BluetoothAudio else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = null,
                    tint = NeonCyan
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (state.preferBluetooth) "BT Helmet" else "Speaker",
                    color = Color.White,
                    fontWeight = FontWeight.ExtraBold
                )
            }

            Button(
                onClick = onDisconnect,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = NeonCrimson),
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
            ) {
                Icon(Icons.Default.CallEnd, contentDescription = null, tint = Color.White)
                Spacer(Modifier.width(6.dp))
                Text("END RIDE", color = Color.White, fontWeight = FontWeight.Black)
            }
        }
    }
}

@Composable
private fun SegmentedLedMeter(
    levelFraction: Float,
    gateFraction: Float,
    isGateOpen: Boolean
) {
    val segments = 24
    val activeSegments = (levelFraction * segments).toInt()
    val gateSegment = (gateFraction * (segments - 1)).toInt().coerceIn(0, segments - 1)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        for (i in 0 until segments) {
            val isGateMarker = (i == gateSegment && gateFraction > 0.02f)
            val isLit = i < activeSegments
            val segColor = when {
                isGateMarker -> NeonAmber
                !isLit -> PanelBorder.copy(alpha = 0.55f)
                i > 19 -> NeonCyan
                isGateOpen -> NeonEmerald
                else -> Color(0xFF3B82F6)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(2.dp))
                    .background(segColor)
            )
        }
    }
}

@Composable
private fun ModeSegment(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) NeonEmerald else Color.Transparent)
            .clickable { onClick() }
            .padding(vertical = 9.dp)
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.ExtraBold,
            color = if (selected) Color(0xFF001F10) else TextMuted
        )
    }
}

@Composable
private fun SettingsScreen(
    deviceName: String,
    state: IntercomState,
    onDeviceNameChange: (String) -> Unit,
    onPresetChange: (JitterPreset) -> Unit,
    onBitrateChange: (Int) -> Unit,
    onAudioCuesChange: (Boolean) -> Unit,
    onBack: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(PanelBg)
                    .border(1.dp, PanelBorder, CircleShape)
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
            Spacer(Modifier.width(12.dp))
            Text("COCKPIT SETTINGS", fontSize = 20.sp, fontWeight = FontWeight.Black, letterSpacing = 0.5.sp, color = Color.White)
        }

        OutlinedTextField(
            value = deviceName,
            onValueChange = onDeviceNameChange,
            label = { Text("Rider Callsign / Display Name") },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = NeonEmerald,
                unfocusedBorderColor = PanelBorder
            ),
            modifier = Modifier.fillMaxWidth()
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = PanelBg),
            border = BorderStroke(1.dp, PanelBorder),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("In-Helmet Audio Chimes", color = Color.White, fontWeight = FontWeight.Bold)
                    Text("Play synthesized tone on connect, disconnect & mute", color = TextMuted, fontSize = 12.sp)
                }
                Switch(
                    checked = state.audioCuesEnabled,
                    onCheckedChange = onAudioCuesChange,
                    colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = NeonEmerald)
                )
            }
        }

        Text("JITTER BUFFER PROFILE", fontSize = 11.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp, color = TextMuted)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            JitterPreset.entries.forEach { preset ->
                val selected = state.jitterPreset == preset
                Card(
                    colors = CardDefaults.cardColors(containerColor = if (selected) NeonEmerald.copy(alpha = 0.14f) else PanelBg),
                    border = BorderStroke(1.dp, if (selected) NeonEmerald else PanelBorder),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPresetChange(preset) }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(preset.label, color = Color.White, fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Normal)
                        if (selected) {
                            Text("ACTIVE", color = NeonEmerald, fontSize = 11.sp, fontWeight = FontWeight.Black)
                        }
                    }
                }
            }
        }

        Text("VOICE OPUS BITRATE (DUAL-REDUNDANT)", fontSize = 11.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp, color = TextMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            listOf(16, 24, 32).forEach { kbps ->
                val selected = state.bitrateKbps == kbps
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) NeonEmerald else PanelBg)
                        .border(1.dp, if (selected) NeonEmerald else PanelBorder, RoundedCornerShape(12.dp))
                        .clickable { onBitrateChange(kbps) }
                        .padding(vertical = 12.dp)
                ) {
                    Text(
                        "$kbps kbps",
                        fontWeight = FontWeight.ExtraBold,
                        color = if (selected) Color(0xFF001F10) else Color.White
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "RideCom HUD v1.3.3 • Dual-Stream 48kHz Music + Wind-Killer DSP",
            color = TextMuted,
            fontSize = 11.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
    }
}

@Composable
private fun HudMetricCell(title: String, value: String, valueColor: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, fontSize = 9.sp, fontWeight = FontWeight.Black, letterSpacing = 0.8.sp, color = TextMuted)
        Spacer(Modifier.height(2.dp))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, color = valueColor)
    }
}

@Composable
private fun HudDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(24.dp)
            .background(PanelBorder)
    )
}
