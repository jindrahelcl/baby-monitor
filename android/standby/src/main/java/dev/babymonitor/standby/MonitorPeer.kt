package dev.babymonitor.standby

internal data class SubscriberInfo(
    val slot: Int,
    val key: String,
    val approved: Boolean,
    val connected: Boolean,
    val summary: String
)

/** One of two active media pipelines. The relay can pick a different channel
 * when another listener is using direct Wi-Fi. Neither number is a pairing ID. */
internal class MonitorPeer(val slot: Int, val audio: LiveAudio) {
    var relaySlot = slot
    var direct: DirectChannel? = null
    var localSession = ""
    var key = ""
    var release = ""
    var joined = false
    var answered = ""
    val camera = VideoSender()
    var video = false
    var power = false
    var noise = false
    var requestedVideo = false
    var proofAt = 0L

    fun reset() {
        direct?.close()
        direct = null
        localSession = ""
        release = ""
        joined = false
        proofAt = 0
        answered = ""
        video = false
        power = false
        noise = false
        requestedVideo = false
        audio.reset()
        camera.reset()
    }

    fun summary(): String {
        if (!joined) return "Offline"
        if (answered.isEmpty()) return "Verifying…"
        if (android.os.SystemClock.elapsedRealtime() - proofAt >= LEASE_MS) return "Reply overdue"
        val sound = when {
            audio.input?.forwarding == true -> if (audio.mode == SoundMode.AUTO) "Sound event" else "Live audio"
            audio.mode == SoundMode.NOTIFY -> "Alerts only"
            audio.mode == SoundMode.AUTO -> "Waiting for sound"
            else -> ""
        }
        val picture = when {
            camera.active -> "Video"
            requestedVideo -> "Video unavailable"
            else -> ""
        }
        return listOf(sound, picture).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "Standby" }
    }
}
