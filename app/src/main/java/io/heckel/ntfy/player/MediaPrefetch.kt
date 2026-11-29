package io.heckel.ntfy.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * own45 (2026-11-28): a video, or a music track and the next three after it, is saved whole on the phone while it
 * plays, by one connection that runs on to the end as fast as the network allows, so a dead patch on cellular
 * (music on the 27th stalled every 6 s on cellular) only costs what the phone hasn't saved yet. The owner: "the
 * whole file is cached as soon as it could possibly be without taking it in distant chunks", "even on mobile",
 * "once it has been watched, there's no reason to keep it".
 *
 * The player reads through [reader]: saved parts from the phone, the rest straight from the network without
 * saving (so it never holds the download's lock; Media3 looks back at the saved copy every 100 KB). The download
 * starts where the player first reads (a resumed episode starts mid-file), runs to the end, then fills the start.
 * A jump past what is saved moves the download there. Watched copies are deleted by the service; any left behind
 * go after three days, and the whole store stays under [capBytes] (least recently used first).
 */
@UnstableApi
class MediaPrefetch(context: Context, private val scope: CoroutineScope) {
    private val dir = File(context.cacheDir, "media-cache")
    val capBytes: Long = PlayerLogic.mediaCacheCap(context.cacheDir.usableSpace + dirSize(dir))
    val cache = SimpleCache(dir, LeastRecentlyUsedCacheEvictor(capBytes), StandaloneDatabaseProvider(context))
    private val upstream = DefaultDataSource.Factory(context)
    val reader: CacheDataSource.Factory = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(upstream)
        .setCacheWriteDataSinkFactory(null).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    private val writer = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(upstream)
        .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache).setFragmentSize(2L * 1024 * 1024))

    private var current: Uri? = null
    private var following: List<Uri> = emptyList()
    private var job: Job? = null
    private var running: CacheWriter? = null
    @Volatile private var from = -1L
    @Volatile private var frontier = -1L
    private var pendingAt = -1L
    private var pending: Job? = null

    /** What is playing now, and (music) what comes next. The download waits for the player's first read. */
    @Synchronized fun play(uri: Uri, next: List<Uri> = emptyList()) {
        if (uri == current && next == following) return
        val same = uri == current
        current = uri; following = next
        if (!same) { stop(); from = -1L; frontier = -1L }
        else if (job?.isActive != true) start(0)
    }

    /** Nothing of this store is playing (a recording, or stopped): any download stops; copies stay. */
    @Synchronized fun none() { stop(); current = null; following = emptyList() }

    /** The player opened [uri] at byte [position]: a place the download hasn't reached (or left behind) moves it there,
     *  after 1.5 s of quiet, since opening a file reads its header and index before the place it plays. */
    @Synchronized fun opened(uri: Uri, position: Long) {
        if (uri != current) return
        if (job?.isActive == true && position >= from && position <= frontier + AHEAD_OK) return
        if (cache.isCached(key(uri), position, 1)) return
        pendingAt = position
        pending?.cancel()
        pending = scope.launch { delay(1_500); synchronized(this@MediaPrefetch) { if (uri == current) start(pendingAt) } }
    }

    /** Done with [uri] (watched, or a track that played to its end): its copy is deleted. */
    fun forget(uri: Uri) {
        scope.launch {
            synchronized(this@MediaPrefetch) { if (uri == current) { stop(); current = null; following = emptyList() } }
            job?.join()
            runCatching { cache.removeResource(key(uri)) }
        }
    }

    /** The same, at once (the service is closing and its jobs end with it). */
    fun forgetNow(uri: Uri) {
        synchronized(this) { stop(); current = null; following = emptyList() }
        runCatching { cache.removeResource(key(uri)) }
    }

    /** Copies untouched for three days are deleted (a video he stopped early and never came back to). */
    fun sweep(now: Long = System.currentTimeMillis()) {
        scope.launch {
            for (k in cache.keys.toList()) {
                val spans = cache.getCachedSpans(k)
                if (spans.isNotEmpty() && spans.all { now - it.lastTouchTimestamp > STALE_MS }) runCatching { cache.removeResource(k) }
            }
        }
    }

    @Synchronized private fun start(at: Long) {
        val uri = current ?: return
        stop()
        val next = following
        from = at; frontier = at
        job = scope.launch {
            try {
                fill(uri, at)           // from where he is to the end
                if (at > 0) fill(uri, 0) // then the start (only the parts not saved yet)
                for (n in next) fill(n, 0)
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException && e !is InterruptedException) Log.w(TAG, "Saving ahead stopped: ${e.message}")
            }
        }
    }

    private fun fill(uri: Uri, at: Long) {
        val w = CacheWriter(writer.createDataSource(), DataSpec.Builder().setUri(uri).setPosition(at).setKey(key(uri)).build(), null) { _, cached, _ ->
            if (uri == current) frontier = at + cached
        }
        running = w
        w.cache()
    }

    @Synchronized private fun stop() {
        pending?.cancel(); pending = null
        running?.cancel(); running = null
        job?.cancel()
    }

    fun release() { stop(); runCatching { cache.release() } }

    companion object {
        private const val TAG = "NtfyMediaPrefetch"
        private const val AHEAD_OK = 64L * 1024 * 1024
        private const val STALE_MS = 3L * 24 * 3_600_000
        fun key(uri: Uri): String = uri.toString()
        private fun dirSize(d: File): Long = d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        /** infinity's video streams and Qobuz tracks: everything else (recordings) keeps the small cache. */
        fun isMedia(uri: Uri): Boolean = uri.path?.let { it.startsWith("/watch/") || it.startsWith("/music/stream/") } == true
    }
}
