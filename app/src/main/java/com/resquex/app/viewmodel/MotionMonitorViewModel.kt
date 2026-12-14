package com.resquex.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.resquex.app.data.EmergencyEventEntity
import com.resquex.app.emergency.ActiveEmergencyAlert
import com.resquex.app.emergency.EmergencyDetectionCoordinator
import com.resquex.app.emergency.MotionSettings
import com.resquex.app.motion.DetectionSensitivity
import com.resquex.app.motion.MotionMonitoringState
import com.resquex.app.motion.SuspectedEmergencyType
import com.resquex.app.service.MotionMonitoringService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * ViewModel exposing accelerometer monitoring, settings, active SOS countdown,
 * offline/online sync status, and developer sensor diagnostics to Jetpack Compose UI.
 */
class MotionMonitorViewModel(application: Application) : AndroidViewModel(application) {

    private val coordinator = EmergencyDetectionCoordinator.getInstance(application)

    val monitoringState: StateFlow<MotionMonitoringState> = coordinator.monitoringState
    val settings: StateFlow<MotionSettings> = coordinator.preferences.settings
    val activeAlert: StateFlow<ActiveEmergencyAlert?> = coordinator.activeAlert
    val lastEscalatedEvent: StateFlow<EmergencyEventEntity?> = coordinator.lastEscalatedEvent
    val isOnline: StateFlow<Boolean> = coordinator.connectivityMonitor.isOnline
    val recentEvents: Flow<List<EmergencyEventEntity>> = coordinator.recentEvents

    fun acceptConsentAndStart() {
        coordinator.updateSettings {
            it.copy(consentAccepted = true, autoDetectionEnabled = true)
        }
        startProtection()
    }

    fun toggleAutoDetection(enabled: Boolean) {
        coordinator.updateSettings { it.copy(autoDetectionEnabled = enabled) }
        if (enabled) {
            startProtection()
        } else {
            stopProtection()
        }
    }

    fun toggleBackgroundMonitoring(enabled: Boolean) {
        coordinator.updateSettings { it.copy(backgroundMonitoringEnabled = enabled) }
        if (settings.value.autoDetectionEnabled) {
            if (enabled) {
                MotionMonitoringService.startService(getApplication())
            } else {
                MotionMonitoringService.stopService(getApplication())
                coordinator.startMotionMonitoring()
                coordinator.motionSensorManager.updateBackgroundStatus(
                    isBackgroundActive = false,
                    message = "In-app foreground monitoring only (background service disabled by user)"
                )
            }
        }
    }

    fun toggleShakeToSos(enabled: Boolean) {
        coordinator.updateSettings { it.copy(shakeToSosEnabled = enabled) }
    }

    fun setSensitivity(sensitivity: DetectionSensitivity) {
        coordinator.updateSettings { it.copy(sensitivity = sensitivity) }
    }

    fun setCountdownSeconds(seconds: Int) {
        coordinator.updateSettings { it.copy(countdownSeconds = seconds) }
    }

    fun updateEmergencyContact(phone: String, autoSms: Boolean) {
        coordinator.updateSettings {
            it.copy(emergencyContactNumber = phone, autoSmsOnTimeout = autoSms)
        }
    }

    fun updateBackendUrl(url: String) {
        coordinator.updateSettings { it.copy(backendBaseUrl = url) }
    }

    fun setDiagnosticsMode(active: Boolean) {
        coordinator.motionSensorManager.setDiagnosticsHighRate(active)
    }

    fun confirmEmergencyNow() {
        coordinator.confirmEmergencyNow()
    }

    fun cancelFalseAlarm() {
        coordinator.cancelFalseAlarm()
    }

    fun dismissLastEscalatedBanner() {
        coordinator.dismissLastEscalatedBanner()
    }

    fun syncPendingEventsNow() {
        coordinator.syncPendingEventsNow()
    }

    fun triggerSimulatedAlert(type: SuspectedEmergencyType) {
        coordinator.triggerSimulatedTestAlert(type)
    }

    fun isBatteryOptimizationIgnored(): Boolean {
        return MotionMonitoringService.isIgnoringBatteryOptimizations(getApplication())
    }

    private fun startProtection() {
        val currentSettings = coordinator.preferences.settings.value
        if (currentSettings.backgroundMonitoringEnabled) {
            val serviceStarted = MotionMonitoringService.startService(getApplication())
            if (!serviceStarted) {
                coordinator.startMotionMonitoring()
                coordinator.motionSensorManager.updateBackgroundStatus(
                    isBackgroundActive = false,
                    message = "Foreground service unavailable; active only while app is open."
                )
            }
        } else {
            coordinator.startMotionMonitoring()
            coordinator.motionSensorManager.updateBackgroundStatus(
                isBackgroundActive = false,
                message = "In-app monitoring active (background service disabled)"
            )
        }
    }

    private fun stopProtection() {
        MotionMonitoringService.stopService(getApplication())
        coordinator.stopMotionMonitoring()
    }
}
