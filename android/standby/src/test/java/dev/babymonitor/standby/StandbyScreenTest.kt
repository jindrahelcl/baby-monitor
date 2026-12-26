package dev.babymonitor.standby

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.Intent
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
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

    @Test fun onlyLocalStartMonitorRequestsTheMicrophoneAndDenialStaysStopped() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        if (android.os.Build.VERSION.SDK_INT >= 37)
            shadowOf(app).denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
        Store(app).save(Config(MONITOR, "monitor.example.com", phone().key))
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use {
            val activity = it.get()
            val shadow = shadowOf(activity)
            assertNull(shadow.lastRequestedPermission)
            val buttons = activity.window.decorView.flatten().filterIsInstance<Button>()
            buttons.single { button -> button.text == "Start monitor" }.performClick()
            val request = shadow.lastRequestedPermission
            assertTrue(Manifest.permission.RECORD_AUDIO in request.requestedPermissions)
            assertFalse(Manifest.permission.CAMERA in request.requestedPermissions)
            if (android.os.Build.VERSION.SDK_INT >= 37)
                assertTrue(Manifest.permission.ACCESS_LOCAL_NETWORK in request.requestedPermissions)
            activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
                IntArray(request.requestedPermissions.size) { PackageManager.PERMISSION_DENIED })
            assertFalse(controller.get().starting)
            assertNull(controller.get().link)
            // Some SDK shadows also enqueue the actionless observer bind.
            // A capture request always has the explicit START action.
            val intents = generateSequence { shadowOf(app).nextStartedService }
            assertFalse(intents.any { requestIntent -> requestIntent.action == StandbyService.START })
        }
    }

    @Test fun onlyVideoStartRequestsTheCameraAndDenialStaysStopped() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        Store(app).save(Config(MONITOR, "monitor.example.com", phone().key))
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use {
            val activity = it.get()
            val shadow = shadowOf(activity)
            assertNull(shadow.lastRequestedPermission)
            activity.window.decorView.flatten().filterIsInstance<Button>()
                .single { button -> button.text == "Start with video" }.performClick()
            val request = shadow.lastRequestedPermission
            assertTrue(Manifest.permission.RECORD_AUDIO in request.requestedPermissions)
            assertTrue(Manifest.permission.CAMERA in request.requestedPermissions)
            activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
                IntArray(request.requestedPermissions.size) { i ->
                    if (request.requestedPermissions[i] == Manifest.permission.CAMERA)
                        PackageManager.PERMISSION_DENIED else PackageManager.PERMISSION_GRANTED
                })
            assertFalse(controller.get().starting)
            assertNull(controller.get().link)
            assertFalse(generateSequence { shadowOf(app).nextStartedService }
                .any { service -> service.action == StandbyService.START })
        }
    }

    @Test fun viewerPreservesThePictureAcrossModesAndClearsItWhenStale() {
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use {
            var stopped = false
            val viewer = VideoPane(it.get(), {}, { stopped = true })
            val image = viewer.flatten().filterIsInstance<ImageView>().single()
            val stop = viewer.flatten().filterIsInstance<Button>().single { b -> b.text == "Stop" }
            viewer.mode(false, false, "Watching live")
            viewer.frame(Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888))
            val picture = image.drawable
            assertNotNull(picture)
            assertEquals(View.GONE, stop.visibility)
            viewer.mode(false, true, "Watching live")
            assertSame(picture, image.drawable)
            viewer.mode(true, false, "Watching live")
            assertSame(picture, image.drawable)
            assertEquals(View.VISIBLE, stop.visibility)
            viewer.frame(null)
            assertNull(image.drawable)
            stop.performClick()
            assertTrue(stopped)
        }
    }

    @Test fun enrolledMonitorStartsDisconnected() {
        val app = RuntimeEnvironment.getApplication()
        Store(app).save(Config(MONITOR, "monitor.example.com", phone().key))
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use {
            val actions = it.get().window.decorView.flatten().filterIsInstance<Button>()
            assertEquals(listOf("Start monitor", "Start with video", "Start standby", "Check for updates"),
                actions.map { button -> button.text.toString() })
        }
    }
}
