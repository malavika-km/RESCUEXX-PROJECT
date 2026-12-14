package com.resquex.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Persisted summary record of a suspected motion emergency event.
 * Stores summary telemetry and lifecycle status only (never continuous raw sensor logs).
 */
@Entity(tableName = "emergency_events")
data class EmergencyEventEntity(
    @PrimaryKey
    val eventId: String,
    val timestampMs: Long,
    val suspectedType: String,
    val severity: String,
    val peakAccelerationMs2: Double,
    val peakGForce: Double,
    val confidence: Float,
    val durationMs: Long,
    val latitude: Double?,
    val longitude: Double?,
    val locationAccuracyMeters: Float?,
    val locationTimestampMs: Long?,
    val connectivityStatus: String,
    val confirmationStatus: String,
    val sosActivationStatus: String,
    val communicationChannel: String,
    val syncStatus: String,
    val retryCount: Int = 0,
    val notes: String = "",
    val createdAtMs: Long = timestampMs,
    val updatedAtMs: Long = timestampMs
)
