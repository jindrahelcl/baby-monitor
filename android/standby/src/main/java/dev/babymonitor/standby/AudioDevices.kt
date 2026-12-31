package dev.babymonitor.standby

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.log10

internal val liveStates = setOf("ok", "unchecked")
internal val micStates = liveStates + setOf("starting", "muted", "stalled", "error")

internal fun micLabel(health: String): String = when (health) {
    "ok" -> "Microphone active"
    "unchecked" -> "Microphone active · mute status unknown"
    "muted" -> "Microphone silenced by Android"
    "stalled" -> "Microphone stopped delivering samples"
    "error" -> "Microphone unavailable · restart on the monitor"
    else -> "Starting microphone…"
}

internal fun peakDb(pcm: ShortArray): Int {
    val peak = pcm.maxOf { abs(it.toInt()) }
    return (20 * log10(peak.coerceAtLeast(1) / 32768.0)).toInt()
}

internal interface Input {
    val level: Int get() = -96
    var forwarding: Boolean
    fun health(): String
    fun start(frame: (ShortArray, Long) -> Unit)
    fun close()
}

/** Created only by the local Start monitor button. Never opened by a network callback. */
internal class LocalMic(context: Context) : Input {
    @Volatile var reduceEcho = false
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val pending = AtomicInteger()
    @Volatile private var closed = false
    @Volatile private var state = "starting"
    @Volatile private var last = SystemClock.elapsedRealtime()
    @Volatile private var processed = last
    override var forwarding = false
    @Volatile override var level = -96
        private set

    override fun health(): String = when {
        closed || state == "error" -> "error"
        SystemClock.elapsedRealtime() - minOf(last, processed) > 1500 -> "stalled"
        else -> state
    }

    @SuppressLint("MissingPermission")
    override fun start(frame: (ShortArray, Long) -> Unit) {
        thread(name = "monitor-input") {
            val pcm = ShortArray(FRAME_SAMPLES)
            var capture: AudioRecord? = null
            var echo: AcousticEchoCanceler? = null
            var echoRequested = false
            var originallyEnabled = false
            fun releaseEcho() {
                runCatching { echo?.enabled = originallyEnabled }
                runCatching { echo?.release() }
                echo = null
            }
            try {
                val mono = AudioFormat.CHANNEL_IN_MONO
                val format = AudioFormat.ENCODING_PCM_16BIT
                val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, mono, format)
                check(min > 0)
                val mic = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, mono, format,
                    maxOf(min * 2, FRAME_SAMPLES * 8))
                capture = mic
                if (closed) return@thread
                mic.startRecording()
                check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                var filled = 0
                var checkPolicyAt = 0L
                while (!closed) {
                    // Best effort only. Never mute samples or raise the alert
                    // threshold to hide speaker output on unsupported phones.
                    val wanted = reduceEcho
                    if (wanted != echoRequested) {
                        echoRequested = wanted
                        if (!wanted) releaseEcho()
                        else runCatching {
                            echo = AcousticEchoCanceler.create(mic.audioSessionId)
                            originallyEnabled = echo?.enabled == true
                            echo?.enabled = true
                        }
                    }
                    val count = mic.read(pcm, filled, pcm.size - filled, AudioRecord.READ_NON_BLOCKING)
                    check(count >= 0)
                    if (count == 0) { Thread.sleep(8); continue }
                    filled += count
                    if (filled < pcm.size) continue
                    val at = SystemClock.elapsedRealtime()
                    if (at >= checkPolicyAt) {
                        val silenced = if (Build.VERSION.SDK_INT >= 29)
                            mic.activeRecordingConfiguration?.isClientSilenced else null
                        state = when {
                            audio?.isMicrophoneMute == true || silenced == true -> "muted"
                            silenced == null -> "unchecked"
                            else -> "ok"
                        }
                        checkPolicyAt = at + 400
                    }
                    last = at
                    level = peakDb(pcm)
                    // Keep monitoring the input through a network handoff. Never
                    // build a stale backlog if the main thread is briefly busy.
                    if (pending.get() < 4) {
                        pending.incrementAndGet()
                        val copy = if (state in liveStates) pcm.copyOf() else ShortArray(pcm.size)
                        main.post {
                            try {
                                if (!closed) {
                                    frame(copy, at)
                                    processed = at
                                }
                            } finally { copy.fill(0); pending.decrementAndGet() }
                        }
                    }
                    filled = 0
                    pcm.fill(0)
                }
            } catch (_: Exception) {
                state = "error"
            } finally {
                pcm.fill(0)
                releaseEcho()
                capture?.release()
            }
        }
    }

    override fun close() {
        forwarding = false
        closed = true
    }
}

internal interface Output {
    fun play(samples: ShortArray): Boolean
    fun volume(percent: Int) {}
    fun close()
}

/** The subscriber uses the normal media output, with bounded non-blocking writes. */
internal class Speaker : Output {
    private var track: AudioTrack? = null
    private var gain = 1f

    override fun volume(percent: Int) {
        gain = percent.coerceIn(1, 100) / 100f
        track?.setVolume(gain)
    }

    override fun play(samples: ShortArray): Boolean {
        val player = track ?: create().also { track = it; it.setVolume(gain); it.play() }
        check(player.playState == AudioTrack.PLAYSTATE_PLAYING)
        val count = player.write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
        check(count >= 0)
        return count > 0
    }

    private fun create(): AudioTrack {
        val mono = AudioFormat.CHANNEL_OUT_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val min = AudioTrack.getMinBufferSize(SAMPLE_RATE, mono, format)
        check(min > 0)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setChannelMask(mono).setEncoding(format).build())
            .setBufferSizeInBytes(maxOf(min, FRAME_SAMPLES * 10))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
    }

    override fun close() {
        val player = track ?: return
        track = null
        try {
            player.pause()
            player.flush()
        } catch (_: IllegalStateException) {
            // The audio device may already have disappeared.
        } finally { player.release() }
    }
}
