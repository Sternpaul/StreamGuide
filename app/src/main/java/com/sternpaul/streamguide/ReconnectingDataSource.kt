package com.sternpaul.streamguide

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.sternpaul.streamguide.core.LiveConnection
import com.sternpaul.streamguide.core.LiveTsStream

/** Feeds the player a plain live stream through [LiveTsStream], so a dropped connection is repaired behind the buffer. */
@UnstableApi
class ReconnectingDataSource(private val upstream: DataSource, private val onReconnect: (String) -> Unit) : DataSource {
    class Factory(private val upstream: DataSource.Factory, private val onReconnect: (String) -> Unit) : DataSource.Factory {
        override fun createDataSource(): DataSource = ReconnectingDataSource(upstream.createDataSource(), onReconnect)
    }

    private var stream: LiveTsStream? = null

    override fun open(dataSpec: DataSpec): Long {
        var length = C.LENGTH_UNSET.toLong()
        val opened = LiveTsStream(connect = {
            try { length = upstream.open(dataSpec) } catch (error: java.io.IOException) { upstream.close(); throw error }
            object : LiveConnection {
                override fun read(buffer: ByteArray, offset: Int, length: Int) = upstream.read(buffer, offset, length)
                override fun close() = upstream.close()
            }
        }, onReconnect = onReconnect)
        opened.open()
        // A known length or an offset means a file, not a live stream.
        stream = opened.takeIf { length == C.LENGTH_UNSET.toLong() && dataSpec.position == 0L }
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val live = stream ?: return upstream.read(buffer, offset, length)
        return live.read(buffer, offset, length).let { if (it < 0) C.RESULT_END_OF_INPUT else it }
    }

    override fun close() { stream = null; upstream.close() }
    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)
}
