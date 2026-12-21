package dev.babymonitor.check

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

/** Keep reads off the main thread. The UI receives only levels and counts. */
internal class Microphone(
    private val main: Handler,
    private val onLevel: (Long, Int, Int, Boolean?) -> Unit,
    private val onError: (String) -> Unit
) {
    private val stopped = AtomicBoolean()

    @SuppressLint("MissingPermission")
    fun start() = thread(name = "mic-level") {
        val rate = MonitorStats.SAMPLE_RATE
        val pcm = ShortArray(rate / 20)
        var record: AudioRecord? = null
        try {
            val channel = AudioFormat.CHANNEL_IN_MONO
            val format = AudioFormat.ENCODING_PCM_16BIT
            val bytes = AudioRecord.getMinBufferSize(rate, channel, format)
            check(bytes > 0) { "16 kHz audio unavailable" }
            val mic = AudioRecord(MediaRecorder.AudioSource.MIC, rate, channel, format,
                maxOf(bytes * 2, pcm.size * 8))
            record = mic
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            var nextPolicyCheck = 0L
            while (!stopped.get()) {
                val n = mic.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING)
                if (n < 0) error("Microphone read failed")
                if (n == 0) {
                    Thread.sleep(12)
                    continue
                }
                val time = SystemClock.elapsedRealtime()
                val db = MonitorStats.level(pcm, n)
                pcm.fill(0)
                val muted = if (Build.VERSION.SDK_INT >= 29 && time >= nextPolicyCheck) {
                    nextPolicyCheck = time + 500
                    mic.activeRecordingConfiguration?.isClientSilenced
                } else null
                main.post { if (!stopped.get()) onLevel(time, n, db, muted) }
            }
        } catch (e: Exception) {
            main.post { if (!stopped.get()) onError("Microphone unavailable (" + e.javaClass.simpleName + ")") }
        } finally {
            pcm.fill(0)
            record?.release()
        }
    }

    fun stop() { stopped.set(true) }
}

/** A low-resolution stream into a discard-only surface. All callbacks run on the service looper. */
internal class CameraProbe(
    context: Context,
    private val main: Handler,
    private val onFrame: () -> Unit,
    private val onClosed: () -> Unit,
    private val onFailure: (String) -> Unit
) {
    private val manager = context.getSystemService(CameraManager::class.java)!!
    private var reader: ImageReader? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var closing = false

    @SuppressLint("MissingPermission")
    fun start() = guarded {
        val ids = manager.cameraIdList
        val id = ids.firstOrNull {
            manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull() ?: error("No camera")
        val map = manager.getCameraCharacteristics(id)[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
        val size = map!!.getOutputSizes(ImageFormat.YUV_420_888)
            .minBy { abs(it.width * it.height - 640 * 480) }
        val images = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        reader = images
        images.setOnImageAvailableListener({ source ->
            if (!closing) guarded {
                source.acquireLatestImage()?.use { onFrame() }
            }
        }, main)
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closing) return camera.close()
                device = camera
                guarded { stream(camera, images) }
            }
            override fun onDisconnected(camera: CameraDevice) = failed(camera, "Disconnected")
            override fun onError(camera: CameraDevice, error: Int) = failed(camera, "Camera error " + error)
            override fun onClosed(camera: CameraDevice) { onClosed.invoke() }
        }, main)
    }

    private fun failed(camera: CameraDevice, message: String) {
        if (!closing) onFailure(message)
        camera.close()
        close()
    }

    @Suppress("DEPRECATION")
    private fun stream(camera: CameraDevice, images: ImageReader) {
        val target = images.surface
        camera.createCaptureSession(listOf(target), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (closing) return s.close()
                session = s
                guarded {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        .apply { addTarget(target) }.build()
                    s.setRepeatingRequest(request, null, main)
                }
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (!closing) onFailure("Stream configuration failed")
                close()
            }
        }, main)
    }

    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            onFailure(e.javaClass.simpleName)
            close()
        }
    }

    fun close() {
        if (closing) return
        closing = true
        session?.close()
        device?.close()
        reader?.close()
    }
}
