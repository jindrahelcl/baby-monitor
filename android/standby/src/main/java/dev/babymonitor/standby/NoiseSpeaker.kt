package dev.babymonitor.standby

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.random.Random

// Six seconds of uniform, independent samples. Loop entirely on the audio
// device, without any downloads, background decoding or microphone data.
internal fun noiseSamples(): ShortArray = ShortArray(48000 * 6) { Random.nextInt(-4096, 4096).toShort() }

internal class NoiseSpeaker(context: Context, private val mic: LocalMic) : NoiseOutput {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var track: AudioTrack? = null
    private var focus: AudioFocusRequest? = null
    private var gain = 0f

    override fun start(volume: Int, interrupted: () -> Unit) {
        val audio = checkNotNull(manager)
        check(!muted(audio))
        val speaker = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val samples = noiseSamples()
        val player = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 2).build()
        track = player
        check(player.setPreferredDevice(speaker))
        check(player.write(samples, 0, samples.size) == samples.size)
        check(player.setLoopPoints(0, samples.size, -1) == AudioTrack.SUCCESS)
        check(player.setVolume(0f) == AudioTrack.SUCCESS)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (change < 0 && player === track) interrupted()
            }, handler).build()
        check(audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        focus = request
        mic.reduceEcho = true
        player.play()
        volume(volume)
    }

    private fun muted(audio: AudioManager) = audio.isStreamMute(AudioManager.STREAM_MUSIC) ||
        audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0

    override fun problem(): String? = try {
        val player = track
        when {
            manager != null && muted(manager) -> "muted"
            player == null || player.playState != AudioTrack.PLAYSTATE_PLAYING -> "error"
            player.routedDevice?.let { it.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } == true -> "error"
            else -> null
        }
    } catch (_: RuntimeException) { "error" }

    // Only change this track. Never set the phone's media volume.
    override fun volume(value: Int) {
        val player = checkNotNull(track)
        handler.removeCallbacks(ramp)
        startGain = gain
        goal = value / 100f
        step = 0
        check(player.playState == AudioTrack.PLAYSTATE_PLAYING)
        handler.postDelayed(ramp, 20L)
    }

    private var startGain = 0f
    private var goal = 0f
    private var step = 0
    private val ramp = object : Runnable {
        override fun run() {
            val player = track ?: return
            gain = startGain + (goal - startGain) * (++step / 25f)
            if (runCatching { player.setVolume(gain) }.getOrNull() != AudioTrack.SUCCESS) stop()
            else if (step < 25) handler.postDelayed(this, 20L)
        }
    }

    override fun stop() {
        handler.removeCallbacksAndMessages(null)
        val player = track
        track = null
        gain = 0f
        runCatching { player?.pause() }
        runCatching { player?.release() }
        focus?.let { runCatching { manager?.abandonAudioFocusRequest(it) } }
        focus = null
        mic.reduceEcho = false
    }
}
