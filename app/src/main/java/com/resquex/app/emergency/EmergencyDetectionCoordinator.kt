package com.resquex.app.emergency

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.resquex.app.data.EmergencyDatabase
import com.resquex.app.data.EmergencyEventEntity
import com.resquex.app.data.EmergencyEventRepository
import com.resquex.app.motion.MotionClassificationResult
import com.resquex.app.motion.MotionMonitoringState
import com.resquex.app.motion.MotionSensorManager
import com.resquex.app.motion.SuspectedEmergencyType
import com.resquex.app.util.LocationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

data class ActiveEmergencyAlert(
    val eventId: String,
    val classification: MotionClassificationResult,
    val remainingSeconds: Int,
    val totalSeconds: Int,
    val latitude: Double?,
    val longitude: Double?,
    val isOnline: Boolean
)

/**
 * Application-scoped singleton orchestrating:
 * - Accelerometer/fusion monitoring via [MotionSensorManager]
 * - User confirmation countdown (15–30s prototype window)
 * - Audible/haptic alert feedback
 * - Local Room DB persistence via [EmergencyEventRepository]
 * - Offline queueing & online synchronization via [EmergencySosDispatcher]
 */
class EmergencyDetectionCoordinator private constructor(context: Context) {

    companion object {
        private const val TAG = "EmergencyCoordinator"

        @Volatile
        private var INSTANCE: EmergencyDetectionCoordinator? = null

        fun getInstance(context: Context): EmergencyDetectionCoordinator {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: EmergencyDetectionCoordinator(context.applicationContext).also {
                    INSTANCE = it
                }
            }
        }
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val preferences = EmergencyPreferences(appContext)
    private val locationHelper = LocationHelper(appContext)
    private val database = EmergencyDatabase.getDatabase(appContext)
    val eventRepository = EmergencyEventRepository(database.emergencyEventDao())
    val motionSensorManager = MotionSensorManager(appContext, locationHelper = locationHelper)

    val connectivityMonitor: NetworkConnectivityMonitor = NetworkConnectivityMonitor(appContext) {
        scope.launch {
            sosDispatcher.syncPendingEvents()
        }
    }

    val sosDispatcher: EmergencySosDispatcher = EmergencySosDispatcher(
        context = appContext,
        eventRepository = eventRepository,
        preferences = preferences,
        connectivityMonitor = connectivityMonitor
    )

    val monitoringState: StateFlow<MotionMonitoringState> = motionSensorManager.state
    val isOnline: StateFlow<Boolean> = connectivityMonitor.isOnline
    val recentEvents: Flow<List<EmergencyEventEntity>> = eventRepository.observeRecentEvents(50)

    private val _activeAlert = MutableStateFlow<ActiveEmergencyAlert?>(null)
    val activeAlert: StateFlow<ActiveEmergencyAlert?> = _activeAlert.asStateFlow()

    private val _lastEscalatedEvent = MutableStateFlow<EmergencyEventEntity?>(null)
    val lastEscalatedEvent: StateFlow<EmergencyEventEntity?> = _lastEscalatedEvent.asStateFlow()

    private var countdownJob: Job? = null

    init {
        connectivityMonitor.start()
        val settings = preferences.settings.value
        motionSensorManager.updateConfiguration(settings.sensitivity, settings.shakeToSosEnabled)
    }

    fun startMotionMonitoring(): Boolean {
        val settings = preferences.settings.value
        if (!settings.consentAccepted) {
            Log.w(TAG, "Cannot start monitoring before user consent is accepted.")
            return false
        }
        motionSensorManager.updateConfiguration(settings.sensitivity, settings.shakeToSosEnabled)
        return motionSensorManager.startMonitoring { classification ->
            onCandidateEmergencyDetected(classification)
        }
    }

    fun stopMotionMonitoring() {
        motionSensorManager.stopMonitoring()
    }

    fun updateSettings(transform: (MotionSettings) -> MotionSettings) {
        preferences.update(transform)
        val updated = preferences.settings.value
        motionSensorManager.updateConfiguration(updated.sensitivity, updated.shakeToSosEnabled)
    }

    /**
     * Triggers an immediate simulated event for diagnostics / physical-device validation testing
     * without requiring a real dangerous fall or vehicle collision.
     */
    fun triggerSimulatedTestAlert(type: SuspectedEmergencyType = SuspectedEmergencyType.FALL) {
        val sampleFeatures = com.resquex.app.motion.MotionFeatures(
            windowDurationMs = 3000L,
            sampleCount = 150,
            meanAcceleration = 11.4,
            maxAcceleration = if (type == SuspectedEmergencyType.COLLISION_ACCIDENT) 44.1 else 29.4,
            minAcceleration = 3.2,
            peakGForce = if (type == SuspectedEmergencyType.COLLISION_ACCIDENT) 4.5 else 3.0,
            stdDev = 6.2,
            variance = 38.4,
            rms = 13.0,
            maxJerk = 95.0,
            signalMagnitudeArea = 10.5,
            freeFallDurationMs = 180L,
            impactDurationMs = 110L,
            orientationChangeDeg = 68.0,
            postImpactInactivityMs = 1800L,
            postImpactStdDev = 0.35
        )
        val result = MotionClassificationResult(
            emergencyType = type,
            severity = com.resquex.app.motion.EventSeverity.POTENTIALLY_CRITICAL,
            confidence = 0.86f,
            features = sampleFeatures,
            rationale = "Simulated ${type.displayName} validation test.",
            classifierId = "simulated-validation-test"
        )
        onCandidateEmergencyDetected(result)
    }

    private fun onCandidateEmergencyDetected(classification: MotionClassificationResult) {
        // Prevent duplicate concurrent confirmation overlays
        if (_activeAlert.value != null) return

        val settings = preferences.settings.value
        val totalSeconds = settings.countdownSeconds
        val location = runCatching { locationHelper.getCurrentLocation() }.getOrNull()
        val onlineNow = connectivityMonitor.checkCurrentOnline()
        val eventId = UUID.randomUUID().toString()

        val initialRecord = EmergencyEventEntity(
            eventId = eventId,
            timestampMs = classification.timestampMs,
            suspectedType = classification.emergencyType.name,
            severity = classification.severity.name,
            peakAccelerationMs2 = classification.features.maxAcceleration,
            peakGForce = classification.features.peakGForce,
            confidence = classification.confidence,
            durationMs = classification.features.windowDurationMs,
            latitude = location?.latitude,
            longitude = location?.longitude,
            locationAccuracyMeters = location?.accuracy,
            locationTimestampMs = location?.time,
            connectivityStatus = if (onlineNow) "ONLINE" else "OFFLINE",
            confirmationStatus = EmergencyLifecycleConstants.CONFIRM_PENDING,
            sosActivationStatus = EmergencyLifecycleConstants.SOS_GENERATED,
            communicationChannel = EmergencyLifecycleConstants.CHANNEL_NONE,
            syncStatus = EmergencyLifecycleConstants.SYNC_PENDING,
            notes = classification.rationale
        )

        scope.launch {
            eventRepository.upsertEvent(initialRecord)
        }

        _activeAlert.value = ActiveEmergencyAlert(
            eventId = eventId,
            classification = classification,
            remainingSeconds = totalSeconds,
            totalSeconds = totalSeconds,
            latitude = location?.latitude,
            longitude = location?.longitude,
            isOnline = onlineNow
        )

        playUrgentAlertCue()
        startCountdown(initialRecord, totalSeconds)
    }

    private fun startCountdown(record: EmergencyEventEntity, totalSeconds: Int) {
        countdownJob?.cancel()
        countdownJob = scope.launch {
            var remaining = totalSeconds
            while (remaining > 0) {
                delay(1000L)
                remaining--
                val current = _activeAlert.value ?: return@launch
                if (current.eventId != record.eventId) return@launch
                _activeAlert.value = current.copy(remainingSeconds = remaining)
                if (remaining in 1..5) {
                    playTickCue()
                }
            }
            // Countdown expired without user response -> auto-escalate per enabled settings
            escalateAlert(record, EmergencyLifecycleConstants.CONFIRM_AUTO_TIMEOUT)
        }
    }

    fun confirmEmergencyNow() {
        val current = _activeAlert.value ?: return
        countdownJob?.cancel()
        scope.launch {
            val existing = eventRepository.getEventById(current.eventId) ?: return@launch
            escalateAlert(existing, EmergencyLifecycleConstants.CONFIRM_USER)
        }
    }

    fun cancelFalseAlarm() {
        val current = _activeAlert.value ?: return
        countdownJob?.cancel()
        _activeAlert.value = null
        motionSensorManager.triggerCooldown()

        scope.launch {
            val existing = eventRepository.getEventById(current.eventId)
            if (existing != null) {
                val cancelled = existing.copy(
                    confirmationStatus = EmergencyLifecycleConstants.CONFIRM_CANCELLED,
                    sosActivationStatus = EmergencyLifecycleConstants.SOS_NOT_TRIGGERED,
                    syncStatus = EmergencyLifecycleConstants.SYNC_LOCAL_ONLY,
                    notes = "${existing.notes} | Cancelled by user as false alarm.",
                    updatedAtMs = System.currentTimeMillis()
                )
                eventRepository.upsertEvent(cancelled)
            }
        }
    }

    fun dismissLastEscalatedBanner() {
        _lastEscalatedEvent.value = null
    }

    fun syncPendingEventsNow() {
        scope.launch {
            sosDispatcher.syncPendingEvents()
        }
    }

    private suspend fun escalateAlert(
        record: EmergencyEventEntity,
        confirmationStatus: String
    ) {
        _activeAlert.value = null
        motionSensorManager.triggerCooldown()

        val freshLocation = runCatching { locationHelper.getCurrentLocation() }.getOrNull()
        val updatedRecord = record.copy(
            confirmationStatus = confirmationStatus,
            latitude = freshLocation?.latitude ?: record.latitude,
            longitude = freshLocation?.longitude ?: record.longitude,
            locationAccuracyMeters = freshLocation?.accuracy ?: record.locationAccuracyMeters,
            locationTimestampMs = freshLocation?.time ?: record.locationTimestampMs,
            updatedAtMs = System.currentTimeMillis()
        )
        val dispatched = sosDispatcher.dispatchEscalatedEvent(updatedRecord)
        _lastEscalatedEvent.value = dispatched
    }

    private fun playUrgentAlertCue() {
        try {
            vibratePattern(longArrayOf(0, 350, 150, 350, 150, 450))
            val tone = ToneGenerator(AudioManager.STREAM_ALARM, 90)
            tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
            scope.launch {
                delay(750L)
                runCatching { tone.release() }
            }
        } catch (_: Exception) {
        }
    }

    private fun playTickCue() {
        try {
            vibratePattern(longArrayOf(0, 120))
        } catch (_: Exception) {
        }
    }

    private fun vibratePattern(timings: LongArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(timings, -1))
        } else {
            @Suppress("DEPRECATION")
            val vibrator = appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createWaveform(timings, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(timings, -1)
            }
        }
    }
}
