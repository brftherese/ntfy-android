package io.heckel.ntfy.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Audio keeps its settings (2026-11-26: up to 48 MB ahead, and after a stall it waits for 10 s, since 2 s stuttered
 * on a slow connection). Video plays again after 2.5 s (the owner: "I'm on wifi, don't need 10 seconds of pause all
 * the time"). Since own45 the phone saves videos and music whole as they play (MediaPrefetch), so the player itself
 * holds only a minute of video in memory: past what is saved, whatever it reads ahead is fetched a second time.
 */
@UnstableApi
class MediaLoadControl private constructor(private val inner: DefaultLoadControl) : LoadControl {
    @Volatile var video = false

    // Every method passed on by hand: Kotlin's `by inner` skips Java default methods, and Media3 calls the PlayerId
    // ones, whose defaults throw (own45 crashed at start, 2026-11-28: "getBackBufferDurationUs not implemented").
    override fun getAllocator(): Allocator = inner.allocator
    override fun onPrepared(playerId: PlayerId) = inner.onPrepared(playerId)
    override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        inner.onTracksSelected(parameters, trackGroups, trackSelections)
    override fun onStopped(playerId: PlayerId) = inner.onStopped(playerId)
    override fun onReleased(playerId: PlayerId) = inner.onReleased(playerId)
    override fun getBackBufferDurationUs(playerId: PlayerId): Long = inner.getBackBufferDurationUs(playerId)
    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = inner.retainBackBufferFromKeyframe(playerId)
    override fun shouldContinuePreloading(timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long): Boolean =
        inner.shouldContinuePreloading(timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!video && inner.allocator.totalBytesAllocated >= AUDIO_BYTES) return false
        if (video && parameters.bufferedDurationUs >= VIDEO_AHEAD_US) return false
        return inner.shouldContinueLoading(parameters)
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        if (video && parameters.rebuffering && parameters.bufferedDurationUs >= VIDEO_REBUFFER_US) return true
        return inner.shouldStartPlayback(parameters)
    }

    companion object {
        private const val AUDIO_BYTES = 48 * 1024 * 1024
        private const val VIDEO_REBUFFER_US = 2_500_000L
        private const val VIDEO_AHEAD_US = 60_000_000L
        fun create() = MediaLoadControl(DefaultLoadControl.Builder()
            .setBufferDurationsMs(60_000, 180_000, 2_500, 10_000)
            .setTargetBufferBytes(200 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build())
    }
}
