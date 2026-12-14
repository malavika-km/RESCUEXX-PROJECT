package com.resquex.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.resquex.app.data.EmergencyEventEntity
import com.resquex.app.emergency.ActiveEmergencyAlert
import com.resquex.app.emergency.EmergencyLifecycleConstants

private val EmergencyRed = Color(0xFFD62828)
private val DarkBlue = Color(0xFF102A43)
private val SafeGreen = Color(0xFF2B8A3E)

@Composable
fun EmergencyConfirmationOverlay(
    alert: ActiveEmergencyAlert,
    onConfirmEmergency: () -> Unit,
    onCancelFalseAlarm: () -> Unit
) {
    val context = LocalContext.current

    Dialog(
        onDismissRequest = { /* Require explicit Confirm or Cancel */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color.White,
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(EmergencyRed.copy(alpha = 0.12f))
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "POTENTIAL EMERGENCY DETECTED",
                            color = EmergencyRed,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = alert.classification.emergencyType.displayName,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = DarkBlue,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = "Automated motion alert (not a medical diagnosis). Respond before countdown ends or emergency escalation will activate.",
                        fontSize = 13.sp,
                        color = Color.DarkGray,
                        textAlign = TextAlign.Center
                    )
                }

                // Countdown Circle
                Box(
                    modifier = Modifier
                        .size(150.dp)
                        .clip(CircleShape)
                        .background(EmergencyRed),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "${alert.remainingSeconds}s",
                            fontSize = 44.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        Text(
                            text = "ESCALATION IN",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White.copy(alpha = 0.9f)
                        )
                    }
                }

                // Telemetry Summary
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFF3F6FA)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = "Peak Impact: ${"%.2f".format(alert.classification.features.peakGForce)}g  •  Confidence: ${(alert.classification.confidence * 100).toInt()}%",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = DarkBlue
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        val locText = if (alert.latitude != null && alert.longitude != null) {
                            "GPS: ${"%.4f".format(alert.latitude)}, ${"%.4f".format(alert.longitude)}"
                        } else {
                            "GPS: Unavailable (offline alert still active)"
                        }
                        Text(
                            text = "$locText  •  ${if (alert.isOnline) "Online" else "Offline Mode"}",
                            fontSize = 12.sp,
                            color = Color.DarkGray
                        )
                    }
                }

                // Action Buttons
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = {
                            onConfirmEmergency()
                            val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                                data = Uri.parse("tel:112")
                            }
                            context.startActivity(dialIntent)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = EmergencyRed),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text(
                            text = "CONFIRM EMERGENCY & DIAL 112",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }

                    OutlinedButton(
                        onClick = onCancelFalseAlarm,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = SafeGreen)
                    ) {
                        Text(
                            text = "I'M OK — CANCEL FALSE ALARM",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun EscalatedSosStatusBanner(
    event: EmergencyEventEntity,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val statusDescription = when (event.sosActivationStatus) {
        EmergencyLifecycleConstants.SOS_DELIVERED -> "SOS alert delivered & logged."
        EmergencyLifecycleConstants.SOS_TRANSMITTED -> "SOS transmitted (awaiting carrier/server delivery confirmation)."
        EmergencyLifecycleConstants.SOS_QUEUED_OFFLINE -> "Offline: SOS event saved & queued for sync when online."
        else -> "Emergency event logged locally (${event.sosActivationStatus})."
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = EmergencyRed),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = "EMERGENCY ESCALATED: ${event.suspectedType}",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = statusDescription,
                color = Color.White.copy(alpha = 0.95f),
                fontSize = 12.sp
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                            data = Uri.parse("tel:112")
                        }
                        context.startActivity(dialIntent)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = EmergencyRed
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("Call 112", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = onDismiss,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("Dismiss", fontSize = 12.sp)
                }
            }
        }
    }
}
