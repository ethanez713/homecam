package com.homecam.app.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import com.homecam.app.MainActivity
import com.homecam.app.R

/** What the camera phone's own notification shade says: that it is running, who is watching, that it has stopped seeing. */
class CameraNotifications(
    private val service: Service,
    private val alias: () -> String,
    private val privacyOn: () -> Boolean,
) {
    private val manager get() = service.getSystemService(NotificationManager::class.java)

    fun createChannels() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Camera",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = "Shows whether the camera is running and who is watching" }
        val paused = NotificationChannel(
            PAUSED_CHANNEL_ID,
            "Camera paused",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply { description = "Shown when the camera has stopped producing frames" }
        manager.createNotificationChannel(channel)
        manager.createNotificationChannel(paused)
    }

    /**
     * Both types, or Android silences the microphone whenever the app is not on screen:
     * sound detection hears zeros and a viewer hears nothing. Whether the microphone is
     * actually opened is still the owner's setting.
     */
    fun enterForeground(viewerLabel: String?) {
        val notification = status(viewerLabel)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            service.startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            service.startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** §2.7: while a session is live the camera device itself says so, unmissably. */
    fun showStatus(viewerLabel: String?) = manager.notify(NOTIFICATION_ID, status(viewerLabel))

    fun showDetectionReminder() =
        manager.notify(REMINDER_NOTIFICATION_ID, ongoing("Armed and detecting — this camera is watching."))

    fun showPaused() = manager.notify(PAUSED_NOTIFICATION_ID, paused())

    fun cancelPaused() = manager.cancel(PAUSED_NOTIFICATION_ID)

    private fun status(viewerLabel: String?) = ongoing(statusBody(privacyOn(), viewerLabel))

    private fun ongoing(body: String): Notification {
        val open = PendingIntent.getActivity(
            service, 0, Intent(service, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(service, CHANNEL_ID)
            .setContentTitle(alias())
            .setContentText(body)
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun paused(): Notification {
        val open = PendingIntent.getActivity(
            service,
            PAUSED_NOTIFICATION_ID,
            ResumeCameraActivity.intent(service),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(service, PAUSED_CHANNEL_ID)
            .setContentTitle("Camera paused — tap to resume")
            .setContentText("The camera stopped producing frames.")
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_ERROR)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "homecam.camera"
        private const val PAUSED_CHANNEL_ID = "homecam.camera.paused"
        private const val NOTIFICATION_ID = 1
        private const val REMINDER_NOTIFICATION_ID = 2
        private const val PAUSED_NOTIFICATION_ID = 4

        fun statusBody(privacyOn: Boolean, viewerLabel: String?): String = when {
            privacyOn -> "Privacy mode"
            viewerLabel == null -> "Watching. No one is connected."
            else -> "● LIVE — $viewerLabel is watching"
        }
    }
}
