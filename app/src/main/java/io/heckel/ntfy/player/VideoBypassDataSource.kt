package io.heckel.ntfy.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/** Reads infinity's video streams (`/watch/<token>/…`) directly and everything else through the cache. */
@UnstableApi
class VideoBypassDataSource(private val cached: DataSource, private val direct: DataSource) : DataSource {
    private var current: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        cached.addTransferListener(transferListener); direct.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val source = if (isVideoStream(dataSpec.uri)) direct else cached
        current = source
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = current!!.read(buffer, offset, length)
    override fun getUri(): Uri? = current?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders ?: emptyMap()
    override fun close() { try { current?.close() } finally { current = null } }

    class Factory(private val cached: DataSource.Factory, private val direct: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = VideoBypassDataSource(cached.createDataSource(), direct.createDataSource())
    }

    companion object {
        fun isVideoStream(uri: Uri): Boolean = uri.path?.startsWith("/watch/") == true
    }
}
