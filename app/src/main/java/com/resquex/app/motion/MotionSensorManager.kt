package com.resquex.app.motion

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.resquex.app.util.LocationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Manages Android hardware/virtual motion sensors with:
 * - Adaptive sampling (low-power batched idle -> high-rate impact verification)
 * - Bounded rolling buffers via [SensorPreprocessor]
 * - Multi-sensor fusion via [SensorFusionEngine]
 * - Pluggable Edge AI / baseline classification via [MotionClassifierEngine]
 * - Cooldown & duplicate-event suppression
 */
class MotionSensorManager(
    context: Context,
    private val classifier: MotionClassifierEngine = RuleBasedMotionClassifier(),
    locationHelper: LocationHelper = LocationHelper(context.applicationContext)
) : SensorEventListener {

    companion object {
        private const val TAG = "MotionSensorManager"
        private const val ACTIVE_BURST_HOLD_MS = 6500L
        private const val EVALUATION_INTERVAL_MS = 250L
        private const val UI_SAMPLE_THROTTLE_MS = 80L
        private const val WATCHDOG_TIMEOUT_MS = 6000L
    }

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val preprocessor = SensorPreprocessor()
    private val fusionEngine = SensorFusionEngine(locationHelper)

    private val accelerometer: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravitySensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val linearAccelSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watchdogJob: Job? = null

    private val _state = MutableStateFlow(
        MotionMonitoringState(
            availability = querySensorAvailability()
        )
    )
    val state: StateFlow<MotionMonitoringState> = _state.asStateFlow()

    @Volatile private var isRunning = false
    @Volatile private var sensitivity = DetectionSensitivity.MEDIUM
    @Volatile private var shakeToSosEnabled = false
    @Volatile private var diagnosticsHighRate = false
    @Volatile private var cooldownUntilMs = 0L
    @Volatile private var activeBurstUntilMs = 0L
    @Volatile private var currentMode = SamplingMode.LOW_POWER_IDLE
    @Volatile private var lastEvaluationMs = 0L
    @Volatile private var lastUiPublishMs = 0L
    @Volatile private var lastSensorEventWallMs = 0L
    @Volatile private var onEmergencyCandidate: ((MotionClassificationResult) -> Unit)? = null

    fun querySensorAvailability(): SensorAvailability {
        val accel = accelerometer
        return SensorAvailability(
            hasAccelerometer = accel != null,
            hasGyroscope = gyroscope != null,
            hasGravitySensor = gravitySensor != null,
            hasLinearAccelerationSensor = linearAccelSensor != null,
            accelerometerName = accel?.name ?: "Unavailable",
            accelerometerVendor = accel?.vendor ?: "Unknown",
            maxRangeMs2 = accel?.maximumRange ?: 0f,
            minDelayUs = accel?.minDelay ?: 0,
            resolution = accel?.resolution ?: 0f
        )
    }

    fun updateConfiguration(
        sensitivity: DetectionSensitivity,
        shakeToSosEnabled: Boolean
    ) {
        this.sensitivity = sensitivity
        this.shakeToSosEnabled = shakeToSosEnabled
        _state.value = _state.value.copy(
            sensitivity = sensitivity,
            shakeToSosEnabled = shakeToSosEnabled
        )
    }

    fun setDiagnosticsHighRate(enabled: Boolean) {
        if (diagnosticsHighRate == enabled) return
        diagnosticsHighRate = enabled
        if (isRunning) {
            val targetMode = if (enabled) SamplingMode.ACTIVE_MONITORING else SamplingMode.LOW_POWER_IDLE
            switchSamplingMode(targetMode)
        }
    }

    fun updateBackgroundStatus(isBackgroundActive: Boolean, message: String) {
        _state.value = _state.value.copy(
            isBackgroundServiceActive = isBackgroundActive,
            backgroundStatusMessage = message
        )
    }

    /**
     * Marks a cooldown period to avoid repeated alerts for the same physical incident.
     */
    fun triggerCooldown(durationMs: Long = MotionConstants.DEFAULT_COOLDOWN_MS) {
        cooldownUntilMs = System.currentTimeMillis() + durationMs
        _state.value = _state.value.copy(cooldownRemainingMs = durationMs)
    }

    fun startMonitoring(onCandidateDetected: (MotionClassificationResult) -> Unit): Boolean {
        onEmergencyCandidate = onCandidateDetected
        val availability = querySensorAvailability()
        if (!availability.isMonitoringSupported || sensorManager == null) {
            _state.value = _state.value.copy(
                availability = availability,
                isMonitoringEnabled = false,
                isRunning = false,
                sensorWarning = "Hardware accelerometer is unavailable on this device. Manual SOS remains active."
            )
            return false
        }

        if (isRunning) {
            return true
        }

        preprocessor.reset()
        startSensorThread()

        val initialMode = if (diagnosticsHighRate) SamplingMode.ACTIVE_MONITORING else SamplingMode.LOW_POWER_IDLE
        val registered = registerSensorsForMode(initialMode)
        if (!registered) {
            stopSensorThread()
            _state.value = _state.value.copy(
                availability = availability,
                isMonitoringEnabled = false,
                isRunning = false,
                sensorWarning = "Unable to register accelerometer listener."
            )
            return false
        }

        isRunning = true
        currentMode = initialMode
        lastSensorEventWallMs = System.currentTimeMillis()
        startWatchdog()

        val fusionCtx = fusionEngine.buildContext(availability, emptyList())
        _state.value = _state.value.copy(
            isMonitoringEnabled = true,
            isRunning = true,
            availability = availability,
            samplingMode = initialMode,
            fusionContext = fusionCtx,
            sensorWarning = null
        )
        Log.i(TAG, "Started accelerometer monitoring in mode=${initialMode.name}")
        return true
    }

    fun stopMonitoring() {
        if (!isRunning) {
            _state.value = _state.value.copy(
                isMonitoringEnabled = false,
                isRunning = false
            )
            return
        }
        isRunning = false
        watchdogJob?.cancel()
        watchdogJob = null
        try {
            sensorManager?.unregisterListener(this)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering sensor listener", e)
        }
        stopSensorThread()
        preprocessor.reset()

        _state.value = _state.value.copy(
            isMonitoringEnabled = false,
            isRunning = false,
            isBackgroundServiceActive = false,
            backgroundStatusMessage = "Motion monitoring stopped",
            measuredSampleRateHz = 0f,
            cooldownRemainingMs = 0L
        )
        Log.i(TAG, "Stopped accelerometer monitoring")
    }

    /**
     * Allows unit/UI/diagnostics evaluation of synthetic or replayed sensor samples using the exact
     * same preprocessing, feature extraction, and classification pipeline.
     */
    fun processSyntheticSample(
        x: Float,
        y: Float,
        z: Float,
        timestampNs: Long,
        gyroX: Float? = null,
        gyroY: Float? = null,
        gyroZ: Float? = null
    ): MotionClassificationResult? {
        val nowMs = System.currentTimeMillis()
        if (gyroX != null && gyroY != null && gyroZ != null) {
            preprocessor.ingestGyroscope(gyroX, gyroY, gyroZ, timestampNs, nowMs)
        }
        val reading = preprocessor.ingestAccelerometer(x, y, z, timestampNs, nowMs) ?: return null
        val accelWindow = preprocessor.getRecentAccelWindow()
        val gyroWindow = preprocessor.getRecentGyroWindow()
        val fusionCtx = fusionEngine.buildContext(querySensorAvailability(), gyroWindow)
        val features = MotionFeatureExtractor.extract(accelWindow, gyroWindow, fusionCtx)
        val result = classifier.classify(features, sensitivity, fusionCtx, shakeToSosEnabled)
        _state.value = _state.value.copy(
            latestReading = reading,
            recentMagnitudes = preprocessor.getRecentMagnitudes(),
            latestClassification = result,
            fusionContext = fusionCtx
        )
        return result
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isRunning || event == null) return
        val values = event.values
        if (values == null || values.size < 3) return

        val nowMs = System.currentTimeMillis()
        lastSensorEventWallMs = nowMs

        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY -> {
                preprocessor.updateHardwareGravity(values[0], values[1], values[2], event.timestamp)
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                preprocessor.updateHardwareLinearAcceleration(values[0], values[1], values[2], event.timestamp)
            }
            Sensor.TYPE_GYROSCOPE -> {
                preprocessor.ingestGyroscope(values[0], values[1], values[2], event.timestamp, nowMs)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val reading = preprocessor.ingestAccelerometer(
                    values[0], values[1], values[2], event.timestamp, nowMs
                ) ?: return

                handleAccelerometerSample(reading, nowMs)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_ACCELEROMETER && accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
            _state.value = _state.value.copy(
                sensorWarning = "Accelerometer reporting unreliable accuracy; detection confidence may be reduced."
            )
        } else if (sensor?.type == Sensor.TYPE_ACCELEROMETER) {
            _state.value = _state.value.copy(sensorWarning = null)
        }
    }

    private fun handleAccelerometerSample(reading: AccelerometerReading, nowMs: Long) {
        // Adaptive sampling escalation: wake up to 50 Hz if notable motion occurs
        val notableMotion = reading.gForce > 1.55 || reading.gForce < 0.65 || reading.linearMagnitude > 5.8
        if (notableMotion) {
            activeBurstUntilMs = nowMs + ACTIVE_BURST_HOLD_MS
            if (currentMode == SamplingMode.LOW_POWER_IDLE) {
                switchSamplingMode(SamplingMode.ACTIVE_MONITORING)
            }
        } else if (!diagnosticsHighRate &&
            currentMode != SamplingMode.LOW_POWER_IDLE &&
            nowMs > activeBurstUntilMs
        ) {
            switchSamplingMode(SamplingMode.LOW_POWER_IDLE)
        }

        // Throttled UI telemetry publication
        val shouldPublishUi = (nowMs - lastUiPublishMs) >= UI_SAMPLE_THROTTLE_MS
        if (shouldPublishUi) {
            lastUiPublishMs = nowMs
            val remainingCooldown = (cooldownUntilMs - nowMs).coerceAtLeast(0L)
            _state.value = _state.value.copy(
                latestReading = reading,
                recentMagnitudes = preprocessor.getRecentMagnitudes(),
                measuredSampleRateHz = preprocessor.estimateSamplingRateHz(),
                cooldownRemainingMs = remainingCooldown,
                sensorWarning = null
            )
        }

        // Periodic sliding-window evaluation during active bursts or diagnostics
        val shouldEvaluate = (diagnosticsHighRate || nowMs <= activeBurstUntilMs) &&
                (nowMs - lastEvaluationMs) >= EVALUATION_INTERVAL_MS

        if (shouldEvaluate) {
            lastEvaluationMs = nowMs
            val accelWindow = preprocessor.getRecentAccelWindow()
            val gyroWindow = preprocessor.getRecentGyroWindow()
            scope.launch {
                val forceGps = notableMotion
                val fusionCtx = fusionEngine.buildContext(_state.value.availability, gyroWindow, forceGpsRefresh = forceGps)
                val features = MotionFeatureExtractor.extract(accelWindow, gyroWindow, fusionCtx)
                val classification = classifier.classify(
                    features = features,
                    sensitivity = sensitivity,
                    fusionContext = fusionCtx,
                    shakeToSosEnabled = shakeToSosEnabled
                )

                _state.value = _state.value.copy(
                    latestClassification = classification,
                    fusionContext = fusionCtx
                )

                if (classification.severity == EventSeverity.POTENTIALLY_CRITICAL &&
                    classification.emergencyType != SuspectedEmergencyType.NONE &&
                    nowMs >= cooldownUntilMs
                ) {
                    // Lock cooldown immediately before invoking callback to prevent duplicate triggers
                    triggerCooldown(MotionConstants.DEFAULT_COOLDOWN_MS)
                    onEmergencyCandidate?.invoke(classification)
                }
            }
        }
    }

    private fun registerSensorsForMode(mode: SamplingMode): Boolean {
        val manager = sensorManager ?: return false
        val accel = accelerometer ?: return false
        val handler = sensorHandler

        // Register primary accelerometer with hardware batching when in LOW_POWER_IDLE
        val latencyUs = if (accel.fifoMaxEventCount > 0) mode.maxReportLatencyUs else 0
        val accelOk = manager.registerListener(this, accel, mode.samplingPeriodUs, latencyUs, handler)
        if (!accelOk) return false

        // Optional auxiliary sensors only active at higher rates in active/diagnostics mode to save power
        if (mode != SamplingMode.LOW_POWER_IDLE) {
            gyroscope?.let { manager.registerListener(this, it, mode.samplingPeriodUs, 0, handler) }
            gravitySensor?.let { manager.registerListener(this, it, mode.samplingPeriodUs, 0, handler) }
            linearAccelSensor?.let { manager.registerListener(this, it, mode.samplingPeriodUs, 0, handler) }
        }
        return true
    }

    @Synchronized
    private fun switchSamplingMode(targetMode: SamplingMode) {
        if (!isRunning || currentMode == targetMode) return
        try {
            sensorManager?.unregisterListener(this)
            if (registerSensorsForMode(targetMode)) {
                currentMode = targetMode
                _state.value = _state.value.copy(samplingMode = targetMode)
                Log.d(TAG, "Switched adaptive sampling mode to ${targetMode.name}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed switching sampling mode", e)
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isRunning) {
                delay(WATCHDOG_TIMEOUT_MS)
                val gapMs = System.currentTimeMillis() - lastSensorEventWallMs
                if (isRunning && gapMs > WATCHDOG_TIMEOUT_MS) {
                    _state.value = _state.value.copy(
                        sensorWarning = "Sensor stream paused or throttled by OS (${gapMs / 1000}s without samples)."
                    )
                }
            }
        }
    }

    private fun startSensorThread() {
        if (sensorThread != null) return
        sensorThread = HandlerThread("ResqueXMotionSensorThread").apply { start() }
        sensorHandler = Handler(sensorThread!!.looper)
    }

    private fun stopSensorThread() {
        sensorThread?.quitSafely()
        try {
            sensorThread?.join(400)
        } catch (_: InterruptedException) {
        }
        sensorThread = null
        sensorHandler = null
    }
}
