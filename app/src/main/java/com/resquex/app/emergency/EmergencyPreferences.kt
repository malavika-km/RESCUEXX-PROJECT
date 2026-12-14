package com.resquex.app.emergency

import android.content.Context
import android.content.SharedPreferences
import com.resquex.app.motion.DetectionSensitivity
import com.resquex.app.motion.MotionConstants
import com.resquex.app.network.OnlineAiService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class MotionSettings(
    val consentAccepted: Boolean = false,
    val autoDetectionEnabled: Boolean = false,
    val backgroundMonitoringEnabled: Boolean = true,
    val shakeToSosEnabled: Boolean = false,
    val sensitivity: DetectionSensitivity = DetectionSensitivity.MEDIUM,
    val countdownSeconds: Int = MotionConstants.DEFAULT_COUNTDOWN_SECONDS,
    val emergencyContactNumber: String = "",
    val autoSmsOnTimeout: Boolean = false,
    val backendBaseUrl: String = OnlineAiService.DEFAULT_BACKEND_URL
)

/**
 * Persists user consent and configuration for automatic accelerometer emergency detection
 * using app-private SharedPreferences.
 */
class EmergencyPreferences(context: Context) {

    companion object {
        private const val PREFS_NAME = "resquex_motion_settings"
        private const val KEY_CONSENT = "consent_accepted"
        private const val KEY_AUTO_ENABLED = "auto_detection_enabled"
        private const val KEY_BG_ENABLED = "background_monitoring_enabled"
        private const val KEY_SHAKE_SOS = "shake_to_sos_enabled"
        private const val KEY_SENSITIVITY = "sensitivity"
        private const val KEY_COUNTDOWN_SEC = "countdown_seconds"
        private const val KEY_EMERGENCY_CONTACT = "emergency_contact_number"
        private const val KEY_AUTO_SMS = "auto_sms_on_timeout"
        private const val KEY_BACKEND_URL = "backend_base_url"
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<MotionSettings> = _settings.asStateFlow()

    private fun load(): MotionSettings {
        val sensName = prefs.getString(KEY_SENSITIVITY, DetectionSensitivity.MEDIUM.name)
        val sensitivity = runCatching {
            DetectionSensitivity.valueOf(sensName ?: DetectionSensitivity.MEDIUM.name)
        }.getOrDefault(DetectionSensitivity.MEDIUM)

        val countdown = prefs.getInt(KEY_COUNTDOWN_SEC, MotionConstants.DEFAULT_COUNTDOWN_SECONDS)
            .coerceIn(MotionConstants.MIN_COUNTDOWN_SECONDS, MotionConstants.MAX_COUNTDOWN_SECONDS)

        return MotionSettings(
            consentAccepted = prefs.getBoolean(KEY_CONSENT, false),
            autoDetectionEnabled = prefs.getBoolean(KEY_AUTO_ENABLED, false),
            backgroundMonitoringEnabled = prefs.getBoolean(KEY_BG_ENABLED, true),
            shakeToSosEnabled = prefs.getBoolean(KEY_SHAKE_SOS, false),
            sensitivity = sensitivity,
            countdownSeconds = countdown,
            emergencyContactNumber = prefs.getString(KEY_EMERGENCY_CONTACT, "") ?: "",
            autoSmsOnTimeout = prefs.getBoolean(KEY_AUTO_SMS, false),
            backendBaseUrl = prefs.getString(KEY_BACKEND_URL, OnlineAiService.DEFAULT_BACKEND_URL)
                ?: OnlineAiService.DEFAULT_BACKEND_URL
        )
    }

    fun update(transform: (MotionSettings) -> MotionSettings) {
        val updated = transform(_settings.value).let { s ->
            s.copy(
                countdownSeconds = s.countdownSeconds.coerceIn(
                    MotionConstants.MIN_COUNTDOWN_SECONDS,
                    MotionConstants.MAX_COUNTDOWN_SECONDS
                ),
                emergencyContactNumber = s.emergencyContactNumber.trim()
            )
        }
        prefs.edit()
            .putBoolean(KEY_CONSENT, updated.consentAccepted)
            .putBoolean(KEY_AUTO_ENABLED, updated.autoDetectionEnabled)
            .putBoolean(KEY_BG_ENABLED, updated.backgroundMonitoringEnabled)
            .putBoolean(KEY_SHAKE_SOS, updated.shakeToSosEnabled)
            .putString(KEY_SENSITIVITY, updated.sensitivity.name)
            .putInt(KEY_COUNTDOWN_SEC, updated.countdownSeconds)
            .putString(KEY_EMERGENCY_CONTACT, updated.emergencyContactNumber)
            .putBoolean(KEY_AUTO_SMS, updated.autoSmsOnTimeout)
            .putString(KEY_BACKEND_URL, updated.backendBaseUrl)
            .apply()
        _settings.value = updated
    }
}
