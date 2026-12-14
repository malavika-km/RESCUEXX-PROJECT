package com.resquex.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.resquex.app.data.EmergencyEventEntity
import com.resquex.app.motion.DetectionSensitivity
import com.resquex.app.motion.MotionConstants
import com.resquex.app.motion.SuspectedEmergencyType
import com.resquex.app.viewmodel.MotionMonitorViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val DarkBlue = Color(0xFF102A43)
private val EmergencyRed = Color(0xFFD62828)
private val BackgroundColor = Color(0xFFF3F6FA)
private val CardBlue = Color(0xFFE4EEFA)
private val ForestGreen = Color(0xFF2B8A3E)
private val AmberOrange = Color(0xFFD97706)

@Composable
fun MotionMonitorScreen(
    viewModel: MotionMonitorViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val monitoringState by viewModel.monitoringState.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val isOnline by viewModel.isOnline.collectAsState()
    val recentEvents by viewModel.recentEvents.collectAsState(initial = emptyList())

    var selectedTab by remember { mutableStateOf(0) }
    var showConsentDialog by remember { mutableStateOf(false) }

    var contactInput by remember(settings.emergencyContactNumber) {
        mutableStateOf(settings.emergencyContactNumber)
    }
    var autoSmsDraft by remember(settings.autoSmsOnTimeout) {
        mutableStateOf(settings.autoSmsOnTimeout)
    }
    var backendUrlInput by remember(settings.backendBaseUrl) {
        mutableStateOf(settings.backendBaseUrl)
    }

    // Enable 50 Hz diagnostics telemetry only while the Diagnostics tab is active
    DisposableEffect(selectedTab) {
        viewModel.setDiagnosticsMode(selectedTab == 2)
        onDispose {
            viewModel.setDiagnosticsMode(false)
        }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Foreground service works even if notification permission is denied, though notification may be hidden
        if (settings.consentAccepted) {
            viewModel.toggleAutoDetection(true)
        } else {
            showConsentDialog = true
        }
    }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.updateEmergencyContact(contactInput, true)
        } else {
            autoSmsDraft = false
            viewModel.updateEmergencyContact(contactInput, false)
        }
    }

    fun requestEnableMonitoring() {
        if (!settings.consentAccepted) {
            showConsentDialog = true
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.toggleAutoDetection(true)
        }
    }

    if (showConsentDialog) {
        AlertDialog(
            onDismissRequest = { showConsentDialog = false },
            title = { Text("Enable Motion Emergency Detection?", fontWeight = FontWeight.Bold, color = DarkBlue) },
            text = {
                Text(
                    "RESQUE-X processes accelerometer, gyroscope, and location signals locally on your device to detect potential falls or severe impacts.\n\n" +
                            "• Works offline without internet.\n" +
                            "• Raw continuous sensor streams are never uploaded.\n" +
                            "• Suspected events trigger a ${settings.countdownSeconds}s countdown before any escalation.\n" +
                            "• Android OEM battery savers may pause background sensors; this tool assists emergencies and does not guarantee detection or rescue.",
                    fontSize = 13.sp,
                    color = Color.DarkGray
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConsentDialog = false
                        viewModel.acceptConsentAndStart()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DarkBlue)
                ) {
                    Text("I Consent & Enable")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConsentDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BackgroundColor)
            .systemBarsPadding()
    ) {
        // Header Bar
        Surface(color = DarkBlue, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Button(
                        onClick = onBack,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White.copy(alpha = 0.15f),
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text("← Back", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "Motion Emergency Shield",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (isOnline) "Hybrid Mode: Online" else "Offline Edge AI Mode",
                            color = if (isOnline) Color(0xFFA7F3D0) else Color(0xFFFDE68A),
                            fontSize = 11.sp
                        )
                    }
                }

                Button(
                    onClick = {
                        val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                            data = Uri.parse("tel:112")
                        }
                        context.startActivity(dialIntent)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = EmergencyRed),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text("SOS 112", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
            }
        }

        // Tabs
        PrimaryTabRow(
            selectedTabIndex = selectedTab,
            containerColor = Color.White,
            contentColor = DarkBlue
        ) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Monitor", fontSize = 12.sp, fontWeight = FontWeight.Bold) })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("History (${recentEvents.size})", fontSize = 12.sp, fontWeight = FontWeight.Bold) })
            Tab(selected = selectedTab == 2, onClick = { selectedTab = 2 }, text = { Text("Diagnostics", fontSize = 12.sp, fontWeight = FontWeight.Bold) })
        }

        when (selectedTab) {
            0 -> MonitorAndSettingsTab(
                monitoringState = monitoringState,
                settings = settings,
                isBatteryOptIgnored = viewModel.isBatteryOptimizationIgnored(),
                contactInput = contactInput,
                onContactChange = { contactInput = it },
                autoSmsDraft = autoSmsDraft,
                onToggleAutoSms = { checked ->
                    autoSmsDraft = checked
                    if (checked && ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
                        smsPermissionLauncher.launch(Manifest.permission.SEND_SMS)
                    } else {
                        viewModel.updateEmergencyContact(contactInput, checked)
                    }
                },
                backendUrlInput = backendUrlInput,
                onBackendUrlChange = { backendUrlInput = it },
                onSaveConfig = {
                    viewModel.updateEmergencyContact(contactInput, autoSmsDraft)
                    viewModel.updateBackendUrl(backendUrlInput)
                },
                onToggleMonitoring = { enabled ->
                    if (enabled) requestEnableMonitoring() else viewModel.toggleAutoDetection(false)
                },
                onToggleBackground = { viewModel.toggleBackgroundMonitoring(it) },
                onToggleShake = { viewModel.toggleShakeToSos(it) },
                onSelectSensitivity = { viewModel.setSensitivity(it) },
                onCountdownChange = { viewModel.setCountdownSeconds(it) },
                onOpenBatterySettings = {
                    try {
                        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        context.startActivity(intent)
                    } catch (_: Exception) {
                    }
                }
            )
            1 -> EventHistoryTab(
                events = recentEvents,
                isOnline = isOnline,
                onSyncNow = { viewModel.syncPendingEventsNow() }
            )
            2 -> DeveloperDiagnosticsTab(
                monitoringState = monitoringState,
                isOnline = isOnline,
                onSimulateFall = { viewModel.triggerSimulatedAlert(SuspectedEmergencyType.FALL) },
                onSimulateCollision = { viewModel.triggerSimulatedAlert(SuspectedEmergencyType.COLLISION_ACCIDENT) }
            )
        }
    }
}

@Composable
private fun MonitorAndSettingsTab(
    monitoringState: com.resquex.app.motion.MotionMonitoringState,
    settings: com.resquex.app.emergency.MotionSettings,
    isBatteryOptIgnored: Boolean,
    contactInput: String,
    onContactChange: (String) -> Unit,
    autoSmsDraft: Boolean,
    onToggleAutoSms: (Boolean) -> Unit,
    backendUrlInput: String,
    onBackendUrlChange: (String) -> Unit,
    onSaveConfig: () -> Unit,
    onToggleMonitoring: (Boolean) -> Unit,
    onToggleBackground: (Boolean) -> Unit,
    onToggleShake: (Boolean) -> Unit,
    onSelectSensitivity: (DetectionSensitivity) -> Unit,
    onCountdownChange: (Int) -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Status Banner Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (monitoringState.isRunning) Color(0xFFE4F4E8) else Color.White
            ),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (monitoringState.isRunning) "Motion Protection ACTIVE" else "Motion Protection OFF",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (monitoringState.isRunning) ForestGreen else DarkBlue
                        )
                        Text(
                            text = "Profile: ${monitoringState.samplingMode.label}",
                            fontSize = 12.sp,
                            color = Color.DarkGray
                        )
                    }
                    Switch(
                        checked = settings.autoDetectionEnabled && monitoringState.isRunning,
                        onCheckedChange = onToggleMonitoring
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Background Status: ${monitoringState.backgroundStatusMessage}",
                    fontSize = 12.sp,
                    color = Color.DarkGray
                )

                monitoringState.sensorWarning?.let { warning ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "⚠️ $warning",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EmergencyRed
                    )
                }
            }
        }

        // Sensor Hardware Availability & Fusion Degraded Mode Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = CardBlue),
            shape = RoundedCornerShape(14.dp)
        ) {
            val av = monitoringState.availability
            Column(modifier = Modifier.padding(14.dp)) {
                Text("Hardware & Sensor Fusion Status", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = DarkBlue)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "• Accelerometer: ${if (av.hasAccelerometer) "Available (${av.accelerometerName})" else "UNAVAILABLE"}",
                    fontSize = 12.sp,
                    color = if (av.hasAccelerometer) DarkBlue else EmergencyRed
                )
                Text(
                    text = "• Gyroscope: ${if (av.hasGyroscope) "Available" else "Missing (Degraded mode: accel tilt only)"}",
                    fontSize = 12.sp,
                    color = Color.DarkGray
                )
                Text(
                    text = "• Hardware Gravity / Linear: ${if (av.hasGravitySensor && av.hasLinearAccelerationSensor) "Available" else "Software LPF fallback"}",
                    fontSize = 12.sp,
                    color = Color.DarkGray
                )
                Text(
                    text = "• GPS Context: ${if (monitoringState.fusionContext.hasGpsFix) "Fix Available" else "No active GPS fix (inertial detection active)"}",
                    fontSize = 12.sp,
                    color = Color.DarkGray
                )
            }
        }

        // Detection Settings Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Detection & Safety Settings", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = DarkBlue)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Background Monitoring Service", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = DarkBlue)
                        Text("Keep monitoring when screen is off or minimized", fontSize = 11.sp, color = Color.Gray)
                    }
                    Switch(checked = settings.backgroundMonitoringEnabled, onCheckedChange = onToggleBackground)
                }

                if (!isBatteryOptIgnored) {
                    OutlinedButton(onClick = onOpenBatterySettings, modifier = Modifier.fillMaxWidth()) {
                        Text("Review Android Battery Optimization Settings", fontSize = 12.sp)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Shake-to-SOS Gesture", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = DarkBlue)
                        Text("Requires 5+ rapid multi-axis shakes to trigger alert", fontSize = 11.sp, color = Color.Gray)
                    }
                    Switch(checked = settings.shakeToSosEnabled, onCheckedChange = onToggleShake)
                }

                HorizontalDivider()

                Text("Sensitivity Level", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = DarkBlue)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DetectionSensitivity.values().forEach { level ->
                        FilterChip(
                            selected = settings.sensitivity == level,
                            onClick = { onSelectSensitivity(level) },
                            label = { Text(level.name, fontSize = 11.sp) }
                        )
                    }
                }

                Text(
                    text = "SOS Confirmation Countdown: ${settings.countdownSeconds}s (prototype range 15–30s)",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = DarkBlue
                )
                Slider(
                    value = settings.countdownSeconds.toFloat(),
                    onValueChange = { onCountdownChange(it.toInt()) },
                    valueRange = MotionConstants.MIN_COUNTDOWN_SECONDS.toFloat()..MotionConstants.MAX_COUNTDOWN_SECONDS.toFloat(),
                    steps = MotionConstants.MAX_COUNTDOWN_SECONDS - MotionConstants.MIN_COUNTDOWN_SECONDS - 1
                )
            }
        }

        // Offline/Online Escalation Settings
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Emergency Escalation & Sync", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = DarkBlue)

                OutlinedTextField(
                    value = contactInput,
                    onValueChange = onContactChange,
                    label = { Text("Emergency Contact Phone (Optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-SMS on Unanswered Countdown", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = DarkBlue)
                        Text("Works offline via cellular SMS if SEND_SMS is granted", fontSize = 11.sp, color = Color.Gray)
                    }
                    Switch(checked = autoSmsDraft, onCheckedChange = onToggleAutoSms)
                }

                OutlinedTextField(
                    value = backendUrlInput,
                    onValueChange = onBackendUrlChange,
                    label = { Text("Backend Sync URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = onSaveConfig,
                    colors = ButtonDefaults.buttonColors(containerColor = DarkBlue),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save Escalation Settings")
                }
            }
        }
    }
}

@Composable
private fun EventHistoryTab(
    events: List<EmergencyEventEntity>,
    isOnline: Boolean,
    onSyncNow: () -> Unit
) {
    val formatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (isOnline) "Online: Ready to Sync" else "Offline: Events Stored Locally",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = if (isOnline) ForestGreen else AmberOrange
            )
            Button(
                onClick = onSyncNow,
                colors = ButtonDefaults.buttonColors(containerColor = DarkBlue),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text("Sync Pending", fontSize = 12.sp)
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (events.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No motion emergency events recorded yet.", color = Color.Gray, fontSize = 14.sp)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(events, key = { it.eventId }) { event ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(event.suspectedType, fontWeight = FontWeight.Bold, color = DarkBlue, fontSize = 14.sp)
                                Text("${"%.2f".format(event.peakGForce)}g", fontWeight = FontWeight.Bold, color = EmergencyRed, fontSize = 13.sp)
                            }
                            Text(
                                text = formatter.format(Date(event.timestampMs)),
                                fontSize = 11.sp,
                                color = Color.Gray
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Confirmation: ${event.confirmationStatus}\nSOS State: ${event.sosActivationStatus} • Sync: ${event.syncStatus}",
                                fontSize = 12.sp,
                                color = Color.DarkGray
                            )
                            if (event.latitude != null && event.longitude != null) {
                                Text(
                                    text = "GPS: ${"%.4f".format(event.latitude)}, ${"%.4f".format(event.longitude)} (±${event.locationAccuracyMeters?.toInt() ?: 0}m)",
                                    fontSize = 11.sp,
                                    color = DarkBlue
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeveloperDiagnosticsTab(
    monitoringState: com.resquex.app.motion.MotionMonitoringState,
    isOnline: Boolean,
    onSimulateFall: () -> Unit,
    onSimulateCollision: () -> Unit
) {
    val reading = monitoringState.latestReading
    val classification = monitoringState.latestClassification
    val magnitudes = monitoringState.recentMagnitudes

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("Live Accelerometer Telemetry", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = DarkBlue)
                Spacer(modifier = Modifier.height(6.dp))
                if (reading == null) {
                    Text("Enable Motion Protection to stream live X / Y / Z readings.", fontSize = 12.sp, color = Color.Gray)
                } else {
                    Text(
                        text = "X: ${"%.2f".format(reading.x)} m/s²   Y: ${"%.2f".format(reading.y)} m/s²   Z: ${"%.2f".format(reading.z)} m/s²",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = DarkBlue
                    )
                    Text(
                        text = "Resultant: ${"%.2f".format(reading.magnitude)} m/s² (${"%.2f".format(reading.gForce)}g)  •  Linear: ${"%.2f".format(reading.linearMagnitude)} m/s²",
                        fontSize = 12.sp,
                        color = Color.DarkGray
                    )
                    Text(
                        text = "Sampling Rate: ${"%.1f".format(monitoringState.measuredSampleRateHz)} Hz (${monitoringState.samplingMode.targetHz} Hz target)  •  ${if (isOnline) "Online" else "Offline"}",
                        fontSize = 11.sp,
                        color = Color.Gray
                    )
                }
            }
        }

        // Real-time Waveform Graph
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = DarkBlue),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("Acceleration Magnitude Waveform (0–40 m/s²)", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Spacer(modifier = Modifier.height(8.dp))
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                ) {
                    val maxAxis = 40f
                    // 1g reference line (~9.81 m/s²)
                    val y1g = size.height - (9.81f / maxAxis) * size.height
                    drawLine(
                        color = Color(0xFF38BDF8).copy(alpha = 0.45f),
                        start = Offset(0f, y1g),
                        end = Offset(size.width, y1g),
                        strokeWidth = 2f
                    )
                    // 2.5g impact reference line (~24.5 m/s²)
                    val y25g = size.height - (24.5f / maxAxis) * size.height
                    drawLine(
                        color = EmergencyRed.copy(alpha = 0.6f),
                        start = Offset(0f, y25g),
                        end = Offset(size.width, y25g),
                        strokeWidth = 2f
                    )

                    if (magnitudes.size >= 2) {
                        val path = Path()
                        val stepX = size.width / (magnitudes.size - 1).coerceAtLeast(1)
                        magnitudes.forEachIndexed { idx, mag ->
                            val x = idx * stepX
                            val clamped = mag.coerceIn(0f, maxAxis)
                            val y = size.height - (clamped / maxAxis) * size.height
                            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(
                            path = path,
                            color = Color(0xFF4ADE80),
                            style = Stroke(width = 4f)
                        )
                    }
                }
            }
        }

        // Classification Output
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Edge Classifier Diagnostics", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = DarkBlue)
                if (classification == null) {
                    Text("Waiting for sliding window analysis...", fontSize = 12.sp, color = Color.Gray)
                } else {
                    Text(
                        text = "Class: ${classification.emergencyType.displayName} (${classification.severity.label})",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (classification.severity.name == "NORMAL") ForestGreen else EmergencyRed
                    )
                    Text(
                        text = "Confidence: ${(classification.confidence * 100).toInt()}%  •  Engine: ${classification.classifierId}",
                        fontSize = 12.sp,
                        color = DarkBlue
                    )
                    Text(
                        text = "Jerk: ${"%.1f".format(classification.features.maxJerk)} m/s³ • Tilt Δ: ${"%.0f".format(classification.features.orientationChangeDeg)}° • Gait Score: ${"%.2f".format(classification.features.periodicStepScore)}",
                        fontSize = 11.sp,
                        color = Color.DarkGray
                    )
                    Text(
                        text = classification.rationale,
                        fontSize = 12.sp,
                        color = Color.DarkGray
                    )
                }
            }
        }

        // Safe Synthetic Simulation Triggers (No dangerous physical falls needed)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = CardBlue),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Safe Validation Simulations", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = DarkBlue)
                Text(
                    text = "Trigger synthetic emergency workflows to verify countdown, local logging, SMS/backend sync, and cancellation without performing physical falls.",
                    fontSize = 11.sp,
                    color = Color.DarkGray
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onSimulateFall,
                        colors = ButtonDefaults.buttonColors(containerColor = EmergencyRed),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Simulate Fall", fontSize = 12.sp)
                    }
                    Button(
                        onClick = onSimulateCollision,
                        colors = ButtonDefaults.buttonColors(containerColor = DarkBlue),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Simulate Impact", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
