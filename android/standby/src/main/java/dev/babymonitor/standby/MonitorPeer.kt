package dev.babymonitor.standby

internal data class SubscriberInfo(
    val slot: Int,
    val key: String,
    val approved: Boolean,
    val connected: Boolean,
    val summary: String
)

/** Each slot has a distinct approved identity, replay window and media grants. */
internal class MonitorPeer(val slot: Int, val audio: LiveAudio) {
    var direct: DirectChannel? = null
    var localSession = ""
    var key = ""
    var release = ""
    var joined = false
    var answered = ""
    val recent = java.util.ArrayDeque<String>()
    val camera = VideoSender()
    var video = false
    var power = false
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
