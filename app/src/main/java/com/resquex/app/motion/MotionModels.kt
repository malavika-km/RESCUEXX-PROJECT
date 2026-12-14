package com.resquex.app.motion

/**
 * Physical constants and domain models for RESQUE-X accelerometer & sensor-fusion
 * emergency detection. All motion processing executes locally on-device with zero
 * network dependency.
 */
object MotionConstants {
    /** Standard gravitational acceleration (1g ≈ 9.81 m/s²). */
    const val STANDARD_GRAVITY_MS2 = 9.81

    /** Default bounded rolling buffer size (~8 seconds at 50 Hz). */
    const val DEFAULT_ACCEL_BUFFER_CAPACITY = 400

    /** Default bounded gyroscope rolling buffer size (~4 seconds at 50 Hz). */
    const val DEFAULT_GYRO_BUFFER_CAPACITY = 200

    /** Default analysis window duration in milliseconds. */
    const val ANALYSIS_WINDOW_MS = 4500L

    /** Default duplicate-event cooldown period after an alert or cancellation. */
    const val DEFAULT_COOLDOWN_MS = 45_000L

    /** Default configurable SOS confirmation countdown (prototype setting: 15–30 s). */
    const val DEFAULT_COUNTDOWN_SECONDS = 20
    const val MIN_COUNTDOWN_SECONDS = 15
    const val MAX_COUNTDOWN_SECONDS = 30
}

/**
 * Normalized accelerometer sample with separated gravity and linear acceleration components.
 */
data class AccelerometerReading(
    val timestampNs: Long,
    val timestampMs: Long,
    val x: Float,
    val y: Float,
    val z: Float,
    val magnitude: Double,
    val smoothedMagnitude: Double,
    val gravityX: Float,
    val gravityY: Float,
    val gravityZ: Float,
    val linearX: Float,
    val linearY: Float,
    val linearZ: Float,
    val linearMagnitude: Double
) {
    val gForce: Double get() = magnitude / MotionConstants.STANDARD_GRAVITY_MS2
}

/**
 * Normalized gyroscope sample (angular velocity in rad/s).
 */
data class GyroscopeReading(
    val timestampNs: Long,
    val timestampMs: Long,
    val x: Float,
    val y: Float,
    val z: Float,
    val angularSpeed: Double
)

/**
 * Hardware/virtual sensor capabilities detected on the current Android device.
 */
data class SensorAvailability(
    val hasAccelerometer: Boolean = false,
    val hasGyroscope: Boolean = false,
    val hasGravitySensor: Boolean = false,
    val hasLinearAccelerationSensor: Boolean = false,
    val accelerometerName: String = "Unavailable",
    val accelerometerVendor: String = "Unknown",
    val maxRangeMs2: Float = 0f,
    val minDelayUs: Int = 0,
    val resolution: Float = 0f
) {
    val isMonitoringSupported: Boolean get() = hasAccelerometer
}

/**
 * Adaptive sampling profiles to balance battery efficiency and detection fidelity.
 */
enum class SamplingMode(
    val samplingPeriodUs: Int,
    val maxReportLatencyUs: Int,
    val targetHz: Int,
    val label: String
) {
    LOW_POWER_IDLE(
        samplingPeriodUs = 80_000,      // ~12.5 Hz
        maxReportLatencyUs = 400_000,  // Batch up to 400 ms where hardware FIFO supports it
        targetHz = 12,
        label = "Low-Power (~12 Hz, Batched)"
    ),
    ACTIVE_MONITORING(
        samplingPeriodUs = 20_000,      // ~50 Hz
        maxReportLatencyUs = 0,
        targetHz = 50,
        label = "Active (~50 Hz)"
    ),
    HIGH_RATE_VERIFICATION(
        samplingPeriodUs = 10_000,      // ~100 Hz
        maxReportLatencyUs = 0,
        targetHz = 100,
        label = "Verification (~100 Hz)"
    )
}

enum class DetectionSensitivity(val label: String) {
    LOW("Low (Fewer Alerts)"),
    MEDIUM("Balanced (Recommended)"),
    HIGH("High (Sensitive)")
}

enum class SuspectedEmergencyType(val displayName: String) {
    NONE("Normal Motion"),
    FALL("Suspected Fall"),
    COLLISION_ACCIDENT("Suspected Collision / Accident"),
    ABNORMAL_MOVEMENT("Abnormal Violent Movement"),
    MANUAL_SHAKE_SOS("Manual Shake-to-SOS")
}

enum class EventSeverity(val label: String) {
    NORMAL("Normal"),
    SUSPICIOUS("Suspicious"),
    POTENTIALLY_CRITICAL("Potentially Critical")
}

/**
 * Time- and frequency-domain motion features extracted from a bounded sliding window.
 */
data class MotionFeatures(
    val windowDurationMs: Long = 0L,
    val sampleCount: Int = 0,
    val meanAcceleration: Double = 0.0,
    val maxAcceleration: Double = 0.0,
    val minAcceleration: Double = 0.0,
    val peakGForce: Double = 0.0,
    val stdDev: Double = 0.0,
    val variance: Double = 0.0,
    val rms: Double = 0.0,
    val maxJerk: Double = 0.0,
    val signalMagnitudeArea: Double = 0.0,
    val freeFallDurationMs: Long = 0L,
    val impactDurationMs: Long = 0L,
    val orientationChangeDeg: Double = 0.0,
    val postImpactInactivityMs: Long = 0L,
    val postImpactStdDev: Double = 0.0,
    val periodicStepScore: Float = 0f,
    val highGPeakCount: Int = 0,
    val bounceClusterCount: Int = 0,
    val directionalReversalCount: Int = 0,
    val maxAngularVelocityRadPerSec: Double = 0.0,
    val hasGyroscopeData: Boolean = false,
    val preImpactGpsSpeedMps: Float? = null,
    val postImpactGpsSpeedMps: Float? = null
)

/**
 * Contextual sensor-fusion state combined with raw accelerometer features.
 */
data class SensorFusionContext(
    val hasGyroscope: Boolean = false,
    val hasHardwareGravity: Boolean = false,
    val hasHardwareLinearAccel: Boolean = false,
    val hasGpsFix: Boolean = false,
    val preImpactSpeedMps: Float? = null,
    val currentSpeedMps: Float? = null,
    val maxAngularVelocityRadPerSec: Double = 0.0,
    val isDegradedMode: Boolean = true,
    val degradedReasons: List<String> = emptyList()
)

/**
 * Output from the local Edge AI / rule-based motion classification engine.
 */
data class MotionClassificationResult(
    val emergencyType: SuspectedEmergencyType,
    val severity: EventSeverity,
    val confidence: Float,
    val features: MotionFeatures,
    val rationale: String,
    val falsePositiveChecks: List<String> = emptyList(),
    val classifierId: String = "rule-baseline-v1",
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Live monitoring status exposed to UI & diagnostics screens.
 */
data class MotionMonitoringState(
    val isMonitoringEnabled: Boolean = false,
    val isRunning: Boolean = false,
    val isBackgroundServiceActive: Boolean = false,
    val backgroundStatusMessage: String = "Motion monitoring disabled",
    val availability: SensorAvailability = SensorAvailability(),
    val samplingMode: SamplingMode = SamplingMode.LOW_POWER_IDLE,
    val measuredSampleRateHz: Float = 0f,
    val latestReading: AccelerometerReading? = null,
    val recentMagnitudes: List<Float> = emptyList(),
    val latestClassification: MotionClassificationResult? = null,
    val fusionContext: SensorFusionContext = SensorFusionContext(),
    val shakeToSosEnabled: Boolean = false,
    val sensitivity: DetectionSensitivity = DetectionSensitivity.MEDIUM,
    val cooldownRemainingMs: Long = 0L,
    val sensorWarning: String? = null
)
