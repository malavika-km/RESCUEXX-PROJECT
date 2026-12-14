package com.resquex.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.resquex.app.MainActivity
import com.resquex.app.R
import com.resquex.app.emergency.EmergencyDetectionCoordinator

/**
 * Foreground service enabling continuous accelerometer motion monitoring when the app is
 * backgrounded or the screen turns off, subject to Android OS and OEM battery restrictions.
 */
class MotionMonitoringService : Service() {

    companion object {
        private const val TAG = "MotionMonitoringService"
        private const val CHANNEL_ID = "resquex_motion_monitoring"
        private const val NOTIFICATION_ID = 4102

        const val ACTION_START = "com.resquex.app.action.START_MOTION_MONITOR"
        const val ACTION_STOP = "com.resquex.app.action.STOP_MOTION_MONITOR"

        fun startService(context: Context): Boolean {
            return try {
                val intent = Intent(context, MotionMonitoringService::class.java).apply {
                    action = ACTION_START
                }
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "Unable to start foreground monitoring service: ${e.message}")
                false
            }
        }

        fun stopService(context: Context) {
            try {
                val intent = Intent(context, MotionMonitoringService::class.java).apply {
                    action = ACTION_STOP
                }
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val coordinator = EmergencyDetectionCoordinator.getInstance(applicationContext)

        if (intent?.action == ACTION_STOP) {
            coordinator.updateSettings { it.copy(autoDetectionEnabled = false) }
            coordinator.stopMotionMonitoring()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Foreground start denied by OS", e)
            coordinator.motionSensorManager.updateBackgroundStatus(
                isBackgroundActive = false,
                message = "Background foreground-service blocked by OS: ${e.message}. Monitoring active in-app only."
            )
            stopSelf()
            return START_NOT_STICKY
        }

        val started = coordinator.startMotionMonitoring()
        if (!started) {
            coordinator.motionSensorManager.updateBackgroundStatus(
                isBackgroundActive = false,
                message = "Accelerometer sensor unavailable; background monitoring stopped."
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val batteryNote = if (isIgnoringBatteryOptimizations(applicationContext)) {
            "Background protection active (Foreground Service)"
        } else {
            "Background protection active (OEM battery optimization enabled — sensor delivery may throttle when screen is off)"
        }
        coordinator.motionSensorManager.updateBackgroundStatus(
            isBackgroundActive = true,
            message = batteryNote
        )
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val coordinator = EmergencyDetectionCoordinator.getInstance(applicationContext)
        if (!coordinator.preferences.settings.value.autoDetectionEnabled) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        val coordinator = EmergencyDetectionCoordinator.getInstance(applicationContext)
        coordinator.motionSensorManager.updateBackgroundStatus(
            isBackgroundActive = false,
            message = "Background service terminated"
        )
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "RESQUE-X Motion Protection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status notification while automatic accelerometer emergency monitoring is active."
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MotionMonitoringService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RESQUE-X Motion Protection Active")
            .setContentText("Monitoring accelerometer locally (offline-capable). Tap to open.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Pause Monitoring", stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
