package dev.babymonitor.check

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.provider.Settings

internal class Alerts(private val app: Context) {
    private val notifications = app.getSystemService(NotificationManager::class.java)!!
    private val audio = app.getSystemService(AudioManager::class.java)!!

    init {
        notifications.createNotificationChannels(listOf(
            NotificationChannel(STATUS, "Test progress", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
            },
            NotificationChannel(ALERT, "Test alarms", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(Settings.System.DEFAULT_ALARM_ALERT_URI, AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            }
        ))
    }

    fun dnd() = when (notifications.currentInterruptionFilter) {
        NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
        NotificationManager.INTERRUPTION_FILTER_NONE -> "total silence"
        NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority only"
        NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms only"
        else -> "unknown"
    }

    fun alarmInfo(): String {
        val volume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val channel = notifications.getNotificationChannel(ALERT)
        val problem = when {
            !notifications.areNotificationsEnabled() -> "Notifications blocked"
            channel == null || channel.importance < NotificationManager.IMPORTANCE_DEFAULT ||
                channel.sound == null -> "Test alarm channel is silent"
            volume == 0 -> "Alarm muted"
            volume * 4 <= max -> "Low alarm volume"
            dnd() != "off" -> "Check Bedtime and DND exceptions"
            else -> null
        }
        return "DND " + dnd() + "  ·  Alarm " + volume + "/" + max +
            (problem?.let { "\n" + it } ?: "")
    }

    private fun builder(channel: String) = Notification.Builder(app, channel)
        .setContentIntent(PendingIntent.getActivity(app, 0,
            Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .setSmallIcon(R.drawable.status)
        .setVisibility(Notification.VISIBILITY_PRIVATE)

    fun progress(monitor: Boolean): Notification {
        val stop = PendingIntent.getService(app, 1, Intent(app, ProbeService::class.java)
            .setAction(ProbeService.STOP), PendingIntent.FLAG_IMMUTABLE)
        return builder(STATUS)
            .setContentTitle(if (monitor) "Monitor test running" else "Test alarm scheduled")
            .setContentText(if (monitor) "Checking microphone and camera" else "Checking screen-off alerts")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop test", stop).build())
            .build()
    }

    fun attempt() {
        notifications.notify(2, builder(ALERT)
            .setContentTitle("Monitor Check · Test alarm")
            .setContentText("Return to the app to confirm whether you heard it.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setTimeoutAfter(8000)
            .setAutoCancel(true)
            .build())
    }

    companion object {
        const val ALERT = "test_alarm"
        private const val STATUS = "test_progress"
    }
}
