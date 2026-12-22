package dev.babymonitor.standby

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

internal interface VideoInput {
    fun start(onFrame: (ByteArray, Long) -> Unit, onError: () -> Unit)
    fun quality(low: Boolean)
    fun stop()
}

// Camera2 may pad rows or interleave U and V. Copy only the requested
// samples and rotate the pixels, so receivers do not need EXIF or metadata.
internal fun cameraPlane(source: ByteBuffer, row: Int, pixel: Int, width: Int, height: Int,
                         dest: ByteArray, offset: Int, stride: Int, w: Int, h: Int, turns: Int) {
    val step = stride * when (turns) {
        0 -> 1
        1 -> h
        2 -> -1
        3 -> -h
        else -> error("Invalid camera orientation")
    }
    val base = source.position()
    for (y in 0 until h) {
        val line = base + (y * height / h) * row
        var index = offset + stride * when (turns) {
            0 -> y * w
            1 -> h - 1 - y
            2 -> (h - y) * w - 1
            else -> (w - 1) * h + y
        }
        for (x in 0 until w) {
            dest[index] = source.get(line + (x * width / w) * pixel)
            index += step
        }
    }
}

private class JpegOutput : ByteArrayOutputStream(16 * 1024) {
    fun erase() { buf.fill(0); reset() }
}

private fun jpeg(image: Image, turns: Int, low: Boolean): ByteArray {
    val scale = minOf(1.0, (if (low) 240.0 else 480.0) / maxOf(image.width, image.height))
    val w = ((image.width * scale).toInt() and -2).coerceAtLeast(2)
    val h = ((image.height * scale).toInt() and -2).coerceAtLeast(2)
    val yuv = ByteArray(w * h * 3 / 2)
    val output = JpegOutput()
    try {
        for ((i, plane) in image.planes.withIndex()) {
            val stride = if (i == 0) 1 else 2
            val start = if (i == 0) 0 else w * h + (2 - i) // NV21 stores V before U.
            cameraPlane(plane.buffer, plane.rowStride, plane.pixelStride,
                image.width / stride, image.height / stride, yuv, start, stride, w / stride, h / stride, turns)
        }
        val width = if (turns % 2 == 0) w else h
        val height = if (turns % 2 == 0) h else w
        val picture = YuvImage(yuv, ImageFormat.NV21, width, height, null)
        val bounds = Rect(0, 0, width, height)
        check(picture.compressToJpeg(bounds, if (low) 38 else 55, output))
        if (output.size() > MAX_JPEG) {
            output.erase()
            check(picture.compressToJpeg(bounds, 26, output))
        }
        check(output.size() in 1..MAX_JPEG)
        return output.toByteArray()
    } finally {
        yuv.fill(0)
        output.erase()
    }
}

/** Constructing the local capability does not open a camera. Each interval
 * of demand owns its reader, thread and callbacks, including during handoff. */
internal class CameraFeed(context: Context) : VideoInput {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var active: Stream? = null
    @Volatile private var reduced = false

    override fun quality(low: Boolean) { reduced = low }

    override fun start(onFrame: (ByteArray, Long) -> Unit, onError: () -> Unit) {
        stop()
        val next = Stream(onFrame, onError)
        active = next
        next.start()
    }

    override fun stop() {
        reduced = false
        val stream = active ?: return
        active = null
        stream.close()
    }

    private inner class Stream(
        private val deliver: (ByteArray, Long) -> Unit,
        private val onError: () -> Unit
    ) {
        private val thread = HandlerThread("monitor-camera").apply { start() }
        private val worker = Handler(thread.looper)
        private val inFlight = AtomicBoolean()
        @Volatile private var closed = false
        private var reader: ImageReader? = null
        private var device: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        private var nextAt = 0L
        private val timeout = Runnable {
            if (active === this) {
                stop()
                onError()
            }
        }

        fun start() {
            main.postDelayed(timeout, 6000)
            worker.post { guarded { open() } }
        }

        private fun guarded(action: () -> Unit) {
            if (closed) return
            try { action() } catch (_: Exception) { main.post(timeout) }
        }

        private fun open() {
            val cameras = checkNotNull(app.getSystemService(CameraManager::class.java))
            val ids = cameras.cameraIdList
            val id = ids.firstOrNull {
                cameras.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: ids.first()
            val info = cameras.getCameraCharacteristics(id)
            val map = checkNotNull(info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP])
            val size = map.getOutputSizes(ImageFormat.YUV_420_888)
                .filter { maxOf(it.width, it.height) <= 1280 }
                .minBy { abs(it.width - 640) + abs(it.height - 480) }
            val images = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            reader = images
            val sensor = (info[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0) / 90
            val front = info[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
            val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            images.setOnImageAvailableListener({ source ->
                guarded {
                    source.acquireLatestImage()?.use { image ->
                        val now = SystemClock.elapsedRealtime()
                        if (now < nextAt || inFlight.get()) return@use
                        val low = reduced
                        nextAt = now + if (low) 650 else 250
                        val rotation = display?.rotation ?: 0
                        val turns = (sensor + (if (front) rotation else -rotation) + 4) % 4
                        val frame = jpeg(image, turns, low)
                        inFlight.set(true)
                        main.post {
                            inFlight.set(false)
                            if (active === this) {
                                main.removeCallbacks(timeout)
                                main.postDelayed(timeout, 5000)
                                deliver(frame, now)
                            } else frame.fill(0)
                        }
                    }
                }
            }, worker)
            if (closed) return
            if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                error("Camera permission required")
            // A late open must still reach a live looper after the worker stops.
            cameras.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) return camera.close()
                    worker.post {
                        if (closed) camera.close()
                        else guarded {
                            device = camera
                            stream(camera, images, info)
                        }
                    }
                }
                override fun onError(camera: CameraDevice, error: Int) = failed(camera)
                override fun onDisconnected(camera: CameraDevice) = failed(camera)
                private fun failed(camera: CameraDevice) {
                    camera.close()
                    timeout.run()
                }
            }, main)
        }

        @Suppress("DEPRECATION")
        private fun stream(camera: CameraDevice, images: ImageReader, info: CameraCharacteristics) {
            val target = images.surface
            camera.createCaptureSession(listOf(target), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed) return s.close()
                    session = s
                    guarded {
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        request.addTarget(target)
                        info[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                            ?.filter { it.upper >= 5 }
                            ?.minByOrNull { it.upper + it.lower }
                            ?.let { request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                        s.setRepeatingRequest(request.build(), null, worker)
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    s.close()
                    main.post(timeout)
                }
            }, worker)
        }

        fun close() {
            closed = true
            main.removeCallbacks(timeout)
            worker.post {
                runCatching { session?.close() }
                runCatching { device?.close() }
                runCatching { reader?.close() }
                thread.quitSafely()
            }
        }
    }
}
