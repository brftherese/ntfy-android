package io.heckel.ntfy.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/** Videos and music tracks read through the phone's saved copy (MediaPrefetch, own45), and tell it where the player
 *  is reading; recordings keep the small cache they always had. */
@UnstableApi
class MediaRouteDataSource(private val recordings: DataSource, private val media: DataSource, private val prefetch: MediaPrefetch) : DataSource {
    private var current: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        recordings.addTransferListener(transferListener); media.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val isMedia = MediaPrefetch.isMedia(dataSpec.uri)
        if (isMedia) prefetch.opened(dataSpec.uri, dataSpec.position)
        val source = if (isMedia) media else recordings
        current = source
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = current!!.read(buffer, offset, length)
    override fun getUri(): Uri? = current?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders ?: emptyMap()
    override fun close() { try { current?.close() } finally { current = null } }

    class Factory(private val recordings: DataSource.Factory, private val prefetch: MediaPrefetch) : DataSource.Factory {
        override fun createDataSource(): DataSource = MediaRouteDataSource(recordings.createDataSource(), prefetch.reader.createDataSource(), prefetch)
    }
}
