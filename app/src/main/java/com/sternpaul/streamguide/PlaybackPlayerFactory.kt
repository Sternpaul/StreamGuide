package com.sternpaul.streamguide

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.sternpaul.streamguide.core.LiveDelay
import com.sternpaul.streamguide.core.ProviderConfig
import com.sternpaul.streamguide.core.ProviderHeaders

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
object PlaybackPlayerFactory {
    /** Several players share the memory of one device in Multiview. */
    const val MULTIVIEW_BUFFER_BYTES = 16 * 1024 * 1024

    fun allocator() = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)

    fun create(context: Context, provider: ProviderConfig?, allocator: DefaultAllocator = allocator(), bufferBytes: Int = LiveDelay.MAX_BUFFER_BYTES): ExoPlayer =
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory(context, provider)))
            .setLoadControl(
                DefaultLoadControl.Builder().setAllocator(allocator).setTargetBufferBytes(bufferBytes)
                    .setBufferDurationsMs(
                        DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                        DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS, LiveDelay.RESUME_BUFFER_MS
                    ).build()
            )
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(30_000L)
            .build()

    // Streams, playlists, segments and keys use the shared client, so they follow the proxy.
    // HTTP(S) only: no UDP/RTMP data source exists that could go around it.
    private fun httpFactory(context: Context, provider: ProviderConfig?): OkHttpDataSource.Factory {
        val http = (context.applicationContext as StreamGuideApp).container.http
        val factory = OkHttpDataSource.Factory(http.callFactory)
        provider?.let { config ->
            val headers = ProviderHeaders.forProvider(config)
            if (headers.isNotEmpty()) factory.setDefaultRequestProperties(headers)
        }
        return factory
    }

    /** A plain (non-HLS/DASH) live stream that repairs dropped connections itself; null for every other kind. */
    fun reconnectingSource(context: Context, provider: ProviderConfig?, url: String, onReconnect: (String) -> Unit): MediaSource? {
        val uri = Uri.parse(url)
        if (uri.scheme?.lowercase() !in setOf("http", "https") || Util.inferContentType(uri) != C.CONTENT_TYPE_OTHER) return null
        return ProgressiveMediaSource.Factory(ReconnectingDataSource.Factory(httpFactory(context, provider), onReconnect))
            .createMediaSource(MediaItem.fromUri(uri))
    }

    /**
     * With a live delay, HLS/DASH streams never speed up to catch the live edge, which would
     * eat the cushion again. "Always" also starts that far behind.
     */
    fun mediaItem(url: String, delaySeconds: Int = 0, alwaysDelayed: Boolean = false): MediaItem {
        if (delaySeconds <= 0) return MediaItem.fromUri(url)
        val live = MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f)
        if (alwaysDelayed) live.setTargetOffsetMs(delaySeconds * 1_000L)
        return MediaItem.Builder().setUri(url).setLiveConfiguration(live.build()).build()
    }
}
