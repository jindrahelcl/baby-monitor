package dev.babymonitor.standby

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** Subscriber only. A single finite pulse, repeated by the foreground
 * service. Both the delayed test and real incidents use this same path. */
internal interface AlarmOutput {
    fun check(options: AlarmOptions): String
    fun play(options: AlarmOptions): String
    fun recovered(options: AlarmOptions): String = play(options)
    fun stop()
}

@Suppress("DEPRECATION")
internal class AlarmPulse(context: Context) : AlarmOutput {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val notices = context.getSystemService(NotificationManager::class.java)
    private val vibrator = if (Build.VERSION.SDK_INT >= 31)
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    else context.getSystemService(Vibrator::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private var player: AudioTrack? = null
    private var vibrating = false
    private var focus: AudioFocusRequest? = null

    override fun check(options: AlarmOptions): String = try {
        val notes = mutableListOf<String>()
        if (options.sound) {
            val volume = audio?.getStreamVolume(AudioManager.STREAM_ALARM)
            val max = audio?.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            notes += when {
                volume == null || max == null -> "Check alarm volume"
                volume == 0 -> "Alarm volume is muted"
                volume * 4 <= max -> "Low alarm volume · $volume/$max"
                else -> "Alarm volume $volume/$max"
            }
        } else notes += "Vibration only"
        if (options.vibrate && vibrator?.hasVibrator() != true) notes += "No vibrator"
        if (notices?.areNotificationsEnabled() != true) notes += "Notifications blocked"
        notes += when (notices?.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "DND off"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "DND · Alarms only"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "DND · Total silence"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "DND · Check alarm exceptions"
            else -> "Check Do Not Disturb"
        }
        notes.joinToString(" · ")
    } catch (_: RuntimeException) {
        "Could not check alarm settings"
    }

    override fun play(options: AlarmOptions) = signal(options, false)
    override fun recovered(options: AlarmOptions) = signal(options, true)

    private fun signal(options: AlarmOptions, recovery: Boolean): String {
        stop()
        val problems = mutableListOf<String>()
        if (options.sound) {
            try {
                lateinit var request: AudioFocusRequest
                request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener { change ->
                        if (change < 0 && focus === request) stopSound()
                    }.build()
                focus = request
                if (audio?.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    val pcm = tone.duplicate().apply { if (recovery) limit(6400 * 2) }
                    val bytes = pcm.remaining()
                    val track = AudioTrack.Builder().setAudioAttributes(attributes)
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(16000)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                        .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(bytes).build()
                    player = track
                    check(track.write(pcm, bytes, AudioTrack.WRITE_NON_BLOCKING) == bytes)
                    track.play()
                } else {
                    stopSound()
                    problems += "Audio focus unavailable"
                }
            } catch (_: RuntimeException) {
                stopSound()
                problems += "Could not play alarm"
            }
        }
        if (options.vibrate) {
            try {
                val motor = checkNotNull(vibrator)
                check(motor.hasVibrator())
                val effect = if (recovery) VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE)
                    else VibrationEffect.createWaveform(longArrayOf(0, 250, 140, 340), -1)
                if (Build.VERSION.SDK_INT >= 33) {
                    motor.vibrate(effect, VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_ALARM).build())
                } else motor.vibrate(effect, attributes)
                vibrating = true
            } catch (_: RuntimeException) {
                problems += "Vibration unavailable"
            }
        }
        return problems.joinToString(" · ")
    }

    private fun stopSound() {
        val request = focus
        focus = null
        runCatching { player?.release() }
        player = null
        if (request != null) runCatching { audio?.abandonAudioFocusRequest(request) }
    }

    override fun stop() {
        stopSound()
        if (vibrating) runCatching { vibrator?.cancel() }
        vibrating = false
    }

    private val tone by lazy {
        // Two short, gently ramped tones. No files or changes to the system volume.
        val buffer = ByteBuffer.allocateDirect(12800 * 2).order(ByteOrder.nativeOrder())
        val samples = buffer.asShortBuffer()
        repeat(12800) { i ->
            val t = i % 6400
            val hz = if (i < 6400) 740 else 988
            val gain = minOf(t, 4800 - t, 240).coerceAtLeast(0) / 240.0
            samples.put((sin(2 * PI * t * hz / 16000) * gain * 12000).toInt().toShort())
        }
        buffer
    }
}
