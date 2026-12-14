package com.resquex.app.motion

import kotlin.math.sqrt

/**
 * Preprocesses raw accelerometer and gyroscope samples locally:
 * - Rejects NaN, infinite, duplicate, or out-of-order timestamps
 * - Separates gravitational acceleration from linear acceleration (using hardware virtual sensors
 *   when fresh, with adaptive low-pass filter fallback)
 * - Applies lightweight 3-sample median/EMA noise filtering on magnitude
 * - Maintains bounded rolling buffers to prevent unbounded memory growth
 */
class SensorPreprocessor(
    private val accelBufferCapacity: Int = MotionConstants.DEFAULT_ACCEL_BUFFER_CAPACITY,
    private val gyroBufferCapacity: Int = MotionConstants.DEFAULT_GYRO_BUFFER_CAPACITY
) {
    private val accelBuffer = ArrayDeque<AccelerometerReading>(accelBufferCapacity)
    private val gyroBuffer = ArrayDeque<GyroscopeReading>(gyroBufferCapacity)

    private val gravityEstimate = FloatArray(3)
    private var gravityInitialized = false

    private var hardwareGravity: FloatArray? = null
    private var hardwareGravityTimeNs: Long = 0L

    private var hardwareLinearAccel: FloatArray? = null
    private var hardwareLinearTimeNs: Long = 0L

    private var lastAccelTimestampNs: Long = -1L
    private var lastGyroTimestampNs: Long = -1L

    // Small 3-element ring for median noise suppression on magnitude
    private val recentRawMagnitudes = DoubleArray(3)
    private var recentMagCount = 0
    private var emaMagnitude = MotionConstants.STANDARD_GRAVITY_MS2

    @Synchronized
    fun reset() {
        accelBuffer.clear()
        gyroBuffer.clear()
        gravityInitialized = false
        hardwareGravity = null
        hardwareGravityTimeNs = 0L
        hardwareLinearAccel = null
        hardwareLinearTimeNs = 0L
        lastAccelTimestampNs = -1L
        lastGyroTimestampNs = -1L
        recentMagCount = 0
        emaMagnitude = MotionConstants.STANDARD_GRAVITY_MS2
    }

    @Synchronized
    fun updateHardwareGravity(x: Float, y: Float, z: Float, timestampNs: Long) {
        if (!isFiniteVector(x, y, z)) return
        hardwareGravity = floatArrayOf(x, y, z)
        hardwareGravityTimeNs = timestampNs
    }

    @Synchronized
    fun updateHardwareLinearAcceleration(x: Float, y: Float, z: Float, timestampNs: Long) {
        if (!isFiniteVector(x, y, z)) return
        hardwareLinearAccel = floatArrayOf(x, y, z)
        hardwareLinearTimeNs = timestampNs
    }

    /**
     * Ingests a raw accelerometer reading (in m/s²), normalizes it, and appends it to the
     * bounded rolling buffer. Returns null if the sample is invalid or out-of-order.
     */
    @Synchronized
    fun ingestAccelerometer(
        x: Float,
        y: Float,
        z: Float,
        timestampNs: Long,
        timestampMs: Long = System.currentTimeMillis()
    ): AccelerometerReading? {
        if (!isFiniteVector(x, y, z)) return null
        if (timestampNs <= lastAccelTimestampNs) return null

        // Guard against impossible hardware glitch spikes (> 30g = ~294 m/s²)
        val clampedX = x.coerceIn(-294f, 294f)
        val clampedY = y.coerceIn(-294f, 294f)
        val clampedZ = z.coerceIn(-294f, 294f)

        val dtSec = if (lastAccelTimestampNs > 0L) {
            ((timestampNs - lastAccelTimestampNs) / 1_000_000_000.0).coerceIn(0.005, 0.5)
        } else {
            0.02
        }
        lastAccelTimestampNs = timestampNs

        // 1. Gravity & Linear Acceleration separation
        val hwGravityFresh = hardwareGravity != null && (timestampNs - hardwareGravityTimeNs) in 0..500_000_000L
        val gx: Float
        val gy: Float
        val gz: Float

        if (hwGravityFresh) {
            val g = hardwareGravity!!
            gx = g[0]
            gy = g[1]
            gz = g[2]
            gravityEstimate[0] = gx
            gravityEstimate[1] = gy
            gravityEstimate[2] = gz
            gravityInitialized = true
        } else {
            // Adaptive low-pass filter: alpha = tau / (tau + dt), tau = 0.25s
            val tau = 0.25
            val alpha = (tau / (tau + dtSec)).toFloat()
            if (!gravityInitialized) {
                gravityEstimate[0] = clampedX
                gravityEstimate[1] = clampedY
                gravityEstimate[2] = clampedZ
                gravityInitialized = true
            } else {
                gravityEstimate[0] = alpha * gravityEstimate[0] + (1f - alpha) * clampedX
                gravityEstimate[1] = alpha * gravityEstimate[1] + (1f - alpha) * clampedY
                gravityEstimate[2] = alpha * gravityEstimate[2] + (1f - alpha) * clampedZ
            }
            gx = gravityEstimate[0]
            gy = gravityEstimate[1]
            gz = gravityEstimate[2]
        }

        val hwLinearFresh = hardwareLinearAccel != null && (timestampNs - hardwareLinearTimeNs) in 0..500_000_000L
        val lx: Float
        val ly: Float
        val lz: Float
        if (hwLinearFresh) {
            val l = hardwareLinearAccel!!
            lx = l[0]
            ly = l[1]
            lz = l[2]
        } else {
            lx = clampedX - gx
            ly = clampedY - gy
            lz = clampedZ - gz
        }

        // 2. Resultant acceleration magnitude: sqrt(X^2 + Y^2 + Z^2)
        val rawMagnitude = sqrt(
            (clampedX * clampedX + clampedY * clampedY + clampedZ * clampedZ).toDouble()
        )
        val linearMagnitude = sqrt((lx * lx + ly * ly + lz * lz).toDouble())

        // 3. Noise filtering: 3-tap median spike suppression followed by light EMA
        val medianMag = applyMedian3(rawMagnitude)
        emaMagnitude = if (accelBuffer.isEmpty()) {
            medianMag
        } else {
            0.35 * medianMag + 0.65 * emaMagnitude
        }

        val reading = AccelerometerReading(
            timestampNs = timestampNs,
            timestampMs = timestampMs,
            x = clampedX,
            y = clampedY,
            z = clampedZ,
            magnitude = rawMagnitude,
            smoothedMagnitude = emaMagnitude,
            gravityX = gx,
            gravityY = gy,
            gravityZ = gz,
            linearX = lx,
            linearY = ly,
            linearZ = lz,
            linearMagnitude = linearMagnitude
        )

        if (accelBuffer.size >= accelBufferCapacity) {
            accelBuffer.removeFirst()
        }
        accelBuffer.addLast(reading)
        return reading
    }

    /**
     * Ingests a gyroscope sample (rad/s) into the bounded gyroscope rolling buffer.
     */
    @Synchronized
    fun ingestGyroscope(
        x: Float,
        y: Float,
        z: Float,
        timestampNs: Long,
        timestampMs: Long = System.currentTimeMillis()
    ): GyroscopeReading? {
        if (!isFiniteVector(x, y, z)) return null
        if (timestampNs <= lastGyroTimestampNs) return null
        lastGyroTimestampNs = timestampNs

        val angularSpeed = sqrt((x * x + y * y + z * z).toDouble())
        val reading = GyroscopeReading(
            timestampNs = timestampNs,
            timestampMs = timestampMs,
            x = x,
            y = y,
            z = z,
            angularSpeed = angularSpeed
        )
        if (gyroBuffer.size >= gyroBufferCapacity) {
            gyroBuffer.removeFirst()
        }
        gyroBuffer.addLast(reading)
        return reading
    }

    @Synchronized
    fun getRecentAccelWindow(windowDurationMs: Long = MotionConstants.ANALYSIS_WINDOW_MS): List<AccelerometerReading> {
        if (accelBuffer.isEmpty()) return emptyList()
        val latestNs = accelBuffer.last().timestampNs
        val cutoffNs = latestNs - (windowDurationMs * 1_000_000L)
        return accelBuffer.filter { it.timestampNs >= cutoffNs }
    }

    @Synchronized
    fun getRecentGyroWindow(windowDurationMs: Long = MotionConstants.ANALYSIS_WINDOW_MS): List<GyroscopeReading> {
        if (gyroBuffer.isEmpty()) return emptyList()
        val latestNs = gyroBuffer.last().timestampNs
        val cutoffNs = latestNs - (windowDurationMs * 1_000_000L)
        return gyroBuffer.filter { it.timestampNs >= cutoffNs }
    }

    @Synchronized
    fun getRecentMagnitudes(limit: Int = 80): List<Float> {
        if (accelBuffer.isEmpty()) return emptyList()
        val startIdx = (accelBuffer.size - limit).coerceAtLeast(0)
        return accelBuffer.drop(startIdx).map { it.magnitude.toFloat() }
    }

    @Synchronized
    fun estimateSamplingRateHz(): Float {
        if (accelBuffer.size < 4) return 0f
        val recentCount = minOf(accelBuffer.size, 25)
        val subset = accelBuffer.takeLast(recentCount)
        val spanNs = subset.last().timestampNs - subset.first().timestampNs
        if (spanNs <= 0L) return 0f
        return ((subset.size - 1) * 1_000_000_000f) / spanNs.toFloat()
    }

    private fun applyMedian3(value: Double): Double {
        recentRawMagnitudes[recentMagCount % 3] = value
        recentMagCount++
        if (recentMagCount < 3) return value
        val a = recentRawMagnitudes[0]
        val b = recentRawMagnitudes[1]
        val c = recentRawMagnitudes[2]
        return maxOf(minOf(a, b), minOf(maxOf(a, b), c))
    }

    private fun isFiniteVector(x: Float, y: Float, z: Float): Boolean {
        return x.isFinite() && y.isFinite() && z.isFinite()
    }
}
