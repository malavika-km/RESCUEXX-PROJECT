package com.resquex.app

import com.resquex.app.motion.DetectionSensitivity
import com.resquex.app.motion.EventSeverity
import com.resquex.app.motion.MotionConstants
import com.resquex.app.motion.MotionFeatureExtractor
import com.resquex.app.motion.RuleBasedMotionClassifier
import com.resquex.app.motion.SensorFusionContext
import com.resquex.app.motion.SensorPreprocessor
import com.resquex.app.motion.SuspectedEmergencyType
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class MotionDetectionTest {

    private val classifier = RuleBasedMotionClassifier()
    private val g = MotionConstants.STANDARD_GRAVITY_MS2.toFloat()

    @Test
    fun testPreprocessorMagnitudeGravitySeparationAndBoundedBuffer() {
        val preprocessor = SensorPreprocessor(accelBufferCapacity = 50)

        // Reject NaN/Inf and duplicate timestamps
        assertNull(preprocessor.ingestAccelerometer(Float.NaN, 0f, g, 1_000_000_000L))
        assertNotNull(preprocessor.ingestAccelerometer(3f, 4f, 0f, 1_000_000_000L))
        assertNull(preprocessor.ingestAccelerometer(3f, 4f, 0f, 1_000_000_000L)) // duplicate timestamp

        val sample = preprocessor.getRecentAccelWindow().first()
        assertEquals(5.0, sample.magnitude, 0.001)

        // Fill beyond capacity (50) -> buffer stays bounded
        var ts = 1_020_000_000L
        repeat(120) {
            preprocessor.ingestAccelerometer(0f, 0f, g, ts)
            ts += 20_000_000L
        }
        val window = preprocessor.getRecentAccelWindow(10_000L)
        assertTrue("Buffer capacity must stay bounded at <= 50", window.size <= 50)
        // Stationary gravity should settle near 1g with near-zero linear acceleration
        assertTrue(window.last().linearMagnitude < 0.6)
    }

    @Test
    fun testNormalWalkingAndRunningAreSuppressed() {
        // Walking at ~1.8 Hz (step every ~555ms)
        val walkingResult = simulatePeriodicGait(freqHz = 1.8, ampG = 0.55f, durationMs = 4000L)
        assertEquals(EventSeverity.NORMAL, walkingResult.severity)
        assertEquals(SuspectedEmergencyType.NONE, walkingResult.emergencyType)
        assertTrue("Periodic cadence should be detected", walkingResult.features.periodicStepScore >= 0.50f)

        // Running / stair climbing at ~2.8 Hz (step every ~357ms) with higher peak ~2.4g
        val runningResult = simulatePeriodicGait(freqHz = 2.8, ampG = 1.45f, durationMs = 4000L)
        assertEquals(EventSeverity.NORMAL, runningResult.severity)
        assertEquals(SuspectedEmergencyType.NONE, runningResult.emergencyType)
    }

    @Test
    fun testPlacingPhoneOnTableIsNormal() {
        val preprocessor = SensorPreprocessor()
        var ts = 1_000_000_000L
        // Gentle hand motion then slight 1.35g contact then motionless
        repeat(50) {
            preprocessor.ingestAccelerometer(0.3f, 1.0f, g, ts)
            ts += 20_000_000L
        }
        preprocessor.ingestAccelerometer(0f, 0f, 1.35f * g, ts)
        ts += 20_000_000L
        repeat(90) {
            preprocessor.ingestAccelerometer(0f, 0f, g, ts)
            ts += 20_000_000L
        }

        val features = MotionFeatureExtractor.extract(preprocessor.getRecentAccelWindow())
        val result = classifier.classify(features, DetectionSensitivity.MEDIUM)
        assertEquals(EventSeverity.NORMAL, result.severity)
        assertEquals(SuspectedEmergencyType.NONE, result.emergencyType)
    }

    @Test
    fun testFallDetectionMultiStageSignature() {
        val preprocessor = SensorPreprocessor()
        var ts = 1_000_000_000L

        // 1. Pre-fall upright walking/standing (~1.2s, gravity along Y)
        repeat(60) {
            preprocessor.ingestAccelerometer(0.2f, g, 0.3f, ts)
            ts += 20_000_000L
        }
        // 2. Free-fall / sudden drop (~200ms at 0.35g)
        repeat(10) {
            preprocessor.ingestAccelerometer(0.5f, 0.35f * g, 0.4f, ts)
            ts += 20_000_000L
        }
        // 3. High impact spike (~3.1g)
        preprocessor.ingestAccelerometer(1.8f * g, 2.2f * g, 1.3f * g, ts)
        ts += 20_000_000L
        preprocessor.ingestAccelerometer(1.2f * g, 1.5f * g, 1.0f * g, ts)
        ts += 20_000_000L

        // 4. Post-fall orientation shifted ~90 deg (lying horizontal, gravity now on Z) & 2.0s stillness
        repeat(100) {
            preprocessor.ingestAccelerometer(0.1f, 0.1f, g, ts)
            ts += 20_000_000L
        }

        val features = MotionFeatureExtractor.extract(preprocessor.getRecentAccelWindow())
        val result = classifier.classify(features, DetectionSensitivity.MEDIUM)

        assertEquals(SuspectedEmergencyType.FALL, result.emergencyType)
        assertEquals(EventSeverity.POTENTIALLY_CRITICAL, result.severity)
        assertTrue("Fall confidence should be >= 0.65", result.confidence >= 0.65f)
        assertTrue("Orientation change should exceed 40 deg", features.orientationChangeDeg >= 40.0)
        assertTrue("Post-impact inactivity should be >= 1400ms", features.postImpactInactivityMs >= 1400L)
    }

    @Test
    fun testPhoneDropPickedUpIsNotCriticalEmergency() {
        val preprocessor = SensorPreprocessor()
        var ts = 1_000_000_000L

        // Upright phone
        repeat(40) {
            preprocessor.ingestAccelerometer(0f, g, 0f, ts)
            ts += 20_000_000L
        }
        // Brief free fall (120ms)
        repeat(6) {
            preprocessor.ingestAccelerometer(0.2f, 0.3f * g, 0.2f, ts)
            ts += 20_000_000L
        }
        // Impact + rapid elastic bounce cluster
        preprocessor.ingestAccelerometer(0f, 0f, 3.0f * g, ts); ts += 20_000_000L
        preprocessor.ingestAccelerometer(0f, 0f, 1.1f * g, ts); ts += 40_000_000L
        preprocessor.ingestAccelerometer(0f, 0f, 2.3f * g, ts); ts += 40_000_000L
        preprocessor.ingestAccelerometer(0f, 0f, 2.0f * g, ts); ts += 20_000_000L

        // User immediately picks up phone and walks (continuous linear motion -> no stillness)
        repeat(60) { i ->
            val phase = sin(i * 0.4f) * 3.5f
            preprocessor.ingestAccelerometer(phase, g + phase * 0.6f, 1.5f, ts)
            ts += 20_000_000L
        }

        val features = MotionFeatureExtractor.extract(preprocessor.getRecentAccelWindow())
        val result = classifier.classify(features, DetectionSensitivity.MEDIUM)
        assertNotEquals(
            "Picked-up dropped phone must not escalate as POTENTIALLY_CRITICAL",
            EventSeverity.POTENTIALLY_CRITICAL,
            result.severity
        )
    }

    @Test
    fun testCollisionDetectionWithGpsAndGyroFusion() {
        val preprocessor = SensorPreprocessor()
        var ts = 1_000_000_000L

        // Vehicle cruising smoothly
        repeat(40) {
            preprocessor.ingestAccelerometer(0.1f, g, 0.4f, ts)
            preprocessor.ingestGyroscope(0.05f, 0.05f, 0.05f, ts)
            ts += 20_000_000L
        }
        // Severe collision spike (~4.7g) + rotational shock
        preprocessor.ingestAccelerometer(3.8f * g, 2.2f * g, 1.7f * g, ts)
        preprocessor.ingestGyroscope(4.5f, 3.2f, 2.1f, ts)
        ts += 20_000_000L
        preprocessor.ingestAccelerometer(2.4f * g, 1.5f * g, 1.1f * g, ts)
        ts += 20_000_000L

        // Post-collision vehicle stopped & tilted
        repeat(95) {
            preprocessor.ingestAccelerometer(0.8f * g, 0.5f * g, 0.2f * g, ts)
            preprocessor.ingestGyroscope(0.02f, 0.01f, 0.01f, ts)
            ts += 20_000_000L
        }

        val fusion = SensorFusionContext(
            hasGyroscope = true,
            hasGpsFix = true,
            preImpactSpeedMps = 15.0f, // 54 km/h
            currentSpeedMps = 0.2f,    // stopped
            isDegradedMode = false
        )
        val features = MotionFeatureExtractor.extract(
            preprocessor.getRecentAccelWindow(),
            preprocessor.getRecentGyroWindow(),
            fusion
        )
        val result = classifier.classify(features, DetectionSensitivity.MEDIUM, fusion)

        assertEquals(SuspectedEmergencyType.COLLISION_ACCIDENT, result.emergencyType)
        assertEquals(EventSeverity.POTENTIALLY_CRITICAL, result.severity)
        assertTrue(result.confidence >= 0.75f)
    }

    @Test
    fun testSpeedBreakerBumpWhileMovingIsNotCriticalAccident() {
        val preprocessor = SensorPreprocessor()
        var ts = 1_000_000_000L

        repeat(40) {
            preprocessor.ingestAccelerometer(0.2f, g, 0.5f, ts)
            ts += 20_000_000L
        }
        // Sharp vertical speed-breaker jolt (~3.9g)
        preprocessor.ingestAccelerometer(0.3f, 3.9f * g, 0.4f, ts)
        ts += 20_000_000L

        // Vehicle keeps driving over road vibrations (no post-impact stillness, speed maintained)
        repeat(70) { i ->
            val roadNoise = sin(i * 0.7f) * 2.5f
            preprocessor.ingestAccelerometer(roadNoise, g + roadNoise, 1.2f, ts)
            ts += 20_000_000L
        }

        val fusion = SensorFusionContext(
            hasGyroscope = false,
            hasGpsFix = true,
            preImpactSpeedMps = 11.0f,
            currentSpeedMps = 10.4f,
            isDegradedMode = true
        )
        val features = MotionFeatureExtractor.extract(preprocessor.getRecentAccelWindow(), emptyList(), fusion)
        val result = classifier.classify(features, DetectionSensitivity.MEDIUM, fusion)

        assertNotEquals(
            "Continuing speed-breaker bump must not trigger POTENTIALLY_CRITICAL accident",
            EventSeverity.POTENTIALLY_CRITICAL,
            result.severity
        )
    }

    @Test
    fun testManualShakeToSosGestureAndGuard() {
        val preprocessor = SensorPreprocessor()
        var ts = 1_000_000_000L

        // 7 strong back-and-forth reversals on X axis within ~1.4s
        repeat(70) { i ->
            val dir = if ((i / 5) % 2 == 0) 1f else -1f
            preprocessor.ingestAccelerometer(dir * 2.5f * g, g, 0f, ts)
            ts += 20_000_000L
        }

        val features = MotionFeatureExtractor.extract(preprocessor.getRecentAccelWindow())

        // Disabled -> should NOT trigger MANUAL_SHAKE_SOS
        val disabledResult = classifier.classify(features, DetectionSensitivity.MEDIUM, shakeToSosEnabled = false)
        assertNotEquals(SuspectedEmergencyType.MANUAL_SHAKE_SOS, disabledResult.emergencyType)

        // Enabled -> triggers MANUAL_SHAKE_SOS
        val enabledResult = classifier.classify(features, DetectionSensitivity.MEDIUM, shakeToSosEnabled = true)
        assertEquals(SuspectedEmergencyType.MANUAL_SHAKE_SOS, enabledResult.emergencyType)
        assertEquals(EventSeverity.POTENTIALLY_CRITICAL, enabledResult.severity)
    }

    @Test
    fun testSyntheticBenchmarkConfusionMatrixAndLatency() {
        val startNs = System.nanoTime()

        // 5 positive emergencies (falls + collisions), 6 negative everyday activities
        val cases = listOf(
            // Negatives
            Pair(false, simulatePeriodicGait(1.8, 0.55f, 4000L)),
            Pair(false, simulatePeriodicGait(2.7, 1.35f, 4000L)),
            Pair(false, simulatePeriodicGait(1.5, 0.70f, 4000L)), // stairs
            Pair(false, buildSingleStationaryWindow(1.2f * g)),
            Pair(false, buildMovingVehicleBumpWindow()),
            Pair(false, buildPickedUpDropWindow()),
            // Positives
            Pair(true, buildFallWindow(3.0f)),
            Pair(true, buildFallWindow(2.7f)),
            Pair(true, buildCollisionWindow(4.6f)),
            Pair(true, buildCollisionWindow(4.2f))
        )

        var tp = 0
        var fp = 0
        var tn = 0
        var fn = 0

        for ((isEmergency, result) in cases) {
            val predictedPositive = result.severity == EventSeverity.POTENTIALLY_CRITICAL
            if (isEmergency && predictedPositive) tp++
            else if (!isEmergency && predictedPositive) fp++
            else if (!isEmergency && !predictedPositive) tn++
            else fn++
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val precision = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 0.0
        val recall = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 0.0
        val f1 = if (precision + recall > 0) 2 * precision * recall / (precision + recall) else 0.0

        println("Synthetic Motion Benchmark: TP=$tp FP=$fp TN=$tn FN=$fn Precision=$precision Recall=$recall F1=$f1 ElapsedMs=$elapsedMs")

        assertEquals("Expected zero false positives on synthetic everyday activities", 0, fp)
        assertEquals("Expected zero false negatives on synthetic critical events", 0, fn)
        assertTrue("F1 score must be >= 0.90 on synthetic suite", f1 >= 0.90)
    }

    private fun simulatePeriodicGait(freqHz: Double, ampG: Float, durationMs: Long) =
        run {
            val p = SensorPreprocessor()
            var tMs = 0L
            while (tMs <= durationMs) {
                val tSec = tMs / 1000.0
                val y = g + ampG * g * sin(2.0 * PI * freqHz * tSec).toFloat()
                p.ingestAccelerometer(0.8f, y, 0.6f, 1_000_000_000L + tMs * 1_000_000L)
                tMs += 20L
            }
            val features = MotionFeatureExtractor.extract(p.getRecentAccelWindow())
            classifier.classify(features, DetectionSensitivity.MEDIUM)
        }

    private fun buildSingleStationaryWindow(peakY: Float) = run {
        val p = SensorPreprocessor()
        var ts = 1_000_000_000L
        repeat(30) { p.ingestAccelerometer(0f, g, 0f, ts); ts += 20_000_000L }
        p.ingestAccelerometer(0f, peakY, 0f, ts); ts += 20_000_000L
        repeat(80) { p.ingestAccelerometer(0f, g, 0f, ts); ts += 20_000_000L }
        classifier.classify(MotionFeatureExtractor.extract(p.getRecentAccelWindow()))
    }

    private fun buildMovingVehicleBumpWindow() = run {
        val p = SensorPreprocessor()
        var ts = 1_000_000_000L
        repeat(40) { p.ingestAccelerometer(0.2f, g, 0.3f, ts); ts += 20_000_000L }
        p.ingestAccelerometer(0.4f, 3.85f * g, 0.3f, ts); ts += 20_000_000L
        repeat(70) { i ->
            p.ingestAccelerometer(sin(i * 0.6f) * 2.5f, g + sin(i * 0.6f) * 2.4f, 1.0f, ts)
            ts += 20_000_000L
        }
        val fusion = SensorFusionContext(hasGpsFix = true, preImpactSpeedMps = 12f, currentSpeedMps = 11.2f)
        classifier.classify(MotionFeatureExtractor.extract(p.getRecentAccelWindow(), emptyList(), fusion), DetectionSensitivity.MEDIUM, fusion)
    }

    private fun buildPickedUpDropWindow() = run {
        val p = SensorPreprocessor()
        var ts = 1_000_000_000L
        repeat(35) { p.ingestAccelerometer(0f, g, 0f, ts); ts += 20_000_000L }
        repeat(6) { p.ingestAccelerometer(0.2f, 0.3f * g, 0.2f, ts); ts += 20_000_000L }
        p.ingestAccelerometer(0f, 0f, 3.0f * g, ts); ts += 20_000_000L
        repeat(60) { i ->
            val v = sin(i * 0.45f) * 3.8f
            p.ingestAccelerometer(v, g + v * 0.5f, 1.4f, ts)
            ts += 20_000_000L
        }
        classifier.classify(MotionFeatureExtractor.extract(p.getRecentAccelWindow()))
    }

    private fun buildFallWindow(impactG: Float) = run {
        val p = SensorPreprocessor()
        var ts = 1_000_000_000L
        repeat(50) { p.ingestAccelerometer(0.1f, g, 0.2f, ts); ts += 20_000_000L }
        repeat(10) { p.ingestAccelerometer(0.3f, 0.35f * g, 0.3f, ts); ts += 20_000_000L }
        p.ingestAccelerometer(impactG * 0.6f * g, impactG * 0.7f * g, impactG * 0.4f * g, ts); ts += 20_000_000L
        repeat(95) { p.ingestAccelerometer(0.1f, 0.1f, g, ts); ts += 20_000_000L }
        classifier.classify(MotionFeatureExtractor.extract(p.getRecentAccelWindow()))
    }

    private fun buildCollisionWindow(impactG: Float) = run {
        val p = SensorPreprocessor()
        var ts = 1_000_000_000L
        repeat(40) {
            p.ingestAccelerometer(0.1f, g, 0.3f, ts)
            p.ingestGyroscope(0.04f, 0.04f, 0.04f, ts)
            ts += 20_000_000L
        }
        p.ingestAccelerometer(impactG * 0.85f * g, impactG * 0.5f * g, impactG * 0.3f * g, ts)
        p.ingestGyroscope(4.2f, 3.1f, 2.0f, ts)
        ts += 20_000_000L
        repeat(95) {
            p.ingestAccelerometer(0.8f * g, 0.5f * g, 0.2f * g, ts)
            p.ingestGyroscope(0.01f, 0.01f, 0.01f, ts)
            ts += 20_000_000L
        }
        val fusion = SensorFusionContext(hasGyroscope = true, hasGpsFix = true, preImpactSpeedMps = 14.0f, currentSpeedMps = 0.0f)
        classifier.classify(MotionFeatureExtractor.extract(p.getRecentAccelWindow(), p.getRecentGyroWindow(), fusion), DetectionSensitivity.MEDIUM, fusion)
    }
}
