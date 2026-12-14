package com.resquex.app.motion

/**
 * Abstraction for local on-device motion emergency classification.
 * Designed so a trained Edge AI model (e.g. TFLite / ONNX / quantized neural net)
 * can replace or augment [RuleBasedMotionClassifier] without changing sensor, storage,
 * or SOS workflow layers.
 */
interface MotionClassifierEngine {
    val classifierId: String

    fun classify(
        features: MotionFeatures,
        sensitivity: DetectionSensitivity = DetectionSensitivity.MEDIUM,
        fusionContext: SensorFusionContext = SensorFusionContext(),
        shakeToSosEnabled: Boolean = false
    ): MotionClassificationResult
}

/**
 * Multi-stage, false-positive-resistant rule-based baseline classifier.
 * Never relies on a single fixed acceleration threshold; instead requires converging
 * evidence across impact magnitude, jerk, free-fall, orientation change, sensor fusion
 * (gyroscope/GPS), cadence suppression, and post-impact stillness.
 */
class RuleBasedMotionClassifier : MotionClassifierEngine {

    override val classifierId: String = "resquex-motion-rule-baseline-v1"

    private data class ThresholdProfile(
        val fallPeakG: Double,
        val fallJerkMin: Double,
        val fallOrientationDeg: Double,
        val collisionPeakG: Double,
        val collisionJerkMin: Double,
        val minPostImpactInactivityMs: Long,
        val abnormalSmaMin: Double
    )

    private fun profileFor(sensitivity: DetectionSensitivity): ThresholdProfile = when (sensitivity) {
        DetectionSensitivity.LOW -> ThresholdProfile(
            fallPeakG = 3.0,
            fallJerkMin = 65.0,
            fallOrientationDeg = 42.0,
            collisionPeakG = 4.6,
            collisionJerkMin = 115.0,
            minPostImpactInactivityMs = 1700L,
            abnormalSmaMin = 12.0
        )
        DetectionSensitivity.MEDIUM -> ThresholdProfile(
            fallPeakG = 2.45,
            fallJerkMin = 45.0,
            fallOrientationDeg = 32.0,
            collisionPeakG = 3.8,
            collisionJerkMin = 90.0,
            minPostImpactInactivityMs = 1400L,
            abnormalSmaMin = 9.5
        )
        DetectionSensitivity.HIGH -> ThresholdProfile(
            fallPeakG = 2.05,
            fallJerkMin = 35.0,
            fallOrientationDeg = 25.0,
            collisionPeakG = 3.2,
            collisionJerkMin = 70.0,
            minPostImpactInactivityMs = 1100L,
            abnormalSmaMin = 7.5
        )
    }

    override fun classify(
        features: MotionFeatures,
        sensitivity: DetectionSensitivity,
        fusionContext: SensorFusionContext,
        shakeToSosEnabled: Boolean
    ): MotionClassificationResult {
        if (features.sampleCount < 6) {
            return MotionClassificationResult(
                emergencyType = SuspectedEmergencyType.NONE,
                severity = EventSeverity.NORMAL,
                confidence = 0f,
                features = features,
                rationale = "Collecting initial sensor baseline.",
                classifierId = classifierId
            )
        }

        val thresholds = profileFor(sensitivity)
        val fpChecks = mutableListOf<String>()

        // 1. Optional Manual Shake-to-SOS check (requires deliberate multi-axis shake reversals)
        if (shakeToSosEnabled &&
            features.directionalReversalCount >= 5 &&
            features.peakGForce >= 2.15 &&
            features.signalMagnitudeArea >= 7.0
        ) {
            val shakeConfidence = (0.72f + ((features.directionalReversalCount - 5) * 0.05f)).coerceAtMost(0.95f)
            fpChecks.add("Shake reversals=${features.directionalReversalCount} (ordinary gait excluded)")
            return MotionClassificationResult(
                emergencyType = SuspectedEmergencyType.MANUAL_SHAKE_SOS,
                severity = EventSeverity.POTENTIALLY_CRITICAL,
                confidence = shakeConfidence,
                features = features,
                rationale = "Deliberate rapid shake gesture detected (${features.directionalReversalCount} reversals, ${"%.1f".format(features.peakGForce)}g).",
                falsePositiveChecks = fpChecks,
                classifierId = classifierId
            )
        }

        // 2. False-positive suppression for periodic locomotion (walking, running, stair climbing)
        val isPeriodicLocomotion = features.periodicStepScore >= 0.55f &&
                features.postImpactInactivityMs < 1000L &&
                features.peakGForce < thresholds.collisionPeakG

        if (isPeriodicLocomotion) {
            fpChecks.add("Suppressed: periodic cadence score=${"%.2f".format(features.periodicStepScore)} (walking/running/stairs)")
            return MotionClassificationResult(
                emergencyType = SuspectedEmergencyType.NONE,
                severity = EventSeverity.NORMAL,
                confidence = 0.08f,
                features = features,
                rationale = "Periodic gait/locomotion pattern recognized (${"%.2f".format(features.periodicStepScore)}).",
                falsePositiveChecks = fpChecks,
                classifierId = classifierId
            )
        }

        // 3. Evaluate Collision / Vehicular Accident candidate
        val collisionScore = evaluateCollisionScore(features, thresholds, fusionContext, fpChecks)
        if (collisionScore >= 0.68f) {
            return MotionClassificationResult(
                emergencyType = SuspectedEmergencyType.COLLISION_ACCIDENT,
                severity = EventSeverity.POTENTIALLY_CRITICAL,
                confidence = collisionScore,
                features = features,
                rationale = buildCollisionRationale(features, fusionContext),
                falsePositiveChecks = fpChecks,
                classifierId = classifierId
            )
        }

        // 4. Evaluate Human Fall candidate (Multi-stage: drop/free-fall + impact + orientation + stillness)
        val fallScore = evaluateFallScore(features, thresholds, fusionContext, fpChecks)
        if (fallScore >= 0.65f) {
            return MotionClassificationResult(
                emergencyType = SuspectedEmergencyType.FALL,
                severity = EventSeverity.POTENTIALLY_CRITICAL,
                confidence = fallScore,
                features = features,
                rationale = buildFallRationale(features),
                falsePositiveChecks = fpChecks,
                classifierId = classifierId
            )
        }

        // 5. Evaluate Abnormal Chaotic Movement (violent non-periodic shaking or repeated impacts)
        val abnormalScore = evaluateAbnormalMovementScore(features, thresholds, fpChecks)
        if (abnormalScore >= 0.55f) {
            val severity = if (abnormalScore >= 0.80f && features.postImpactInactivityMs >= 900L) {
                EventSeverity.POTENTIALLY_CRITICAL
            } else {
                EventSeverity.SUSPICIOUS
            }
            return MotionClassificationResult(
                emergencyType = SuspectedEmergencyType.ABNORMAL_MOVEMENT,
                severity = severity,
                confidence = abnormalScore,
                features = features,
                rationale = "Sustained irregular high-intensity motion detected (SMA=${"%.1f".format(features.signalMagnitudeArea)}, impacts=${features.highGPeakCount}).",
                falsePositiveChecks = fpChecks,
                classifierId = classifierId
            )
        }

        // 6. Suspicious single impact that lacked full confirmation evidence (e.g. speed breaker, phone drop picked up)
        val bestPartial = maxOf(collisionScore, fallScore)
        if (bestPartial >= 0.40f) {
            val partialType = if (collisionScore > fallScore) {
                SuspectedEmergencyType.COLLISION_ACCIDENT
            } else {
                SuspectedEmergencyType.FALL
            }
            fpChecks.add("Downgraded to SUSPICIOUS: missing post-impact stillness or corroborating cues")
            return MotionClassificationResult(
                emergencyType = partialType,
                severity = EventSeverity.SUSPICIOUS,
                confidence = bestPartial,
                features = features,
                rationale = "Transient impact (${"%.1f".format(features.peakGForce)}g) observed without sustained post-impact emergency indicators.",
                falsePositiveChecks = fpChecks,
                classifierId = classifierId
            )
        }

        return MotionClassificationResult(
            emergencyType = SuspectedEmergencyType.NONE,
            severity = EventSeverity.NORMAL,
            confidence = bestPartial,
            features = features,
            rationale = "Normal everyday motion (${"%.2f".format(features.peakGForce)}g peak).",
            falsePositiveChecks = fpChecks,
            classifierId = classifierId
        )
    }

    private fun evaluateFallScore(
        f: MotionFeatures,
        t: ThresholdProfile,
        fusion: SensorFusionContext,
        fpChecks: MutableList<String>
    ): Float {
        if (f.peakGForce < t.fallPeakG || f.maxJerk < t.fallJerkMin) {
            return 0f
        }

        var score = 0.25f

        // Stage A: Free-fall / sudden downward drop
        if (f.freeFallDurationMs >= 80L || f.minAcceleration < 0.65 * MotionConstants.STANDARD_GRAVITY_MS2) {
            score += 0.20f
            fpChecks.add("Free-fall/drop phase detected (${f.freeFallDurationMs}ms)")
        }

        // Stage B: Impact energy
        if (f.peakGForce >= t.fallPeakG + 0.5) {
            score += 0.12f
        } else {
            score += 0.07f
        }

        // Stage C: Orientation shift (vertical -> horizontal)
        if (f.orientationChangeDeg >= t.fallOrientationDeg) {
            score += 0.20f
            fpChecks.add("Orientation shifted ${"%.0f".format(f.orientationChangeDeg)}°")
        }

        // Stage D: Post-impact inactivity (critical differentiator from jumping/running/picked-up phone)
        if (f.postImpactInactivityMs >= t.minPostImpactInactivityMs && f.postImpactStdDev < 1.1) {
            score += 0.25f
            fpChecks.add("Post-impact stillness confirmed (${f.postImpactInactivityMs}ms)")
        } else {
            score -= 0.18f
            fpChecks.add("No sustained post-impact stillness (${f.postImpactInactivityMs}ms)")
        }

        // Gyroscope tumble corroboration (if available)
        if (fusion.hasGyroscope && f.maxAngularVelocityRadPerSec >= 3.0) {
            score += 0.08f
        }

        // Phone-drop elastic bounce heuristic penalty: rapid multiple bounce peaks with very brief impact
        if (f.bounceClusterCount >= 2 && f.impactDurationMs < 70L) {
            score -= 0.15f
            fpChecks.add("Elastic bounce cluster detected (possible phone drop)")
        }

        return score.coerceIn(0f, 0.98f)
    }

    private fun evaluateCollisionScore(
        f: MotionFeatures,
        t: ThresholdProfile,
        fusion: SensorFusionContext,
        fpChecks: MutableList<String>
    ): Float {
        if (f.peakGForce < t.collisionPeakG || f.maxJerk < t.collisionJerkMin) {
            return 0f
        }

        var score = 0.30f

        if (f.peakGForce >= t.collisionPeakG + 1.0) {
            score += 0.15f
        }

        // GPS vehicular deceleration fusion: pre-impact >= 5 m/s (~18 km/h) -> near-stop
        val preSpeed = fusion.preImpactSpeedMps
        val curSpeed = fusion.currentSpeedMps
        if (preSpeed != null && curSpeed != null && preSpeed >= 5.0f && (preSpeed - curSpeed) >= 3.5f) {
            score += 0.25f
            fpChecks.add("GPS speed drop ${"%.1f".format(preSpeed)} -> ${"%.1f".format(curSpeed)} m/s")
        }

        // Gyroscope high rotational shock
        if (fusion.hasGyroscope && f.maxAngularVelocityRadPerSec >= 4.0) {
            score += 0.14f
            fpChecks.add("Gyroscope rotational shock ${"%.1f".format(f.maxAngularVelocityRadPerSec)} rad/s")
        }

        // Orientation shift & post-impact stillness
        if (f.orientationChangeDeg >= 30.0) {
            score += 0.10f
        }
        if (f.postImpactInactivityMs >= t.minPostImpactInactivityMs && f.postImpactStdDev < 1.2) {
            score += 0.22f
            fpChecks.add("Post-impact stillness confirmed (${f.postImpactInactivityMs}ms)")
        } else {
            // Single bump / speed breaker where vehicle keeps moving
            score -= 0.20f
            fpChecks.add("Motion continued after impact (possible bump/braking)")
        }

        return score.coerceIn(0f, 0.98f)
    }

    private fun evaluateAbnormalMovementScore(
        f: MotionFeatures,
        t: ThresholdProfile,
        fpChecks: MutableList<String>
    ): Float {
        if (f.signalMagnitudeArea < t.abnormalSmaMin || f.highGPeakCount < 2) {
            return 0f
        }
        if (f.periodicStepScore >= 0.50f) {
            return 0f
        }

        var score = 0.42f
        if (f.highGPeakCount >= 3) score += 0.18f
        if (f.stdDev >= 5.5) score += 0.15f
        if (f.postImpactInactivityMs >= 900L) score += 0.12f
        fpChecks.add("Irregular non-periodic high-G bursts (${f.highGPeakCount} peaks)")
        return score.coerceIn(0f, 0.92f)
    }

    private fun buildFallRationale(f: MotionFeatures): String {
        return "Multi-stage fall signature: ${"%.1f".format(f.peakGForce)}g impact, " +
                "${"%.0f".format(f.orientationChangeDeg)}° tilt shift, " +
                "${f.postImpactInactivityMs}ms post-impact stillness."
    }

    private fun buildCollisionRationale(f: MotionFeatures, fusion: SensorFusionContext): String {
        val speedNote = if (fusion.preImpactSpeedMps != null && fusion.currentSpeedMps != null) {
            ", GPS speed ${"%.1f".format(fusion.preImpactSpeedMps)}->${"%.1f".format(fusion.currentSpeedMps)} m/s"
        } else ""
        return "High-G collision signature (${"%.1f".format(f.peakGForce)}g, jerk=${"%.0f".format(f.maxJerk)} m/s³$speedNote, stillness=${f.postImpactInactivityMs}ms)."
    }
}
