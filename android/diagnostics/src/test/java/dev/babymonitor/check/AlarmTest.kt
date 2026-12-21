package dev.babymonitor.check

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35, 37])
class AlarmTest {
    @Test fun delayedAlarmLeavesConfirmationPending() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller = Robolectric.buildService(ProbeService::class.java).create()
        try {
            val service = controller.get()
            val manager = service.getSystemService(NotificationManager::class.java)!!
            val request = Intent(app, ProbeService::class.java).setAction(SUBSCRIBER)
                .putExtra("duration", 20000L)
            service.onStartCommand(request, 0, 1)
            assertEquals(SUBSCRIBER, ProbeService.live?.role)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(19))
            assertNull(shadowOf(manager).getNotification(2))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            assertNull(ProbeService.live)
            assertEquals(Notification.CATEGORY_ALARM, shadowOf(manager).getNotification(2).category)
            assertTrue(service.results().getBoolean(SUBSCRIBER + "Confirm", false))
        } finally {
            controller.destroy()
        }
    }

    @Test fun cancellingPreventsDelayedAlert() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(ProbeService::class.java).create()
        try {
            val service = controller.get()
            val manager = service.getSystemService(NotificationManager::class.java)!!
            service.onStartCommand(Intent(app, ProbeService::class.java).setAction(SUBSCRIBER), 0, 1)
            service.onStartCommand(Intent(app, ProbeService::class.java).setAction(ProbeService.STOP), 0, 2)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
            assertNull(ProbeService.live)
            assertNull(shadowOf(manager).getNotification(2))
            assertEquals("Stopped", service.results().getString(SUBSCRIBER + "Title", null))
        } finally {
            controller.destroy()
        }
    }
}
