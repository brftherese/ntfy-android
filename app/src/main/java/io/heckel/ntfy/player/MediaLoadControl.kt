package io.heckel.ntfy.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl

/**
 * Audio keeps its settings (2026-11-26: up to 48 MB ahead, and after a stall it waits for 10 s, since 2 s stuttered
 * on a slow connection). Video (own44, 2026-11-28) may hold 200 MB ahead and plays again after 2.5 s: the owner
 * ("I'm on wifi, don't need 10 seconds of pause all the time"); infinity now holds the whole file, so a stall is
 * short and the 48 MB (~20 s of a 17 Mbit/s episode) was what ran out.
 */
@UnstableApi
class MediaLoadControl private constructor(private val inner: DefaultLoadControl) : LoadControl by inner {
    @Volatile var video = false

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!video && inner.allocator.totalBytesAllocated >= AUDIO_BYTES) return false
        return inner.shouldContinueLoading(parameters)
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        if (video && parameters.rebuffering && parameters.bufferedDurationUs >= VIDEO_REBUFFER_US) return true
        return inner.shouldStartPlayback(parameters)
    }

    companion object {
        private const val AUDIO_BYTES = 48 * 1024 * 1024
        private const val VIDEO_REBUFFER_US = 2_500_000L
        fun create() = MediaLoadControl(DefaultLoadControl.Builder()
            .setBufferDurationsMs(60_000, 180_000, 2_500, 10_000)
            .setTargetBufferBytes(200 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build())
    }
}
