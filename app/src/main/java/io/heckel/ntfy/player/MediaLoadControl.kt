package io.heckel.ntfy.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl

/**
 * Audio keeps its settings (2026-11-26: up to 48 MB ahead, and after a stall it waits for 10 s, since 2 s stuttered
 * on a slow connection). Video plays again after 2.5 s (the owner: "I'm on wifi, don't need 10 seconds of pause all
 * the time"). Since own45 the phone saves videos and music whole as they play (MediaPrefetch), so the player itself
 * holds only a minute of video in memory: past what is saved, whatever it reads ahead is fetched a second time.
 */
@UnstableApi
class MediaLoadControl private constructor(private val inner: DefaultLoadControl) : LoadControl by inner {
    @Volatile var video = false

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
