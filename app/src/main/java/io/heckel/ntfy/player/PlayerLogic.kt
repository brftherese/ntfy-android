package io.heckel.ntfy.player

import java.net.URI

/** `queue`: the url is infinity's queue (JSON: items with id, url, title, artist, album; start; more), played through as a playlist (own24, music). */
data class PlayerRequest(val url: String, val title: String, val id: String, val start: Int?, val queue: Boolean = false, val video: Boolean = false, val subs: String? = null)

object PlayerLogic {
    private val idPattern = Regex("[A-Za-z0-9_-]{8,64}")
    fun isPlayer(tags: String?) = tags.orEmpty().split(',').any { it.trim() == "player" }
    fun parse(tags: String?, messageId: String, title: String, url: String?, timestamp: Long, now: Long = System.currentTimeMillis()/1000): PlayerRequest? {
        if (!isPlayer(tags) || url == null || now - timestamp > 600 || !allowedUrl(url)) return null
        val parts = tags.orEmpty().split(',').map { it.trim() }
        val id = parts.firstOrNull { it.startsWith("player-id-") }?.removePrefix("player-id-")?.takeIf { idPattern.matches(it) } ?: messageId
        val start = parts.firstOrNull { it.startsWith("player-start-") }?.removePrefix("player-start-")?.toIntOrNull()?.takeIf { it >= 0 }
        return PlayerRequest(url, title, id, start, queue = parts.contains("player-queue"), video = parts.contains("player-video"))
    }
    fun allowedUrl(value: String): Boolean = runCatching {
        val u = URI(value); u.scheme == "https" && (u.host == "infinity.frft.org" || u.host == "ntfy.frft.org")
    }.getOrDefault(false)
    /** The queue's address for more items, from `from` on (its own query dropped). */
    fun queuePage(url: String, from: Int): String = url.substringBefore('?') + "?from=" + from
    fun resumePosition(saved: Long, duration: Long): Long = if (saved > 2000 && (duration <= 0 || saved < duration)) saved - 2000 else 0
    fun activityTarget(video: Boolean): String = if (video) "VideoActivity" else "NowPlayingActivity"
    fun repeatAllowed(): Boolean = false
}
