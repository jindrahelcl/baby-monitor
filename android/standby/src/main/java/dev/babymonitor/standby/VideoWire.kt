package dev.babymonitor.standby

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.Executors

internal const val VIDEO = "jpg1"
internal const val VIDEO_TAG = 0x56
private const val PART = 2000
private const val PARTS = 24
private const val HEADER = 11
internal const val MAX_JPEG = PART * PARTS - 16

// Only ciphertext is fragmented. Every chunk fits the existing 2048-byte
// relay limit including the monitor's routing byte. One picture per viewer
// can be in flight, with control and audio free to run between fragments.
internal class Picture(private val encrypted: ByteArray, val at: Long) {
    private val total = (encrypted.size - 8 + PART - 1) / PART
    private var index = 0
    val done get() = index == total

    init { require(encrypted.size in 25..(PART * PARTS + 8)) }

    fun pop(): ByteArray {
        check(!done)
        val offset = 8 + PART * index
        val length = minOf(PART, encrypted.size - offset)
        return ByteBuffer.allocate(HEADER + length)
            .put(VIDEO_TAG.toByte()).put((index++).toByte()).put(total.toByte())
            .put(encrypted, 0, 8).put(encrypted, offset, length).array()
    }
}

internal class PictureReader(private val frames: MediaFrames) {
    private var partial: ByteBuffer? = null
    private var next = 0
    private var parts = 0
    private var header = 0L

    fun read(chunk: ByteArray, elapsed: Long): ByteArray? {
        require(chunk.size in (HEADER + 1)..(HEADER + PART) && chunk[0].toInt() == VIDEO_TAG)
        val index = chunk[1].toInt()
        val total = chunk[2].toInt()
        require(total in 1..PARTS && index in 0 until total)
        require(index == total - 1 || chunk.size == HEADER + PART)
        val stamp = ByteBuffer.wrap(chunk, 3, 8).long
        if (index == 0) {
            partial = ByteBuffer.allocate(8 + total * PART).putLong(stamp)
            header = stamp
            parts = total
            next = 0
        }
        val picture = partial ?: return null
        if (index != next || total != parts || header != stamp) {
            partial = null
            return null
        }
        picture.put(chunk, HEADER, chunk.size - HEADER)
        if (++next < total) return null
        partial = null
        return frames.open(picture.array().copyOf(picture.position()), elapsed)
    }
}

/** An independent five-second grant for one authenticated viewer. */
internal class VideoSender {
    private var frames: MediaFrames? = null
    private var issued = 0L
    var pending: Picture? = null
    var lowUntil = 0L
    var lastSent = 0L
    val until get() = if (frames == null) 0L else issued + LEASE_MS
    val active get() = frames != null && SystemClock.elapsedRealtime() < until

    fun reset() {
        frames = null
        pending = null
        issued = 0
    }

    // Called only after the subscriber signature and permit are checked.
    fun grant(watch: String, fresh: Boolean, state: String, session: String, n: String): Pair<String, String> {
        reset()
        if (!fresh || watch.isEmpty()) return "idle" to ""
        if (state == "error") return "error" to ""
        val source = AudioKeys()
        frames = source.video(session, n, watch, source.public)
        issued = SystemClock.elapsedRealtime()
        return state to source.public
    }

    fun offer(bytes: ByteArray, at: Long, now: Long) {
        val key = frames ?: return
        if (now >= until || at < issued || now - at !in 0L..500L || bytes.size !in 1..MAX_JPEG) return
        if (pending != null) {
            lowUntil = now + 12000
            return
        }
        if (now < lowUntil && now - lastSent < 650) return
        pending = Picture(key.seal(bytes, at - issued), at)
        lastSent = now
    }
}

/** Viewing never grants microphone access or extends the audio alarm deadline. */
internal class VideoReceiver(private val change: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var key: AudioKeys? = null
    private var requested = ""
    private var reader: PictureReader? = null
    private var sent = 0L
    private var state = "idle"
    private var since = 0L
    private var visibleUntil = 0L
    private var decoder = Executors.newSingleThreadExecutor()
    private var decoding = false
    private var generation = 0L
    var display: ((Bitmap?) -> Unit)? = null
    var enabled = false
        private set
    val watching get() = key != null
    val changed get() = requested != key?.public.orEmpty()
    val status get() = when {
        !watching -> ""
        state == "error" -> "Camera unavailable. Stop video and try again."
        visibleUntil != 0L -> "Watching live"
        SystemClock.elapsedRealtime() - since > 3000 -> "No fresh video"
        else -> "Waiting for video…"
    }

    fun joined(available: Boolean) {
        enabled = available
        if (!available) key = null
        since = SystemClock.elapsedRealtime()
    }

    private fun blank() {
        generation++
        visibleUntil = 0L
        display?.invoke(null)
    }

    fun reset(stop: Boolean) {
        enabled = false
        if (stop) {
            key = null
            decoder.shutdown()
        }
        reader = null
        requested = ""
        state = "idle"
        blank()
    }

    fun toggle() {
        key = if (watching) null else AudioKeys()
        reader = null
        state = "idle"
        since = SystemClock.elapsedRealtime()
        blank()
    }

    fun request(permit: Boolean): String {
        requested = if (permit) key?.public.orEmpty() else ""
        return requested
    }

    fun signed(msg: JSONObject) = arrayOf(requested, msg.getString("camera"), msg.getString("image"))

    fun accept(msg: JSONObject, session: String, n: String, at: Long) {
        val source = msg.getString("image")
        val camera = msg.getString("camera")
        require(camera in setOf("idle", "starting", "ok", "error"))
        require((source.isNotEmpty()) == (camera == "ok" || camera == "starting"))
        require(source.isEmpty() || requested.isNotEmpty())
        reader = null
        val listener = key ?: return
        if (listener.public != requested) return
        state = camera
        if (source.isEmpty()) {
            blank()
            return
        }
        sent = at
        reader = PictureReader(listener.video(session, n, requested, source))
    }

    fun expire(now: Long) {
        if (reader != null && now - sent >= LEASE_MS) {
            reader = null
            blank()
        } else if (visibleUntil != 0L && now >= visibleUntil) blank()
    }

    fun receive(chunk: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        val grant = reader ?: return
        if (now - sent !in 0 until LEASE_MS) return
        val bytes = try { grant.read(chunk, now - sent) } catch (_: Exception) {
            // A bad video frame must not terminate working audio.
            return
        } ?: return
        if (decoding || display == null) {
            bytes.fill(0)
            return
        }
        // The authenticated offset belongs to this grant. A renewal or
        // a delayed decoder cannot extend the lifetime of an old picture.
        val offset = ByteBuffer.wrap(chunk, 7, 4).int
        val deadline = sent + minOf(LEASE_MS, offset + 2500L)
        decoding = true
        val token = generation
        decoder.execute {
            val bitmap = try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outMimeType == "image/jpeg" && bounds.outWidth in 1..1280 && bounds.outHeight in 1..1280)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
            } catch (_: RuntimeException) { null } finally { bytes.fill(0) }
            main.post {
                decoding = false
                val time = SystemClock.elapsedRealtime()
                if (bitmap == null) return@post
                if (token != generation || !watching || reader !== grant || time >= deadline ||
                    time - now > 1500 || display == null) {
                    bitmap.recycle()
                    return@post
                }
                val first = visibleUntil == 0L
                visibleUntil = deadline
                display?.invoke(bitmap)
                if (first) change()
            }
        }
    }
}
