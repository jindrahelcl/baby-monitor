package dev.babymonitor.check

import android.Manifest
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35, 37])
class ScreenTest {
    private fun View.flatten(): List<View> = listOf(this) +
        if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).flatten() } else emptyList()

    private fun MainActivity.button(text: String) =
        window.decorView.flatten().filterIsInstance<Button>().first { it.text.toString() == text }

    @Test fun noCaptureOnLaunchAndSubscriberNeedsNoCamera() {
        val app = RuntimeEnvironment.getApplication()
        val shadow = shadowOf(app)
        shadow.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            assertNull(shadow.nextStartedService)
            activity.button("Subscriber").performClick()
            activity.button("Schedule test alarm").performClick()
            val request = shadow.nextStartedService
            assertEquals(SUBSCRIBER, request.action)
            assertEquals(20000, request.getLongExtra("duration", -1))
        }
    }

    @Test fun interruptedRunDoesNotRestartAndAlarmRequiresConfirmation() {
        val app = RuntimeEnvironment.getApplication()
        app.results().edit()
            .putString("lastRole", SUBSCRIBER)
            .putString(SUBSCRIBER + "Title", "Did you hear the alarm?")
            .putBoolean(SUBSCRIBER + "Confirm", true).commit()
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.button("No sound").performClick()
            assertEquals("Alarm not heard", app.results().getString(SUBSCRIBER + "Title", null))
            assertFalse(app.results().getBoolean(SUBSCRIBER + "Confirm", true))
            assertNull(shadowOf(app).nextStartedService)
        }
    }
}
