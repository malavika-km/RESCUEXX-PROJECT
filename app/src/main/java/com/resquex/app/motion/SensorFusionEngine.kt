package com.resquex.app.motion

import android.location.Location
import com.resquex.app.util.LocationHelper

/**
 * Combines accelerometer features with optional gyroscope, hardware gravity/linear sensors,
 * and GPS speed/location context. Always degrades gracefully when auxiliary sensors or GPS
 * are unavailable or offline.
 */
class SensorFusionEngine(
    private val locationHelper: LocationHelper? = null
) {
    private var lastLocationPollMs: Long = 0L
    private var previousSpeedSampleMps: Float? = null
    private var previousSpeedTimeMs: Long = 0L
    private var latestSpeedMps: Float? = null
    private var latestLocation: Location? = null

    @Synchronized
    fun refreshLocationSnapshot(force: Boolean = false, nowMs: Long = System.currentTimeMillis()): Location? {
        if (locationHelper == null) return null
        if (!force && (nowMs - lastLocationPollMs) < 5_000L) {
            return latestLocation
        }
        lastLocationPollMs = nowMs
        val loc = try {
            locationHelper.getCurrentLocation()
        } catch (_: Exception) {
            null
        }
        if (loc != null) {
            latestLocation = loc
            if (loc.hasSpeed()) {
                // Preserve an older pre-impact speed before overwriting current speed
                if (latestSpeedMps != null && (nowMs - previousSpeedTimeMs) >= 2_000L) {
                    previousSpeedSampleMps = latestSpeedMps
                    previousSpeedTimeMs = nowMs
                } else if (previousSpeedSampleMps == null) {
                    previousSpeedSampleMps = loc.speed
                    previousSpeedTimeMs = nowMs
                }
                latestSpeedMps = loc.speed
            }
        }
        return latestLocation
    }

    @Synchronized
    fun buildContext(
        availability: SensorAvailability,
        gyroSamples: List<GyroscopeReading>,
        forceGpsRefresh: Boolean = false
    ): SensorFusionContext {
        val loc = refreshLocationSnapshot(force = forceGpsRefresh)
        val maxAngularSpeed = if (gyroSamples.isNotEmpty()) {
            gyroSamples.maxOf { it.angularSpeed }
        } else {
            0.0
        }

        val degradedReasons = mutableListOf<String>()
        if (!availability.hasGyroscope) {
            degradedReasons.add("Gyroscope unavailable (using accelerometer orientation shift)")
        }
        if (!availability.hasGravitySensor || !availability.hasLinearAccelerationSensor) {
            degradedReasons.add("Using software low-pass gravity separation")
        }
        if (loc == null) {
            degradedReasons.add("GPS speed unavailable (collision detection using inertial cues only)")
        }

        return SensorFusionContext(
            hasGyroscope = availability.hasGyroscope,
            hasHardwareGravity = availability.hasGravitySensor,
            hasHardwareLinearAccel = availability.hasLinearAccelerationSensor,
            hasGpsFix = loc != null,
            preImpactSpeedMps = previousSpeedSampleMps,
            currentSpeedMps = latestSpeedMps,
            maxAngularVelocityRadPerSec = maxAngularSpeed,
            isDegradedMode = degradedReasons.isNotEmpty(),
            degradedReasons = degradedReasons
        )
    }

    @Synchronized
    fun getCachedLocation(): Location? = latestLocation
}
