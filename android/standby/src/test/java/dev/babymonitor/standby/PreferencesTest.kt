package dev.babymonitor.standby

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as TestSdk

@RunWith(RobolectricTestRunner::class)
@TestSdk(sdk = [26, 37])
class PreferencesTest {
    @Test fun rememberedControlsCannotEnableMonitoring() {
        val app = RuntimeEnvironment.getApplication()
        val store = Store(app)
        val owner = phone()
        val config = Config(SUB, "monitor.example.com", owner.key)
        store.save(config)
        store.alarm = AlarmOptions(30, false, true, false, true)
        store.detector = SoundOptions(-49, 800, 5)
        store.volume = 46
        store.lastMode = SoundMode.AUTO
        store.lastMode = SoundMode.IDLE
        store.monitorName = "  Bedroom  "
        val saved = Store(app)
        val out = object : Output {
            var gain = 0
            override fun volume(percent: Int) { gain = percent }
            override fun play(samples: ShortArray) = error("No playback requested")
            override fun close() {}
        }
        val link = Link(config, "", phone(), saved, {}, {}, output = out)
        assertEquals(46, out.gain)
        assertEquals("Bedroom", saved.monitorName)
        assertEquals(SoundMode.AUTO, saved.lastMode)
        assertEquals(SoundMode.IDLE, link.audio.mode)
        assertEquals(store.alarm, link.watch.options)
        assertFalse(link.watch.armed || link.watching || link.audio.listening)
        link.setVolume(79)
        assertEquals(79, saved.volume)
        val mic = object : Input {
            override var forwarding = false
            override fun health() = "ok"
            override fun start(frame: (ShortArray, Long) -> Unit) = error("Monitoring must stay off")
            override fun close() {}
        }
        val monitor = Link(config.copy(role = MONITOR), "", owner, saved, {}, {}, input = mic)
        assertEquals(SoundOptions(-49, 800, 5), monitor.audio.options)
        assertFalse(mic.forwarding)
        saved.forget()
        assertEquals(AlarmOptions(), saved.alarm)
        assertEquals(100, saved.volume)
        assertEquals("", saved.monitorName)
        assertEquals(SoundMode.IDLE, saved.lastMode)
    }

    @Test fun namesFollowTheApprovedDeviceAndDisappearOnRevocation() {
        val store = Store(RuntimeEnvironment.getApplication())
        val first = phone().key
        val second = phone().key
        store.pin(0, first)
        store.pin(1, second)
        store.rename(0, first, " Desktop ")
        store.rename(1, second, "Phone")
        assertEquals("Desktop", store.name(0, first))
        assertEquals("", store.name(0, second))
        store.pin(0, "")
        store.rename(0, first, "Old")
        store.pin(0, phone().key)
        assertEquals("", store.name(0, store.pinned(0)))
        assertEquals("Phone", store.name(1, second))
        store.pin(1, first)
        assertEquals("", store.name(1, first))
    }

    @Test @TestSdk(sdk = [26])
    @Suppress("DEPRECATION")
    fun onlyNewerMatchingPackagesReachTheInstaller() {
        fun info(code: Int, name: String = "test.app", signer: Int = 1) = PackageInfo().apply {
            packageName = name
            versionCode = code
            versionName = "0.$code"
            signatures = arrayOf(Signature(byteArrayOf(signer.toByte())))
            applicationInfo = ApplicationInfo().apply { minSdkVersion = 26 }
        }
        val installed = info(10)
        assertEquals("0.11", AppUpdate.compatibleRelease(installed, info(11)))
        assertNull(AppUpdate.compatibleRelease(installed, info(10)))
        assertNull(AppUpdate.compatibleRelease(installed, info(9)))
        for (invalid in listOf(info(11, signer = 2), info(11, "other.app"),
            info(11).apply { signatures = null }, info(11).apply { applicationInfo!!.minSdkVersion = 37 })) {
            assertThrows(IllegalArgumentException::class.java) {
                AppUpdate.compatibleRelease(installed, invalid)
            }
        }
    }
}
