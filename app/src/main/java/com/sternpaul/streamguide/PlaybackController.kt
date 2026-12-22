package com.sternpaul.streamguide

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.sternpaul.streamguide.core.LiveDelay
import com.sternpaul.streamguide.core.ProviderConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Owns the one main player for the whole app. It outlives individual screens, so the same
 * stream keeps running while it moves between full screen and the guide preview.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PlaybackController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onError: (area: String, message: String) -> Unit
) {
    var player by mutableStateOf<ExoPlayer?>(null); private set
    var info by mutableStateOf(""); private set
    var diagnostic by mutableStateOf(""); private set
    var failed by mutableStateOf(false); private set
    var isPlaying by mutableStateOf(false); private set
    /** The viewer paused; a paused stream is not a failure and needs no recovery. */
    var paused by mutableStateOf(false); private set

    private var provider: ProviderConfig? = null
    private var allocator = PlaybackPlayerFactory.allocator()
    private var live = true
    // Live delay for the current stream: settings read at channel start, stalls counted since.
    private var delaySeconds = 0
    private var delayActivation = LiveDelay.DEFAULT_ACTIVATION
    private var stalls = 0
    private var cushionMs = 0
    private var filling = false
    private var cushionJob: Job? = null
    private var hasPlayed = false
    private var lastSeekAt = 0L
    private var url: String? = null
    private var label = ""
    private var retries = 0
    private var loadJob: Job? = null
    private var retryJob: Job? = null
    private var bufferingJob: Job? = null
    private var stableJob: Job? = null
    private var watchdogJob: Job? = null
    private var pictureRecoveries = 0

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(value: Boolean) {
            isPlaying = value
            val current = player ?: return
            if (current.playbackState == Player.STATE_READY) info = if (value) "" else "Paused"
            stableJob?.cancel()
            watchdogJob?.cancel()
            // Only a stream that has stayed up earns a fresh retry budget.
            if (value) hasPlayed = true
            if (value) { stableJob = scope.launch { delay(30_000); retries = 0 }; watchdogJob = scope.launch { watchPicture() } }
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (url == null) return
            bufferingJob?.cancel()
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    // A stall is buffering after the picture already ran, not a start or a seek.
                    if (hasPlayed && android.os.SystemClock.elapsedRealtime() - lastSeekAt > 2_000) {
                        stalls++; filling = true
                        if (cushionMs == 0 && LiveDelay.shouldActivate(delaySeconds, delayActivation, stalls)) {
                            cushionMs = delaySeconds * 1_000
                            startCushion()
                            onError("Playback · $label", "Live delay on after $stalls stall(s) · building ${delaySeconds}s of buffer")
                        }
                    }
                    info = "Buffering"
                    bufferingJob = scope.launch { watchBuffering() }
                }
                Player.STATE_READY -> {
                    info = if (player?.isPlaying == true) "" else "Paused"
                    retryJob?.cancel(); retryJob = null
                    failed = false; diagnostic = ""
                }
                Player.STATE_ENDED -> scheduleRecovery("The live stream ended unexpectedly")
                else -> Unit
            }
        }
        override fun onPlayerError(error: PlaybackException) {
            if (url == null) return
            val message = PlaybackRecoveryPolicy.diagnostic(error)
            onError("Playback · $label", message)
            scheduleRecovery(message)
        }
    }

    /** Starts [url]; calling it again for the stream that is already loaded changes nothing. Catch-up is not [live]. */
    fun play(url: String, label: String, provider: ProviderConfig?, live: Boolean = true) {
        if (this.url == url && this.provider == provider && player != null) return
        if (player == null || this.provider != provider) {
            this.provider = provider
            recreatePlayer()
        }
        val zapping = this.url != null
        this.url = url; this.label = label; this.live = live
        cancelJobs()
        pictureRecoveries = 0
        // Every channel starts without the cushion, unless set to "always".
        val store = (context.applicationContext as StreamGuideApp).container.store
        delaySeconds = if (live) store.liveDelaySeconds() else 0; delayActivation = store.liveDelayActivation(); stalls = 0
        cushionMs = if (LiveDelay.shouldActivate(delaySeconds, delayActivation, 0)) delaySeconds * 1_000 else 0
        retries = 0; failed = false; paused = false; diagnostic = ""; info = "Connecting…"
        player?.run { stop(); setPlaybackSpeed(1f) }
        startCushion()
        // Holding Up/Down flips through channels; only the one the viewer lands on is opened.
        loadJob = scope.launch { if (zapping) delay(250); load() }
    }

    fun stop() {
        cancelJobs()
        url = null; isPlaying = false; failed = false; paused = false; info = ""; diagnostic = ""
        player?.run { stop(); clearMediaItems() }
    }

    fun retry() {
        if (url == null) return
        cancelJobs()
        retries = 0; failed = false; paused = false; diagnostic = ""; info = "Connecting…"
        startCushion()
        load()
    }

    fun togglePause() {
        val current = player ?: return
        if (url == null || failed) return
        if (current.isPlaying) { paused = true; current.pause() } else { paused = false; current.play() }
    }
    fun pause(value: Boolean) { if ((player?.isPlaying == true) == value) togglePause() }

    /** Returns false when the stream has no seekable window. */
    fun seek(forward: Boolean): Boolean {
        val current = player ?: return false
        if (!current.isCurrentMediaItemSeekable) return false
        lastSeekAt = android.os.SystemClock.elapsedRealtime()
        if (forward) current.seekForward() else current.seekBack()
        return true
    }

    fun release() { cancelJobs(); url = null; releasePlayer() }

    private fun load() {
        val current = player ?: return
        val target = url ?: return
        current.stop()
        current.clearMediaItems()
        // A reconnect starts the stream again; its first buffering is not a stall.
        hasPlayed = false
        val source = if (live) PlaybackPlayerFactory.reconnectingSource(context, provider, target) { reason -> onReconnected(target, reason) } else null
        if (source != null) current.setMediaSource(source)
        else current.setMediaItem(PlaybackPlayerFactory.mediaItem(target, delaySeconds, alwaysDelayed = delayActivation == 0))
        current.prepare()
        current.playWhenReady = true
    }

    private fun recreatePlayer() {
        releasePlayer()
        allocator = PlaybackPlayerFactory.allocator()
        player = PlaybackPlayerFactory.create(context, provider, allocator).also { it.addListener(listener) }
    }

    private suspend fun watchBuffering() {
        delay(PlaybackRecoveryPolicy.bufferingTimeoutMs)
        if (player?.playbackState == Player.STATE_BUFFERING) scheduleRecovery("Buffering timed out")
    }

    /** Runs a little slower until the cushion is full, instead of holding the picture for it. */
    private fun startCushion() {
        cushionJob?.cancel()
        if (cushionMs <= 0) return
        filling = true
        cushionJob = scope.launch {
            while (true) {
                delay(1_000)
                val current = player ?: continue
                // Speed changes only while playing; a stall keeps whatever was set.
                if (!current.isPlaying) continue
                val window = current.duration.takeIf { current.isCurrentMediaItemLive && it != C.TIME_UNSET }
                filling = LiveDelay.shouldFill(
                    filling, LiveDelay.effectiveCushionMs(cushionMs, window), current.totalBufferedDuration,
                    memoryFull = allocator.totalBytesAllocated >= LiveDelay.MAX_BUFFER_BYTES / 10 * 9
                )
                val speed = if (filling) LiveDelay.FILL_SPEED else 1f
                if (current.playbackParameters.speed != speed) current.setPlaybackSpeed(speed)
            }
        }
    }

    /** Called on the loading thread after a dropped connection was replaced behind the buffer. */
    private fun onReconnected(target: String, reason: String) {
        scope.launch { if (url == target) onError("Playback · $label", "Connection dropped, reconnected in the background · $reason") }
    }

    /**
     * Sound without a moving picture: the player reports "playing", so nothing else notices.
     * While a video track is selected the decoder must keep rendering frames; if it renders
     * none for [PlaybackRecoveryPolicy.frozenPictureMs] the player is rebuilt and the stream
     * reopened. Limited per stream, so a channel that really shows a still image is left alone.
     */
    private suspend fun watchPicture() {
        var lastRendered = -1
        var frozenMs = 0L
        while (true) {
            delay(PlaybackRecoveryPolicy.pictureCheckIntervalMs)
            val current = player ?: return
            if (url == null || !current.isPlaying) return
            if (!current.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) { frozenMs = 0; continue }
            val rendered = current.videoDecoderCounters?.also { it.ensureUpdated() }?.renderedOutputBufferCount ?: 0
            frozenMs = if (rendered == lastRendered) frozenMs + PlaybackRecoveryPolicy.pictureCheckIntervalMs else 0
            lastRendered = rendered
            if (PlaybackRecoveryPolicy.shouldRecoverPicture(frozenMs, pictureRecoveries)) {
                pictureRecoveries++
                onError("Playback · $label", "Picture frozen while sound continued · restarting stream ($pictureRecoveries/${PlaybackRecoveryPolicy.maxPictureRecoveries})")
                info = "Restoring picture"
                scope.launch { recreatePlayer(); load() }
                return
            }
        }
    }

    private fun scheduleRecovery(message: String) {
        if (url == null || retryJob?.isActive == true) return
        val plan = PlaybackRecoveryPolicy.nextRetry(retries)
        diagnostic = message
        if (plan == null) {
            failed = true
            info = "Playback unavailable"
            return
        }
        retries = plan.attempt
        info = "Reconnecting · ${plan.attempt}/${PlaybackRecoveryPolicy.maxAutomaticRetries}"
        retryJob = scope.launch {
            delay(plan.delayMs)
            // Clear the guard before preparing: a failed prepare can report its error
            // synchronously, and an active job would make scheduleRecovery ignore it.
            retryJob = null
            if (!failed) load()
        }
    }

    private fun cancelJobs() {
        loadJob?.cancel(); cushionJob?.cancel(); retryJob?.cancel(); bufferingJob?.cancel(); stableJob?.cancel(); watchdogJob?.cancel()
        loadJob = null; cushionJob = null; retryJob = null; bufferingJob = null; stableJob = null; watchdogJob = null
    }

    private fun releasePlayer() {
        player?.run { removeListener(listener); release() }
        player = null
        isPlaying = false
    }
}
