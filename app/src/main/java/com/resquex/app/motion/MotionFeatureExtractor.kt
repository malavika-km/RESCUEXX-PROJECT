package com.resquex.app.motion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Extracts time-domain, dynamic-energy, orientation, cadence, and post-impact features
 * from a bounded sliding window of preprocessed accelerometer & gyroscope samples.
 * Pure Kotlin implementation (100% JVM unit-testable without Android dependencies).
 */
object MotionFeatureExtractor {

    private const val FREE_FALL_THRESHOLD_MS2 = 0.62 * MotionConstants.STANDARD_GRAVITY_MS2   // ~6.08 m/s²
    private const val IMPACT_THRESHOLD_MS2 = 1.85 * MotionConstants.STANDARD_GRAVITY_MS2      // ~18.15 m/s²
    private const val STEP_PEAK_THRESHOLD_MS2 = 1.22 * MotionConstants.STANDARD_GRAVITY_MS2   // ~11.97 m/s²
    private const val INACTIVITY_LINEAR_THRESHOLD_MS2 = 1.65                                  // Linear accel stillness
    private const val SHAKE_AXIS_THRESHOLD_MS2 = 11.0                                         // > ~1.12g linear reversal

    fun extract(
        accelSamples: List<AccelerometerReading>,
        gyroSamples: List<GyroscopeReading> = emptyList(),
        fusionContext: SensorFusionContext = SensorFusionContext()
    ): MotionFeatures {
        if (accelSamples.size < 3) {
            return MotionFeatures(sampleCount = accelSamples.size)
        }

        val firstNs = accelSamples.first().timestampNs
        val lastNs = accelSamples.last().timestampNs
        val windowDurationMs = ((lastNs - firstNs) / 1_000_000L).coerceAtLeast(0L)

        var sumMag = 0.0
        var sumMagSq = 0.0
        var sumSma = 0.0
        var maxMag = Double.MIN_VALUE
        var minMag = Double.MAX_VALUE
        var peakIndex = 0

        for (i in accelSamples.indices) {
            val s = accelSamples[i]
            val m = s.magnitude
            sumMag += m
            sumMagSq += m * m
            sumSma += (abs(s.linearX) + abs(s.linearY) + abs(s.linearZ))
            if (m > maxMag) {
                maxMag = m
                peakIndex = i
            }
            if (m < minMag) {
                minMag = m
            }
        }

        val n = accelSamples.size.toDouble()
        val mean = sumMag / n
        val rms = sqrt(sumMagSq / n)
        val sma = sumSma / n

        var varianceSum = 0.0
        for (s in accelSamples) {
            varianceSum += (s.magnitude - mean).pow(2)
        }
        val variance = varianceSum / n
        val stdDev = sqrt(variance)

        // Jerk (m/s³), free-fall duration, and impact duration
        var maxJerk = 0.0
        var freeFallDurationMs = 0L
        var impactDurationMs = 0L

        for (i in 1 until accelSamples.size) {
            val prev = accelSamples[i - 1]
            val curr = accelSamples[i]
            val dtNs = curr.timestampNs - prev.timestampNs
            if (dtNs > 0L) {
                val dtSec = (dtNs / 1_000_000_000.0).coerceAtLeast(0.004)
                val dtMs = (dtNs / 1_000_000L).coerceIn(1L, 250L)
                val jerk = abs(curr.magnitude - prev.magnitude) / dtSec
                if (jerk > maxJerk) maxJerk = jerk

                if (curr.magnitude < FREE_FALL_THRESHOLD_MS2) {
                    freeFallDurationMs += dtMs
                }
                if (curr.magnitude > IMPACT_THRESHOLD_MS2) {
                    impactDurationMs += dtMs
                }
            }
        }

        // Orientation change: angle between mean gravity vector before impact and after impact
        val orientationChangeDeg = computeOrientationChangeDeg(accelSamples, peakIndex)

        // Post-impact inactivity duration and post-impact stdDev
        val (postInactivityMs, postStdDev) = computePostImpactInactivity(accelSamples, peakIndex)

        // Periodic step / walking / running cadence detector & multi-peak analysis
        val (stepScore, highGPeakCount, bounceClusterCount) = analyzePeaksAndCadence(accelSamples)

        // Directional reversal count on dominant linear axis (for Shake-to-SOS detection)
        val directionalReversals = countDirectionalReversals(accelSamples)

        // Gyroscope peak angular speed
        val maxGyroSpeed = if (gyroSamples.isNotEmpty()) {
            gyroSamples.maxOf { it.angularSpeed }
        } else {
            fusionContext.maxAngularVelocityRadPerSec
        }

        return MotionFeatures(
            windowDurationMs = windowDurationMs,
            sampleCount = accelSamples.size,
            meanAcceleration = mean,
            maxAcceleration = maxMag,
            minAcceleration = minMag,
            peakGForce = maxMag / MotionConstants.STANDARD_GRAVITY_MS2,
            stdDev = stdDev,
            variance = variance,
            rms = rms,
            maxJerk = maxJerk,
            signalMagnitudeArea = sma,
            freeFallDurationMs = freeFallDurationMs,
            impactDurationMs = impactDurationMs,
            orientationChangeDeg = orientationChangeDeg,
            postImpactInactivityMs = postInactivityMs,
            postImpactStdDev = postStdDev,
            periodicStepScore = stepScore,
            highGPeakCount = highGPeakCount,
            bounceClusterCount = bounceClusterCount,
            directionalReversalCount = directionalReversals,
            maxAngularVelocityRadPerSec = maxGyroSpeed,
            hasGyroscopeData = gyroSamples.isNotEmpty() || fusionContext.hasGyroscope,
            preImpactGpsSpeedMps = fusionContext.preImpactSpeedMps,
            postImpactGpsSpeedMps = fusionContext.currentSpeedMps
        )
    }

    private fun computeOrientationChangeDeg(
        samples: List<AccelerometerReading>,
        peakIndex: Int
    ): Double {
        if (samples.size < 8) return 0.0
        val peakTimeNs = samples[peakIndex].timestampNs

        // Compare pre-impact gravity (up to 400ms before peak) vs post-impact gravity (after peak + 400ms)
        val preSamples = samples.filter { it.timestampNs <= peakTimeNs - 300_000_000L }
            .ifEmpty { samples.take((samples.size / 3).coerceAtLeast(2)) }
        val postSamples = samples.filter { it.timestampNs >= peakTimeNs + 400_000_000L }
            .ifEmpty { samples.takeLast((samples.size / 3).coerceAtLeast(2)) }

        if (preSamples.isEmpty() || postSamples.isEmpty()) return 0.0

        val preGx = preSamples.map { it.gravityX.toDouble() }.average()
        val preGy = preSamples.map { it.gravityY.toDouble() }.average()
        val preGz = preSamples.map { it.gravityZ.toDouble() }.average()

        val postGx = postSamples.map { it.gravityX.toDouble() }.average()
        val postGy = postSamples.map { it.gravityY.toDouble() }.average()
        val postGz = postSamples.map { it.gravityZ.toDouble() }.average()

        val preNorm = sqrt(preGx * preGx + preGy * preGy + preGz * preGz)
        val postNorm = sqrt(postGx * postGx + postGy * postGy + postGz * postGz)
        if (preNorm < 1.0 || postNorm < 1.0) return 0.0

        val dot = (preGx * postGx + preGy * postGy + preGz * postGz) / (preNorm * postNorm)
        val clampedDot = dot.coerceIn(-1.0, 1.0)
        return acos(clampedDot) * (180.0 / PI)
    }

    private fun computePostImpactInactivity(
        samples: List<AccelerometerReading>,
        peakIndex: Int
    ): Pair<Long, Double> {
        val peakTimeNs = samples[peakIndex].timestampNs
        // Skip the immediate 350ms ring-down right after impact peak
        val tail = samples.filter { it.timestampNs >= peakTimeNs + 350_000_000L }
        if (tail.size < 3) return 0L to 0.0

        val mean = tail.map { it.magnitude }.average()
        var varSum = 0.0
        for (s in tail) {
            varSum += (s.magnitude - mean).pow(2)
        }
        val tailStdDev = sqrt(varSum / tail.size)

        // Measure longest contiguous trailing calm period using gravity-bound magnitude and vector delta
        // (avoids software LPF gravity settling lag immediately following a 90-degree tilt)
        var calmDurationMs = 0L
        for (i in tail.size - 1 downTo 1) {
            val curr = tail[i]
            val prev = tail[i - 1]
            val magNear1g = abs(curr.magnitude - MotionConstants.STANDARD_GRAVITY_MS2) <= INACTIVITY_LINEAR_THRESHOLD_MS2 &&
                    abs(prev.magnitude - MotionConstants.STANDARD_GRAVITY_MS2) <= INACTIVITY_LINEAR_THRESHOLD_MS2
            val dx = (curr.x - prev.x).toDouble()
            val dy = (curr.y - prev.y).toDouble()
            val dz = (curr.z - prev.z).toDouble()
            val deltaVec = sqrt(dx * dx + dy * dy + dz * dz)

            if (magNear1g && deltaVec <= 2.0) {
                val dtMs = ((curr.timestampNs - prev.timestampNs) / 1_000_000L).coerceIn(1L, 250L)
                calmDurationMs += dtMs
            } else {
                break
            }
        }
        return calmDurationMs to tailStdDev
    }

    private fun analyzePeaksAndCadence(samples: List<AccelerometerReading>): Triple<Float, Int, Int> {
        val stepPeakTimesMs = mutableListOf<Long>()
        val highGPeakTimesMs = mutableListOf<Long>()
        var bounceClusterCount = 0

        for (i in 1 until samples.size - 1) {
            val prev = samples[i - 1].magnitude
            val curr = samples[i].magnitude
            val next = samples[i + 1].magnitude
            val tMs = samples[i].timestampNs / 1_000_000L

            if (curr > prev && curr >= next) {
                if (curr > STEP_PEAK_THRESHOLD_MS2) {
                    if (stepPeakTimesMs.isEmpty() || (tMs - stepPeakTimesMs.last()) >= 240L) {
                        stepPeakTimesMs.add(tMs)
                    }
                }
                if (curr > IMPACT_THRESHOLD_MS2) {
                    if (highGPeakTimesMs.isNotEmpty() && (tMs - highGPeakTimesMs.last()) in 40L..250L) {
                        bounceClusterCount++
                    }
                    if (highGPeakTimesMs.isEmpty() || (tMs - highGPeakTimesMs.last()) >= 180L) {
                        highGPeakTimesMs.add(tMs)
                    }
                }
            }
        }

        if (stepPeakTimesMs.size < 4) {
            return Triple(0f, highGPeakTimesMs.size, bounceClusterCount)
        }

        val intervals = mutableListOf<Double>()
        for (i in 0 until stepPeakTimesMs.size - 1) {
            val interval = (stepPeakTimesMs[i + 1] - stepPeakTimesMs[i]).toDouble()
            // Normal walking/running/stair cadence is roughly 250ms–950ms per step
            if (interval in 240.0..980.0) {
                intervals.add(interval)
            }
        }

        if (intervals.size < 3) {
            return Triple(0f, highGPeakTimesMs.size, bounceClusterCount)
        }

        val meanInterval = intervals.average()
        val std = sqrt(intervals.sumOf { (it - meanInterval).pow(2) } / intervals.size)
        val cv = if (meanInterval > 0.0) std / meanInterval else 1.0
        val score = (1.0 - cv * 2.2).toFloat().coerceIn(0f, 1f)
        return Triple(score, highGPeakTimesMs.size, bounceClusterCount)
    }

    private fun countDirectionalReversals(samples: List<AccelerometerReading>): Int {
        // Focus on the last 2.0 seconds for intentional Shake-to-SOS gesture
        val latestNs = samples.last().timestampNs
        val recent = samples.filter { it.timestampNs >= latestNs - 2_000_000_000L }
        if (recent.size < 6) return 0

        // Find axis with highest linear swing
        val maxAbsX = recent.maxOf { abs(it.linearX) }
        val maxAbsY = recent.maxOf { abs(it.linearY) }
        val maxAbsZ = recent.maxOf { abs(it.linearZ) }

        var lastSign = 0
        var reversals = 0
        for (s in recent) {
            val axisVal = when {
                maxAbsX >= maxAbsY && maxAbsX >= maxAbsZ -> s.linearX
                maxAbsY >= maxAbsX && maxAbsY >= maxAbsZ -> s.linearY
                else -> s.linearZ
            }
            val sign = when {
                axisVal > SHAKE_AXIS_THRESHOLD_MS2 -> 1
                axisVal < -SHAKE_AXIS_THRESHOLD_MS2 -> -1
                else -> 0
            }
            if (sign != 0 && lastSign != 0 && sign != lastSign) {
                reversals++
            }
            if (sign != 0) {
                lastSign = sign
            }
        }
        return reversals
    }
}
