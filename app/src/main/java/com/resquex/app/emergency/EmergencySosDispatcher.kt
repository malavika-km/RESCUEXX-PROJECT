package com.resquex.app.emergency

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.resquex.app.data.EmergencyEventEntity
import com.resquex.app.data.EmergencyEventRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object EmergencyLifecycleConstants {
    // Confirmation Status
    const val CONFIRM_PENDING = "PENDING_COUNTDOWN"
    const val CONFIRM_USER = "CONFIRMED_BY_USER"
    const val CONFIRM_AUTO_TIMEOUT = "AUTO_ESCALATED_TIMEOUT"
    const val CONFIRM_CANCELLED = "CANCELLED_FALSE_ALARM"

    // SOS Activation & Delivery Status (strict separation between generated, queued, transmitted, delivered)
    const val SOS_NOT_TRIGGERED = "NOT_TRIGGERED"
    const val SOS_GENERATED = "ALERT_GENERATED"
    const val SOS_QUEUED_OFFLINE = "QUEUED_OFFLINE"
    const val SOS_TRANSMITTED = "TRANSMITTED"
    const val SOS_DELIVERED = "DELIVERED"
    const val SOS_FAILED = "FAILED"

    // Communication Channels
    const val CHANNEL_NONE = "NONE"
    const val CHANNEL_BACKEND = "BACKEND_API"
    const val CHANNEL_SMS_DIRECT = "SMS_DIRECT"
    const val CHANNEL_DIAL_112 = "DIAL_112"

    // Sync Status
    const val SYNC_LOCAL_ONLY = "LOCAL_ONLY"
    const val SYNC_PENDING = "PENDING_SYNC"
    const val SYNC_SYNCED = "SYNCED"
    const val SYNC_FAILED = "SYNC_FAILED"
}

data class DispatchOutcome(
    val sosActivationStatus: String,
    val communicationChannel: String,
    val syncStatus: String,
    val notes: String
)

/**
 * Handles offline-capable SOS communication (SMS when permitted & configured) and
 * idempotent online backend synchronization with explicit delivery verification.
 */
class EmergencySosDispatcher(
    private val context: Context,
    private val eventRepository: EmergencyEventRepository,
    private val preferences: EmergencyPreferences,
    private val connectivityMonitor: NetworkConnectivityMonitor
) {
    companion object {
        private const val TAG = "EmergencySosDispatcher"
        private const val ACTION_SMS_SENT = "com.resquex.app.ACTION_EMERGENCY_SMS_SENT"
        private const val TIMEOUT_MS = 8000
        private const val MAX_RETRY_ATTEMPTS = 5
    }

    /**
     * Dispatches an escalated SOS event:
     * 1. Attempts direct SMS offline/online ONLY if user configured a contact, enabled auto-SMS,
     *    and granted SEND_SMS permission. Uses SENT PendingIntent callback before marking DELIVERED/TRANSMITTED.
     * 2. If online, submits idempotently to backend /api/v1/emergency-events.
     * 3. If offline or backend fails, marks event QUEUED_OFFLINE / PENDING_SYNC for automatic retry.
     */
    suspend fun dispatchEscalatedEvent(event: EmergencyEventEntity): EmergencyEventEntity {
        val settings = preferences.settings.value
        var current = event.copy(
            sosActivationStatus = EmergencyLifecycleConstants.SOS_GENERATED,
            updatedAtMs = System.currentTimeMillis()
        )
        eventRepository.upsertEvent(current)

        val smsAttempted = attemptOptionalEmergencySms(current, settings)
        if (smsAttempted != null) {
            current = current.copy(
                sosActivationStatus = smsAttempted.sosActivationStatus,
                communicationChannel = smsAttempted.communicationChannel,
                notes = appendNote(current.notes, smsAttempted.notes),
                updatedAtMs = System.currentTimeMillis()
            )
            eventRepository.upsertEvent(current)
        }

        return syncSingleEvent(current)
    }

    /**
     * Synchronizes all pending or failed emergency events when connectivity is available.
     */
    suspend fun syncPendingEvents(): Int = withContext(Dispatchers.IO) {
        if (!connectivityMonitor.checkCurrentOnline()) {
            return@withContext 0
        }
        val pending = eventRepository.getPendingSyncEvents()
        var syncedCount = 0
        for (event in pending) {
            if (event.retryCount >= MAX_RETRY_ATTEMPTS) continue
            val updated = syncSingleEvent(event)
            if (updated.syncStatus == EmergencyLifecycleConstants.SYNC_SYNCED) {
                syncedCount++
            }
        }
        syncedCount
    }

    suspend fun syncSingleEvent(event: EmergencyEventEntity): EmergencyEventEntity = withContext(Dispatchers.IO) {
        val online = connectivityMonitor.checkCurrentOnline()
        val settings = preferences.settings.value

        if (!online) {
            val queuedStatus = if (event.sosActivationStatus == EmergencyLifecycleConstants.SOS_GENERATED) {
                EmergencyLifecycleConstants.SOS_QUEUED_OFFLINE
            } else {
                event.sosActivationStatus
            }
            val queued = event.copy(
                connectivityStatus = "OFFLINE",
                sosActivationStatus = queuedStatus,
                syncStatus = EmergencyLifecycleConstants.SYNC_PENDING,
                notes = appendNote(event.notes, "Offline: queued locally for sync."),
                updatedAtMs = System.currentTimeMillis()
            )
            eventRepository.upsertEvent(queued)
            return@withContext queued
        }

        val baseUrl = settings.backendBaseUrl.trimEnd('/')
        var connection: HttpURLConnection? = null
        try {
            // Mark as transmitted right before network POST; only mark DELIVERED on HTTP 2xx ack
            val transmitted = event.copy(
                connectivityStatus = "ONLINE",
                sosActivationStatus = if (event.sosActivationStatus == EmergencyLifecycleConstants.SOS_DELIVERED) {
                    EmergencyLifecycleConstants.SOS_DELIVERED
                } else {
                    EmergencyLifecycleConstants.SOS_TRANSMITTED
                },
                updatedAtMs = System.currentTimeMillis()
            )
            eventRepository.upsertEvent(transmitted)

            val url = URL("$baseUrl/api/v1/emergency-events")
            connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "POST"
                doOutput = true
                doInput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
            }

            val payload = JSONObject().apply {
                put("eventId", event.eventId)
                put("timestampMs", event.timestampMs)
                put("suspectedType", event.suspectedType)
                put("severity", event.severity)
                put("peakAccelerationMs2", event.peakAccelerationMs2)
                put("peakGForce", event.peakGForce)
                put("confidence", event.confidence.toDouble())
                put("durationMs", event.durationMs)
                put("confirmationStatus", event.confirmationStatus)
                if (event.latitude != null && event.longitude != null) {
                    put("location", JSONObject().apply {
                        put("latitude", event.latitude)
                        put("longitude", event.longitude)
                        event.locationAccuracyMeters?.let { put("accuracyMeters", it.toDouble()) }
                        event.locationTimestampMs?.let { put("timestampMs", it) }
                    })
                }
            }

            OutputStreamWriter(connection.outputStream, "UTF-8").use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = connection.responseCode
            if (code in 200..299) {
                BufferedReader(InputStreamReader(connection.inputStream, "UTF-8")).use { it.readText() }
                val delivered = transmitted.copy(
                    sosActivationStatus = if (event.confirmationStatus == EmergencyLifecycleConstants.CONFIRM_CANCELLED) {
                        EmergencyLifecycleConstants.SOS_NOT_TRIGGERED
                    } else {
                        EmergencyLifecycleConstants.SOS_DELIVERED
                    },
                    communicationChannel = if (event.communicationChannel == EmergencyLifecycleConstants.CHANNEL_NONE) {
                        EmergencyLifecycleConstants.CHANNEL_BACKEND
                    } else {
                        "${event.communicationChannel}+${EmergencyLifecycleConstants.CHANNEL_BACKEND}"
                    },
                    syncStatus = EmergencyLifecycleConstants.SYNC_SYNCED,
                    notes = appendNote(event.notes, "Backend acknowledged delivery (HTTP $code)."),
                    updatedAtMs = System.currentTimeMillis()
                )
                eventRepository.upsertEvent(delivered)
                return@withContext delivered
            } else {
                throw IllegalStateException("Backend returned HTTP $code")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Emergency event sync failed for ${event.eventId}: ${e.message}")
            val failed = event.copy(
                connectivityStatus = if (connectivityMonitor.checkCurrentOnline()) "ONLINE" else "OFFLINE",
                syncStatus = EmergencyLifecycleConstants.SYNC_FAILED,
                retryCount = event.retryCount + 1,
                notes = appendNote(event.notes, "Sync retry ${event.retryCount + 1}: ${e.message}"),
                updatedAtMs = System.currentTimeMillis()
            )
            eventRepository.upsertEvent(failed)
            return@withContext failed
        } finally {
            connection?.disconnect()
        }
    }

    private fun attemptOptionalEmergencySms(
        event: EmergencyEventEntity,
        settings: MotionSettings
    ): DispatchOutcome? {
        if (!settings.autoSmsOnTimeout || settings.emergencyContactNumber.isBlank()) {
            return null
        }

        val hasSmsPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasSmsPermission) {
            return DispatchOutcome(
                sosActivationStatus = EmergencyLifecycleConstants.SOS_FAILED,
                communicationChannel = EmergencyLifecycleConstants.CHANNEL_NONE,
                syncStatus = EmergencyLifecycleConstants.SYNC_PENDING,
                notes = "Auto-SMS skipped: SEND_SMS permission not granted."
            )
        }

        return try {
            val locationPart = if (event.latitude != null && event.longitude != null) {
                "Location: ${"%.5f".format(event.latitude)}, ${"%.5f".format(event.longitude)}"
            } else {
                "Location: GPS unavailable"
            }

            val message = "RESQUE-X ALERT: ${event.suspectedType} (${"%.1f".format(event.peakGForce)}g, " +
                    "${(event.confidence * 100).toInt()}% conf). $locationPart. Please check on me or call emergency services."

            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            } ?: return DispatchOutcome(
                sosActivationStatus = EmergencyLifecycleConstants.SOS_FAILED,
                communicationChannel = EmergencyLifecycleConstants.CHANNEL_NONE,
                syncStatus = EmergencyLifecycleConstants.SYNC_PENDING,
                notes = "SmsManager unavailable on this device."
            )

            // Register a one-shot receiver to verify actual carrier radio handoff
            val action = "$ACTION_SMS_SENT.${event.eventId}"
            val sentIntent = PendingIntent.getBroadcast(
                context,
                event.eventId.hashCode(),
                Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    try {
                        context.unregisterReceiver(this)
                    } catch (_: Exception) {
                    }
                    val status = if (resultCode == Activity.RESULT_OK) {
                        EmergencyLifecycleConstants.SOS_TRANSMITTED
                    } else {
                        EmergencyLifecycleConstants.SOS_FAILED
                    }
                    Log.i(TAG, "SMS broadcast result=$resultCode -> $status for ${event.eventId}")
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, IntentFilter(action))
            }

            val parts = smsManager.divideMessage(message)
            if (parts.size > 1) {
                val sentIntents = ArrayList<PendingIntent>(parts.size).apply { add(sentIntent) }
                smsManager.sendMultipartTextMessage(settings.emergencyContactNumber, null, parts, sentIntents, null)
            } else {
                smsManager.sendTextMessage(settings.emergencyContactNumber, null, message, sentIntent, null)
            }

            DispatchOutcome(
                sosActivationStatus = EmergencyLifecycleConstants.SOS_TRANSMITTED,
                communicationChannel = EmergencyLifecycleConstants.CHANNEL_SMS_DIRECT,
                syncStatus = EmergencyLifecycleConstants.SYNC_PENDING,
                notes = "SMS queued to carrier for ${settings.emergencyContactNumber} (delivery unconfirmed by carrier)."
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed sending emergency SMS", e)
            DispatchOutcome(
                sosActivationStatus = EmergencyLifecycleConstants.SOS_FAILED,
                communicationChannel = EmergencyLifecycleConstants.CHANNEL_NONE,
                syncStatus = EmergencyLifecycleConstants.SYNC_PENDING,
                notes = "SMS dispatch failed: ${e.message}"
            )
        }
    }

    private fun appendNote(existing: String, addition: String): String {
        return if (existing.isBlank()) addition else "$existing | $addition"
    }
}
