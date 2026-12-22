package dev.babymonitor.standby

import android.content.ComponentName
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 37])
class StandbyScreenTest {
    private val controller = Robolectric.buildService(StandbyService::class.java)

    @Before fun bindStandby() {
        val service = controller.create().get()
        shadowOf(service.application).setComponentNameAndServiceForBindService(
            ComponentName(service, StandbyService::class.java), service.onBind(Intent()))
    }

    @After fun closeStandby() {
        assertNull(controller.get().link)
        controller.destroy()
    }

    private fun View.flatten(): List<View> = listOf(this) +
        if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).flatten() } else emptyList()

    @Test fun scanningIsExplicitAndLocal() {
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use {
            val activity = it.get()
            val shadow = shadowOf(activity)
            assertNull(shadow.nextStartedActivity)
            activity.window.decorView.flatten().filterIsInstance<Button>().single().performClick()
            val request = shadow.nextStartedActivity
            assertEquals(PrivateScanner::class.java.name, request.component!!.className)
            assertFalse(request.getBooleanExtra("BEEP_ENABLED", true))
            assertFalse(request.getBooleanExtra("BARCODE_IMAGE_ENABLED", true))
        }
    }

    @Test fun privateScannerOpensForQrOnly() {
        val intent = android.content.Intent(RuntimeEnvironment.getApplication(), PrivateScanner::class.java)
            .setAction("com.google.zxing.client.android.SCAN")
            .putExtra("SCAN_FORMATS", "QR_CODE")
            .putExtra("BEEP_ENABLED", false)
        Robolectric.buildActivity(PrivateScanner::class.java, intent).setup().use {
            val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
            assertTrue(it.get().window.attributes.flags and secure != 0)
        }
    }

    @Test fun enrolledMonitorStartsDisconnected() {
        val app = RuntimeEnvironment.getApplication()
        Store(app).save(Config(MONITOR, "monitor.example.com", phone().key))
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use {
            val actions = it.get().window.decorView.flatten().filterIsInstance<Button>()
            assertEquals("Start standby", actions.single().text.toString())
        }
    }
}
