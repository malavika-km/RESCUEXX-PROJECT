package com.resquex.app

import com.resquex.app.emergency.EmergencyLifecycleConstants
import com.resquex.app.motion.DetectionSensitivity
import com.resquex.app.motion.EventSeverity
import com.resquex.app.motion.MotionClassificationResult
import com.resquex.app.motion.MotionClassifierEngine
import com.resquex.app.motion.MotionConstants
import com.resquex.app.motion.MotionFeatureExtractor
import com.resquex.app.motion.MotionFeatures
import com.resquex.app.motion.RuleBasedMotionClassifier
import com.resquex.app.motion.SensorFusionContext
import com.resquex.app.motion.SensorPreprocessor
import com.resquex.app.motion.SuspectedEmergencyType
import org.junit.Assert.*
import org.junit.Test

class EmergencyLifecycleTest {

    @Test
    fun testFeatureExtractorHandlesShortAndEmptyWindowsGracefully() {
        val emptyFeatures = MotionFeatureExtractor.extract(emptyList())
        assertEquals(0, emptyFeatures.sampleCount)
        assertEquals(0.0, emptyFeatures.meanAcceleration, 0.001)

        val classifier = RuleBasedMotionClassifier()
        val result = classifier.classify(emptyFeatures)
        assertEquals(EventSeverity.NORMAL, result.severity)
        assertEquals(SuspectedEmergencyType.NONE, result.emergencyType)
    }

    @Test
    fun testSensitivityLevelsCalibrateThresholds() {
        val features = MotionFeatures(
            windowDurationMs = 3000L,
            sampleCount = 120,
            meanAcceleration = 10.2,
            maxAcceleration = 2.25 * MotionConstants.STANDARD_GRAVITY_MS2,
            minAcceleration = 0.50 * MotionConstants.STANDARD_GRAVITY_MS2,
            peakGForce = 2.25,
            stdDev = 3.8,
            variance = 14.44,
            rms = 10.9,
            maxJerk = 42.0,
            signalMagnitudeArea = 6.5,
            freeFallDurationMs = 140L,
            impactDurationMs = 80L,
            orientationChangeDeg = 48.0,
            postImpactInactivityMs = 1500L,
            postImpactStdDev = 0.4
        )

        val classifier = RuleBasedMotionClassifier()
        val highResult = classifier.classify(features, DetectionSensitivity.HIGH)
        val lowResult = classifier.classify(features, DetectionSensitivity.LOW)

        assertEquals(EventSeverity.POTENTIALLY_CRITICAL, highResult.severity)
        assertNotEquals(EventSeverity.POTENTIALLY_CRITICAL, lowResult.severity)
    }

    @Test
    fun testPluggableClassifierEngineSupportsFutureEdgeModelSwap() {
        val customMlStub = object : MotionClassifierEngine {
            override val classifierId: String = "future-tflite-fall-v2"
            override fun classify(
                features: MotionFeatures,
                sensitivity: DetectionSensitivity,
                fusionContext: SensorFusionContext,
                shakeToSosEnabled: Boolean
            ): MotionClassificationResult {
                return MotionClassificationResult(
                    emergencyType = SuspectedEmergencyType.FALL,
                    severity = EventSeverity.POTENTIALLY_CRITICAL,
                    confidence = 0.94f,
                    features = features,
                    rationale = "ML model inference stub",
                    classifierId = classifierId
                )
            }
        }

        val preprocessor = SensorPreprocessor()
        var ts = 1_000_000_000L
        repeat(20) {
            preprocessor.ingestAccelerometer(0f, 0f, 9.81f, ts)
            ts += 20_000_000L
        }
        val features = MotionFeatureExtractor.extract(preprocessor.getRecentAccelWindow())
        val output = customMlStub.classify(features)

        assertEquals("future-tflite-fall-v2", output.classifierId)
        assertEquals(0.94f, output.confidence, 0.001f)
    }

    @Test
    fun testDeliveryLifecycleStatesAreDistinct() {
        val states = setOf(
            EmergencyLifecycleConstants.SOS_NOT_TRIGGERED,
            EmergencyLifecycleConstants.SOS_GENERATED,
            EmergencyLifecycleConstants.SOS_QUEUED_OFFLINE,
            EmergencyLifecycleConstants.SOS_TRANSMITTED,
            EmergencyLifecycleConstants.SOS_DELIVERED,
            EmergencyLifecycleConstants.SOS_FAILED
        )
        assertEquals(6, states.size)
    }
}
