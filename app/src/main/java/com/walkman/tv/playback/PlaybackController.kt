package com.walkman.tv.playback

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.walkman.tv.data.store.PlaybackSnapshot
import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.Track
import com.walkman.tv.source.ResolveOrigin
import com.walkman.tv.source.ResolvedTrack
import com.walkman.tv.source.SourceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.random.Random

enum class RepeatMode { OFF, ALL, ONE }

data class PlaybackState(
    val queue: List<Track> = emptyList(),
    val queueTitle: String? = null,
    val index: Int = -1,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val resolving: Boolean = false,
    val warning: String? = null,
    val originLabel: String? = null,
    val quality: Quality? = null,
    val error: String? = null,
    val repeatMode: RepeatMode = RepeatMode.ALL,
    val shuffle: Boolean = false,
    val isMv: Boolean = false,
) {
    val currentTrack: Track? get() = queue.getOrNull(index)
}

/**
 * Single source of truth for playback (iOS `PlaybackEngine`). Owns one ExoPlayer; resolves each
 * track's URL lazily via [SourceManager] on switch (URLs expire), records history, loads lyrics,
 * and reuses the same player for MV video.
 */
class PlaybackController(
    context: Context,
    private val sources: SourceManager,
    private val lyricsFetcher: LyricsFetcher,
    private val audioSpecProbe: AudioSpecProbe? = null,
    private val cacheStore: PlaybackCacheStore? = null,
) {
    /**
     * Real-time audio level (0..1), smoothed by the audio thread inside [AudioLevelProcessor].
     * Drives the reactive waveform in the player + recommend NowPlayingPanel. Stays at 0 when
     * the player is paused or when ExoPlayer chooses audio offload (DSP path bypasses the
     * processor chain — the consuming Waveform then falls back to its synthetic animation).
     */
    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    /** Last quality the cascade settled on for the current track — used by [onPlayerError]
     *  to decide which tier to step down from on format-reject errors. */
    private var lastAttemptedQuality: Quality? = null

    /** Script ID that produced the currently playing stream (null for local/direct). */
    private var currentScriptId: String? = null

    /** Script IDs that already failed playback on the current track; cleared on track switch. */
    private val failedScriptIds = LinkedHashSet<String>()

    /** Number of consecutive network-error retries on the current track. Reset to 0 on a
     *  successful play, on a fresh playAt(), or once we've given up and skipped to next. */
    private var networkRetryCount: Int = 0

    /** Number of consecutive *tracks* that have failed back-to-back (resolve failed or an
     *  unrecoverable player error). Auto-skip to next on each failure; stop only once this hits
     *  [MAX_CONSECUTIVE_FAILURES]. Reset to 0 when any track actually reaches READY, and on a
     *  fresh user-initiated queue. Distinct from [networkRetryCount], which retries one track. */
    private var consecutiveFailures: Int = 0

    /**
     * Optional local-first URL resolver. When set, [playAt] checks it before going to
     * [SourceManager]. Wired by [com.walkman.tv.di.AppContainer] to point at
     * DownloadStore.localFile + LocalMusicStore.fileUri so already-downloaded songs and
     * SAF-imported tracks skip the online resolve cascade entirely.
     *
     * Returns a uri string (`file://...`, `content://...`) or null if the track isn't local.
     */
    var localUrlResolver: ((Track) -> String?)? = null

    /**
     * Measured audio spec for the currently-playing URL (FLAC/MP3 codec params from the
     * file header). Null while probing or when the format isn't recognised. Drives the
     * badge ceiling-clamp in spec §6 and the small "FLAC 24bit/192kHz" caption next to it.
     */
    private val _audioSpec = MutableStateFlow<AudioSpec?>(null)
    val audioSpec: StateFlow<AudioSpec?> = _audioSpec.asStateFlow()

    /** Url currently being probed — used to discard late results when the user has switched
     *  tracks before the probe returned. */
    @Volatile private var probingUrl: String? = null
    private var probeJob: Job? = null

    private val audioLevelProcessor = AudioLevelProcessor { level ->
        _audioLevel.value = level
    }

    /** 强制软件解码：只用系统自带的软件解码器（c2.android.* / OMX.google.*），绕开部分电视、盒子
     *  厂商硬件解码器的闪退或无声问题。解码器在每次准备新歌时挑选，所以切换后从下一首开始生效。 */
    @Volatile var forceSoftwareDecoding: Boolean = false

    val player: ExoPlayer = buildPlayer(context.applicationContext, audioLevelProcessor, { forceSoftwareDecoding })

    private val appContext = context.applicationContext

    private companion object {
        /** ExoPlayer error codes that indicate the URL was fetched fine but the bytes can't be
         *  decoded — i.e. a format-level rejection. Spec §3 calls for one-tier cascade here. */
        val FORMAT_REJECT_CODES = setOf(
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        )

        /** ExoPlayer error codes that point at transient network issues — connection drops,
         *  flaky CDN, expired URL on a paused track, etc. Worth retrying a few times before
         *  giving up on the track. */
        val NETWORK_RETRY_CODES = setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        )
        const val MAX_NETWORK_RETRIES = 3

        /** Stop auto-skipping once this many tracks fail back-to-back (a whole playlist of dead
         *  links shouldn't spin forever). */
        const val MAX_CONSECUTIVE_FAILURES = 5

        /**
         * Build the ExoPlayer with settings tuned for music playback on Android TV:
         *
         * - Larger LoadControl buffers (60s max / 30s min target) so a Hi-Res FLAC at
         *   ~10 Mbps doesn't constantly underrun on slower connections; the start
         *   threshold (3s) keeps perceived play latency low.
         * - DefaultAudioSink with audio offload enabled — on Android 10+ the OS will
         *   route bit-perfect PCM/FLAC to dedicated DSP/HDMI passthrough when the
         *   downstream device can decode it, preserving 24-bit / 96-192 kHz tracks
         *   without resampling.
         * - DefaultRenderersFactory in PREFER_EXTENSION mode so the bundled FLAC /
         *   OPUS / VORBIS extension renderers (when present) win over the slower
         *   MediaCodec path.
         */
        fun buildPlayer(
            appContext: android.content.Context,
            levelProcessor: AudioLevelProcessor,
            softwareOnly: () -> Boolean,
        ): ExoPlayer {
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */ 30_000,
                    /* maxBufferMs = */ 60_000,
                    /* bufferForPlaybackMs = */ 1_500,
                    /* bufferForPlaybackAfterRebufferMs = */ 2_500,
                )
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()

            // Allow http <-> https 302 redirects (common across Kuwo/NetEase/QQ/Qishui CDNs),
            // send a standard browser UA so strict CDNs don't stall/reject ExoPlayer's default UA,
            // and bound connect/read timeouts so dead streams never hang indefinitely at 00:00.
            val httpDataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(12_000)
                .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
            val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                androidx.media3.datasource.DefaultDataSource.Factory(appContext, httpDataSourceFactory),
            )

            // Prefer bundled FLAC/OPUS/VORBIS extension renderers over MediaCodec; pipe audio at
            // float precision so 24-bit sources don't get prematurely truncated to 16-bit PCM.
            // (Audio offload is opted in via TrackSelectionParameters below — the deprecated
            //  DefaultRenderersFactory.setEnableAudioOffload was removed in Media3 1.4.)
            //
            // Anonymous subclass overrides buildAudioSink so we can append our
            // [AudioLevelProcessor] to the DefaultAudioSink's processor chain. The processor
            // forwards bytes unchanged, so audio quality is preserved. When the OS chooses
            // audio offload (DSP / HDMI passthrough / A2DP offload), this chain is bypassed
            // entirely and the processor stops receiving samples — the consumer naturally
            // falls back to a synthetic waveform.
            val renderersFactory = object : DefaultRenderersFactory(appContext) {
                override fun buildAudioSink(
                    context: android.content.Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink? {
                    return DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioProcessorChain(
                            DefaultAudioSink.DefaultAudioProcessorChain(levelProcessor),
                        )
                        .build()
                }
            }
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
                .setMediaCodecSelector { mimeType, secure, tunneling ->
                    val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
                    // 只管音频；MV 视频仍走硬解，软解 1080p 在盒子上会卡。没有可用的软件解码器时退回
                    // 全部，宁可走硬解也别直接放不了。
                    if (!softwareOnly() || !androidx.media3.common.MimeTypes.isAudio(mimeType)) all
                    else all.filter { it.softwareOnly }.ifEmpty { all }
                }
                .setEnableAudioFloatOutput(true)
                .setEnableAudioTrackPlaybackParams(true)

            val audioAttrs = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()

            // Use the 1-arg constructor + setRenderersFactory(): the 2-arg Builder(Context,
            // RenderersFactory) overload is ambiguous with Builder(Context, MediaSource.Factory).
            val player = ExoPlayer.Builder(appContext)
                .setRenderersFactory(renderersFactory)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl)
                .setAudioAttributes(audioAttrs, /* handleAudioFocus = */ true)
                .setHandleAudioBecomingNoisy(true)
                .build()

            // Ask the OS for audio offload when the downstream sink (DSP / HDMI passthrough /
            // Bluetooth A2DP offload) can decode it directly — preserves bit-perfect PCM/FLAC.
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setAudioOffloadPreferences(
                    TrackSelectionParameters.AudioOffloadPreferences.Builder()
                        .setAudioOffloadMode(
                            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED,
                        )
                        .build(),
                )
                .build()
            return player
        }
    }
    private var serviceStarted = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    data class PlaybackNotice(val id: Long, val message: String, val isError: Boolean = false)

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val _lyrics = MutableStateFlow<List<LyricLine>>(emptyList())
    val lyrics: StateFlow<List<LyricLine>> = _lyrics.asStateFlow()

    /** Transient toast/banner notices (e.g. auto-skip on unplayable tracks) that survive playAt(). */
    private val _notice = MutableStateFlow<PlaybackNotice?>(null)
    val notice: StateFlow<PlaybackNotice?> = _notice.asStateFlow()
    private var noticeJob: Job? = null
    private var noticeSeq: Long = 0L

    private fun postNotice(message: String, isError: Boolean = false, durationMs: Long = 3_500L) {
        val item = PlaybackNotice(++noticeSeq, message, isError)
        _notice.value = item
        noticeJob?.cancel()
        noticeJob = scope.launch {
            delay(durationMs)
            if (_notice.value?.id == item.id) _notice.value = null
        }
    }

    /** Set by the app to record played tracks into history. */
    var onTrackStarted: ((Track) -> Unit)? = null
    /** Preferred play quality, fed from settings. Every fresh track switch starts from this tier. */
    var preferredQuality: Quality = Quality.MASTER

    private var resolveJob: Job? = null
    private var qualityUpgradeJob: Job? = null
    private var cacheJob: Job? = null
    private var stallWatchdogJob: Job? = null
    /** Monotonic generation incremented on every track switch / stop / MV / release to guard async jobs. */
    private var playbackGeneration: Long = 0L

    private fun cancelBackgroundPlaybackJobs() {
        playbackGeneration++
        probeJob?.cancel()
        probeJob = null
        qualityUpgradeJob?.cancel()
        qualityUpgradeJob = null
        cacheJob?.cancel()
        cacheJob = null
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
    }

    private fun nextLowerQuality(q: Quality): Quality {
        val full = Quality.orderedHighToLow
        val idx = full.indexOf(q)
        return if (idx >= 0 && idx + 1 < full.size) full[idx + 1] else Quality.K128
    }

    /**
     * When the currently playing script stream fails or stalls, try the next available audio
     * source script in the background before downgrading quality or skipping the track.
     */
    private fun tryNextAudioSource(reason: String, resumePositionMs: Long = 0L): Boolean {
        val idx = _state.value.index
        if (idx < 0 || _state.value.queue.getOrNull(idx) == null) return false
        val failedId = currentScriptId ?: return false
        failedScriptIds.add(failedId)
        if (!sources.hasAlternativeScript(failedScriptIds)) return false
        android.util.Log.w(
            "PlaybackController",
            "script $failedId failed ($reason); switching to next audio source in background",
        )
        networkRetryCount = 0
        _state.value = _state.value.copy(
            warning = "当前音源$reason，正在后台尝试备用音源…",
        )
        playAt(
            index = idx,
            qualityCap = null,
            resumePositionMs = resumePositionMs,
            excludeScriptIds = failedScriptIds.toSet(),
        )
        return true
    }

    private fun armStallWatchdog() {
        stallWatchdogJob?.cancel()
        if (_state.value.isMv || !player.playWhenReady) return
        val track = _state.value.currentTrack ?: return
        val startPos = player.currentPosition.coerceAtLeast(0L)
        val trackId = track.id
        stallWatchdogJob = scope.launch {
            delay(10_000L)
            if (_state.value.currentTrack?.id != trackId || _state.value.isMv) return@launch
            if (!player.playWhenReady) return@launch
            val stillBuffering = player.playbackState == Player.STATE_BUFFERING
            val stuckAtStart = player.currentPosition.coerceAtLeast(0L) == startPos && !player.isPlaying
            if (!stillBuffering && !stuckAtStart) return@launch

            if (tryNextAudioSource("缓冲超时", resumePositionMs = startPos)) return@launch

            val current = lastAttemptedQuality
            if (current != null && current != Quality.K128) {
                val below = nextLowerQuality(current)
                android.util.Log.w("PlaybackController", "stream stalled @ ${current.key}; stepping down to ${below.key}")
                _state.value = _state.value.copy(
                    warning = "${current.displayName} 缓冲超时，已自动降档至 ${below.displayName}",
                )
                networkRetryCount = 0
                playAt(_state.value.index, qualityCap = below, resumePositionMs = startPos)
            } else {
                android.util.Log.w("PlaybackController", "stream stalled on ${track.name}; skipping")
                failAndAdvance("缓冲超时")
            }
        }
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _state.value = _state.value.copy(isPlaying = isPlaying)
                if (isPlaying) stallWatchdogJob?.cancel()
                // Pause: drop the audio level immediately so the waveform settles instead
                // of holding whatever amplitude the last decoded chunk reported.
                if (!isPlaying) _audioLevel.value = 0f
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_BUFFERING && player.playWhenReady) {
                    armStallWatchdog()
                } else {
                    stallWatchdogJob?.cancel()
                }
                if (playbackState == Player.STATE_ENDED) {
                    if (_state.value.isMv) exitMv() else handleEnded()
                }
                if (playbackState == Player.STATE_READY) {
                    // A track actually started — clear the consecutive-failure streak.
                    consecutiveFailures = 0
                    _state.value = _state.value.copy(durationMs = player.duration.coerceAtLeast(0))
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                // Format/codec rejections or broken high-tier stream responses (403/404/HTML error page)
                // first try a backup audio source if configured, then step down one quality tier
                // without mutating preferredQuality — so the next track still starts from preferredQuality.
                val isImmediateDowngrade = error.errorCode in FORMAT_REJECT_CODES ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE
                val current = lastAttemptedQuality
                val track = _state.value.currentTrack
                if (isImmediateDowngrade && track != null) {
                    if (tryNextAudioSource("无法播放")) return
                    if (current != null && current != Quality.K128) {
                        val below = nextLowerQuality(current)
                        android.util.Log.w(
                            "PlaybackController",
                            "stream reject @ ${current.key} (${error.errorCodeName}); re-cascading from ${below.key}",
                        )
                        _state.value = _state.value.copy(
                            warning = "${current.displayName} 播放失败，已降档至 ${below.displayName}",
                        )
                        networkRetryCount = 0
                        playAt(_state.value.index, qualityCap = below)
                        return
                    }
                }
                // Transient network — try backup audio source immediately if one exists; otherwise
                // exponential backoff retry up to MAX_NETWORK_RETRIES before stepping down / skipping.
                if (error.errorCode in NETWORK_RETRY_CODES && track != null) {
                    if (tryNextAudioSource("连接失败")) return
                    if (networkRetryCount < MAX_NETWORK_RETRIES) {
                        networkRetryCount++
                        val delayMs = 500L shl (networkRetryCount - 1) // 500ms / 1s / 2s
                        android.util.Log.w(
                            "PlaybackController",
                            "network error (${error.errorCodeName}); retry ${networkRetryCount}/$MAX_NETWORK_RETRIES in ${delayMs}ms",
                        )
                        _state.value = _state.value.copy(
                            warning = "网络不稳定，正在重试 ($networkRetryCount/$MAX_NETWORK_RETRIES)…",
                            resolving = true,
                            error = null,
                        )
                        val trackIdAtRetry = track.id
                        scope.launch {
                            kotlinx.coroutines.delay(delayMs)
                            // Guard: user may have skipped to a different track during the delay.
                            if (_state.value.currentTrack?.id == trackIdAtRetry) {
                                playAt(_state.value.index, qualityCap = lastAttemptedQuality)
                            }
                        }
                        return
                    }
                    if (current != null && current != Quality.K128) {
                        val below = nextLowerQuality(current)
                        android.util.Log.w(
                            "PlaybackController",
                            "network retries exhausted @ ${current.key}; stepping down to ${below.key}",
                        )
                        networkRetryCount = 0
                        _state.value = _state.value.copy(
                            warning = "${current.displayName} 加载失败，已降档至 ${below.displayName}",
                        )
                        playAt(_state.value.index, qualityCap = below)
                        return
                    }
                    // Retries exhausted at lowest tier — this track has failed; auto-skip.
                    android.util.Log.w(
                        "PlaybackController",
                        "network retries exhausted on ${track.name}; skipping to next",
                    )
                    failAndAdvance("网络不稳定")
                    return
                }
                // Any other error — try backup audio source first, then step down once before skipping.
                if (track != null) {
                    if (tryNextAudioSource("播放异常")) return
                    if (current != null && current != Quality.K128) {
                        val below = nextLowerQuality(current)
                        networkRetryCount = 0
                        _state.value = _state.value.copy(
                            warning = "${current.displayName} 播放异常，已降档至 ${below.displayName}",
                        )
                        playAt(_state.value.index, qualityCap = below)
                        return
                    }
                }
                failAndAdvance(error.errorCodeName)
            }
        })
        startPositionTicker()
    }

    // MARK: - queue control

    private var onQueueEndLoader: (suspend () -> List<Track>)? = null
    private var queueEndLoadJob: Job? = null

    fun setQueue(
        tracks: List<Track>,
        startIndex: Int = 0,
        autoPlay: Boolean = true,
        queueTitle: String? = null,
        onQueueEndLoader: (suspend () -> List<Track>)? = null,
    ) {
        if (tracks.isEmpty()) return
        queueEndLoadJob?.cancel()
        queueEndLoadJob = null
        this.onQueueEndLoader = onQueueEndLoader
        consecutiveFailures = 0 // fresh user-initiated queue — start the failure streak over
        _state.value = _state.value.copy(
            queue = tracks,
            queueTitle = queueTitle?.trim()?.takeIf { it.isNotEmpty() },
            index = startIndex.coerceIn(0, tracks.size - 1),
        )
        if (autoPlay) playAt(_state.value.index)
    }

    /** Capture the parts of state we persist across launches. */
    fun snapshot(): PlaybackSnapshot {
        val s = _state.value
        return PlaybackSnapshot(
            queue = s.queue,
            currentIndex = s.index,
            wasPlaying = s.isPlaying,
            repeatModeOrdinal = s.repeatMode.ordinal,
            shuffle = s.shuffle,
        )
    }

    /** Restore queue + index from a snapshot. Resumes playback if the previous session was
     *  playing; URLs are resolved fresh (they expire). Called once from AppContainer.bootstrap. */
    fun restoreSnapshot(s: PlaybackSnapshot) {
        val mode = RepeatMode.values().getOrNull(s.repeatModeOrdinal) ?: RepeatMode.ALL
        _state.value = _state.value.copy(repeatMode = mode, shuffle = s.shuffle)
        if (s.queue.isEmpty() || s.currentIndex !in s.queue.indices) return
        // Stage the queue without auto-play first, so the UI shows the track immediately.
        _state.value = _state.value.copy(queue = s.queue, index = s.currentIndex, isPlaying = false)
        if (s.wasPlaying) playAt(s.currentIndex)
    }

    fun playTrack(track: Track) = setQueue(listOf(track), 0, true)

    fun switchQuality(quality: Quality) {
        preferredQuality = quality
        val idx = _state.value.index
        if (idx < 0 || _state.value.queue.getOrNull(idx) == null) return
        val resumePos = player.currentPosition.coerceAtLeast(0L)
        playAt(idx, qualityCap = quality, resumePositionMs = resumePos)
    }

    fun playAt(
        index: Int,
        qualityCap: Quality? = null,
        resumePositionMs: Long = 0L,
        excludeScriptIds: Set<String> = emptySet(),
    ) {
        val track = _state.value.queue.getOrNull(index) ?: return
        val isFreshAttempt = qualityCap == null && excludeScriptIds.isEmpty()
        // Fresh attempt (no cap and no excluded scripts) clears the last-attempted memory,
        // failed-script set, and network retry counter; cascade/failover retries keep them
        // so [onPlayerError] can keep stepping down or trying the next audio source.
        if (isFreshAttempt) {
            lastAttemptedQuality = null
            currentScriptId = null
            failedScriptIds.clear()
            networkRetryCount = 0
            // Silence the previous song right away. Resolving can take a long time with a slow or
            // dead source (every quality tier × 15s script timeout, then other-platform lookups),
            // and the old track playing on under the new title looked like "切歌没成功".
            runCatching { player.stop() }
            _state.value = _state.value.copy(positionMs = 0)
        }
        val effectivePreferred = qualityCap ?: preferredQuality
        val preservedWarning = if (excludeScriptIds.isNotEmpty()) _state.value.warning else null
        _state.value = _state.value.copy(
            index = index,
            resolving = true,
            error = null,
            warning = preservedWarning,
            isMv = false,
        )
        // Switch lyrics immediately with the metadata — lyrics depend only on the track, not the
        // resolved play URL, so don't make them wait for (or hinge on) a successful audio resolve.
        // Guarded to fresh attempts so a quality-cascade or failover retry doesn't refetch.
        if (isFreshAttempt) loadLyrics(track)
        resolveJob?.cancel()
        cancelBackgroundPlaybackJobs()
        resolveJob = scope.launch {
            // Local fast-path: downloaded tracks + SAF-imported tracks skip the online cascade.
            // localUrlResolver is set up at AppContainer init time.
            val localUrl = runCatching { localUrlResolver?.invoke(track) }.getOrNull()
            // App-private playback cache fast-path (when user didn't explicitly switch quality or failover).
            val cached = if (localUrl == null && isFreshAttempt) {
                runCatching { cacheStore?.findCached(track) }.getOrNull()
            } else {
                null
            }
            val resolved = when {
                localUrl != null -> Result.success(
                    ResolvedTrack(
                        url = localUrl,
                        origin = ResolveOrigin.LocalFile,
                        quality = track.qualities.firstOrNull() ?: effectivePreferred,
                        warning = null,
                    ),
                )
                cached != null -> Result.success(
                    ResolvedTrack(
                        url = android.net.Uri.fromFile(cached.file).toString(),
                        origin = ResolveOrigin.LocalFile,
                        quality = cached.quality,
                        warning = null,
                    ),
                )
                else -> runCatching {
                    sources.resolveMusicURL(track, effectivePreferred, excludeScriptIds = excludeScriptIds)
                }
            }
            val isFromCache = localUrl == null && cached != null
            runCatching {
                playResolvedOrFail(
                    track = track,
                    resolved = resolved,
                    resumePositionMs = resumePositionMs,
                    targetQualityForUpgrade = preferredQuality,
                    isFromCache = isFromCache,
                    usedExcludedScripts = excludeScriptIds.isNotEmpty(),
                )
            }.onFailure { e ->
                android.util.Log.e("PlaybackController", "playAt crashed", e)
                failAndAdvance(e.message ?: e::class.simpleName ?: "播放出错")
            }
        }
    }

    private fun playResolvedOrFail(
        track: Track,
        resolved: Result<ResolvedTrack>,
        resumePositionMs: Long = 0L,
        targetQualityForUpgrade: Quality = preferredQuality,
        isFromCache: Boolean = false,
        usedExcludedScripts: Boolean = false,
    ) {
        resolved.onSuccess { r ->
                val gen = playbackGeneration
                val item = buildMediaItem(track, r.url)
                // Remember the tier & script so onPlayerError can failover to a backup script or
                // re-cascade from one tier below if ExoPlayer rejects the stream.
                lastAttemptedQuality = r.quality
                currentScriptId = r.origin.scriptIdOrNull
                // Successful resolve + setMediaItem → reset the network retry counter so the
                // next track gets a fresh budget.
                networkRetryCount = 0
                player.setMediaItem(item)
                if (resumePositionMs > 0L) {
                    player.seekTo(resumePositionMs)
                }
                player.prepare()
                // Fire the file-header probe so the badge can later clamp the claimed tier
                // down if the bytes turn out to be lower-grade than the script reported.
                // Spec §5.4: clear current spec first, run async, validate URL is still
                // current before publishing.
                _audioSpec.value = null
                probingUrl = r.url
                probeJob?.cancel()
                if (audioSpecProbe != null) {
                    probeJob = scope.launch {
                        val targetUrl = r.url
                        val spec = audioSpecProbe.probe(targetUrl)
                        if (spec != null && probingUrl == targetUrl && playbackGeneration == gen) {
                            _audioSpec.value = spec
                            // Fallback trigger: if a script/direct endpoint claimed high quality
                            // but the actual stream header is downgraded (e.g. < SQ), still look
                            // for a higher quality stream via secondary scripts / other platforms.
                            val measured = displayQuality(r.quality, spec) ?: r.quality
                            val shouldUpgradeAfterProbe =
                                (r.origin != ResolveOrigin.LocalFile || isFromCache) &&
                                    Quality.rank(measured) > Quality.rank(targetQualityForUpgrade) &&
                                    qualityUpgradeJob?.isActive != true
                            if (shouldUpgradeAfterProbe) {
                                scheduleBackgroundQualityUpgrade(
                                    track = track,
                                    targetQuality = targetQualityForUpgrade,
                                    currentResolved = r.copy(quality = measured),
                                    generation = gen,
                                )
                            }
                        }
                    }
                }
                // NOTE: MediaSessionService startup is currently disabled — Android 12+ kills
                // the process via ForegroundServiceDidNotStartInTimeException if the service
                // doesn't post a media notification within 5s, which races with our URL-resolve
                // path. Re-enable once a proper MediaNotification.Provider is in place.
                // ensureService()
                player.playWhenReady = true
                _state.value = _state.value.copy(
                    resolving = false,
                    warning = r.warning,
                    originLabel = if (isFromCache) "本地缓存" else r.origin.label,
                    quality = r.quality,
                )
                onTrackStarted?.invoke(track)

                // If playback had to downgrade below preferred quality (including lower-tier cache,
                // or < SQ where secondary scripts are automatically searched), keep playing
                // immediately while silently searching for a higher-quality stream, preloading it,
                // and switching seamlessly at the same position.
                val canUpgrade = (r.origin != ResolveOrigin.LocalFile || isFromCache) &&
                    Quality.rank(r.quality) > Quality.rank(targetQualityForUpgrade)
                if (canUpgrade) {
                    scheduleBackgroundQualityUpgrade(track, targetQualityForUpgrade, r, gen)
                } else if (r.url.startsWith("http")) {
                    // Cache every listened online track into app-private cacheDir in the background
                    // so future plays are instant and cache vanishes cleanly on uninstall.
                    scheduleBackgroundTrackCache(track, r.url, r.quality, gen)
                }
                // (lyrics already loaded in playAt when the track switched)
            }.onFailure { e ->
                // If backup scripts couldn't resolve this track, fall back to stepping down quality
                // on the original script before giving up and skipping the track.
                val prevQuality = lastAttemptedQuality
                if (usedExcludedScripts && prevQuality != null && prevQuality != Quality.K128) {
                    val below = nextLowerQuality(prevQuality)
                    failedScriptIds.clear()
                    currentScriptId = null
                    networkRetryCount = 0
                    _state.value = _state.value.copy(
                        warning = "备用音源不可用，已降档至 ${below.displayName} 重试",
                    )
                    playAt(_state.value.index, qualityCap = below, resumePositionMs = resumePositionMs)
                    return@onFailure
                }
                // Couldn't get a play URL for this track — auto-skip (or stop after too many).
                failAndAdvance(e.message ?: "无法播放")
            }
    }

    private fun buildMediaItem(track: Track, url: String): MediaItem =
        MediaItem.Builder()
            .setUri(url)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.name)
                    .setArtist(track.singer)
                    .setAlbumTitle(track.albumName)
                    .apply { track.picURL?.let { setArtworkUri(android.net.Uri.parse(it)) } }
                    .build(),
            )
            .build()

    private fun preloadCacheDir(): java.io.File = java.io.File(appContext.cacheDir, "upgrade_preload")

    private fun clearOldPreloadFiles(keepName: String? = null) {
        runCatching {
            preloadCacheDir().listFiles()?.forEach { f ->
                if (keepName == null || f.name != keepName) f.delete()
            }
        }
    }

    private fun scheduleBackgroundTrackCache(
        track: Track,
        url: String,
        quality: Quality,
        generation: Long,
    ) {
        val store = cacheStore ?: return
        val probe = audioSpecProbe ?: return
        cacheJob?.cancel()
        cacheJob = scope.launch {
            delay(1_200)
            if (playbackGeneration != generation || _state.value.currentTrack?.id != track.id || _state.value.isMv) return@launch
            val existing = store.findCached(track)
            if (existing != null && Quality.rank(existing.quality) <= Quality.rank(quality)) return@launch
            val destFile = store.targetFileFor(track)
            val result = probe.preloadToFile(url, destFile)
            if (playbackGeneration != generation) return@launch
            if (result.playable && destFile.exists()) {
                store.commit(track, quality)
            }
        }
    }

    private fun scheduleBackgroundQualityUpgrade(
        track: Track,
        targetQuality: Quality,
        currentResolved: ResolvedTrack,
        generation: Long,
    ) {
        qualityUpgradeJob?.cancel()
        cacheJob?.cancel()
        cacheJob = null
        qualityUpgradeJob = scope.launch {
            // Let the downgraded stream start smoothly first.
            delay(600)
            if (playbackGeneration != generation || _state.value.currentTrack?.id != track.id || _state.value.isMv) return@launch

            val excludeSource = (currentResolved.origin as? ResolveOrigin.OtherSource)?.source
            val upgrade = runCatching {
                sources.findHigherQualityUpgrade(
                    track = track,
                    preferred = targetQuality,
                    currentQuality = currentResolved.quality,
                    excludeSource = excludeSource,
                    currentScriptId = currentResolved.origin.scriptIdOrNull,
                )
            }.getOrNull()

            if (playbackGeneration != generation || _state.value.currentTrack?.id != track.id || _state.value.isMv) return@launch

            if (upgrade == null) {
                // No higher-quality alternative available; gently cache the playing stream instead.
                if (currentResolved.url.startsWith("http")) {
                    scheduleBackgroundTrackCache(track, currentResolved.url, currentResolved.quality, generation)
                }
                return@launch
            }

            // Fully preload the higher-quality stream into local cache BEFORE switching ExoPlayer,
            // so switching to the local file URI is instant with zero network rebuffer stall.
            val probe = audioSpecProbe ?: return@launch
            val store = cacheStore
            val localFile = if (store != null) {
                store.targetFileFor(track)
            } else {
                val fileName = "up_${System.currentTimeMillis()}_${track.id.hashCode().toUInt()}.audio"
                clearOldPreloadFiles(keepName = fileName)
                java.io.File(preloadCacheDir(), fileName)
            }

            val preloadResult = probe.preloadToFile(upgrade.url, localFile)
            if (playbackGeneration != generation || _state.value.currentTrack?.id != track.id || _state.value.isMv) {
                if (store == null) runCatching { localFile.delete() }
                return@launch
            }
            if (!preloadResult.playable || !localFile.exists()) {
                if (store == null) runCatching { localFile.delete() }
                if (currentResolved.url.startsWith("http")) {
                    scheduleBackgroundTrackCache(track, currentResolved.url, currentResolved.quality, generation)
                }
                return@launch
            }
            if (store != null) {
                store.commit(track, upgrade.quality)
            }

            val resumePos = player.currentPosition.coerceAtLeast(0L)
            val wasPlaying = player.playWhenReady
            val localUri = android.net.Uri.fromFile(localFile).toString()
            val upgradeItem = buildMediaItem(track, localUri)
            lastAttemptedQuality = upgrade.quality
            currentScriptId = upgrade.origin.scriptIdOrNull
            networkRetryCount = 0
            probingUrl = localUri
            probeJob?.cancel()
            _audioSpec.value = preloadResult.spec
            player.setMediaItem(upgradeItem, resumePos)
            player.prepare()
            player.playWhenReady = wasPlaying
            val upgradeMsg = "已无缝切换至 ${upgrade.origin.label} · ${upgrade.quality.displayName}"
            _state.value = _state.value.copy(
                originLabel = upgrade.origin.label,
                quality = upgrade.quality,
                warning = upgradeMsg,
            )
        }
    }

    /**
     * A track has definitively failed (couldn't resolve a URL, or an unrecoverable player error).
     * Auto-skip to the next track so the queue keeps going; only stop once
     * [MAX_CONSECUTIVE_FAILURES] tracks fail back-to-back. The streak resets when any track
     * reaches READY (see the player listener). Guarded so a user skipping mid-delay wins.
     */
    private fun failAndAdvance(reason: String) {
        // Stop whatever is still loaded (e.g. a cascade retry's half-played attempt) so a failed
        // track actually goes silent.
        runCatching { player.stop() }
        networkRetryCount = 0
        val s = _state.value
        val failedTrack = s.currentTrack
        val trackLabel = failedTrack?.name?.trim()?.takeIf { it.isNotEmpty() }?.let { "「$it」" } ?: "当前歌曲"

        // If there's only 1 track in the queue and no radio loader to fetch more, don't spin on it.
        if (s.queue.size <= 1 && onQueueEndLoader == null) {
            consecutiveFailures = 0
            val msg = "$trackLabel 无法播放（$reason）"
            _state.value = s.copy(error = msg, resolving = false, warning = null)
            postNotice(msg, isError = true, durationMs = 4_000L)
            return
        }

        consecutiveFailures++
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            consecutiveFailures = 0
            val msg = "连续 $MAX_CONSECUTIVE_FAILURES 首无法播放，已停止（$reason）"
            _state.value = s.copy(
                error = msg,
                resolving = false,
                warning = null,
            )
            postNotice("连续 $MAX_CONSECUTIVE_FAILURES 首无法播放，已暂停", isError = true, durationMs = 4_500L)
            return
        }
        _state.value = s.copy(
            warning = "$trackLabel 无法播放，已自动跳过",
            resolving = false,
            error = null,
        )
        postNotice("$trackLabel 无法播放，已自动跳过，进入下一首", isError = false, durationMs = 3_500L)
        val failedId = failedTrack?.id
        scope.launch {
            delay(400)
            // Only auto-advance if we're still parked on the track that failed (the user may
            // have manually picked another song during the delay).
            if (_state.value.currentTrack?.id == failedId) next()
        }
    }

    /**
     * Toggle audio offload (DSP direct path). Some vendor audio HALs (小米/鸿蒙/坚果 etc.)
     * advertise offload support but crash natively when fed FLAC/Hi-Res through it, so this
     * is exposed as a settings switch. Takes effect on the next format change / track switch.
     */
    fun setAudioOffloadEnabled(enabled: Boolean) {
        val mode = if (enabled) {
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
        } else {
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
        }
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setAudioOffloadPreferences(
                TrackSelectionParameters.AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(mode)
                    .build(),
            )
            .build()
    }

    fun togglePlay() {
        if (player.isPlaying) {
            player.pause()
            return
        }
        // Cold-start path: restoreSnapshot() stages the queue + index in [_state] but only
        // calls playAt() when the previous session was actively playing (wasPlaying=true).
        // If the user left paused, ExoPlayer is empty on relaunch — `player.play()` is a
        // no-op. Lazy-resolve the current track now so the play button actually starts the
        // song that the UI is already showing.
        val s = _state.value
        if (player.mediaItemCount == 0 && s.queue.isNotEmpty() && s.index in s.queue.indices) {
            playAt(s.index)
        } else {
            player.play()
        }
    }

    fun next() {
        val s = _state.value
        if (s.queue.isEmpty()) return
        val loader = onQueueEndLoader
        if (!s.shuffle && s.index + 1 >= s.queue.size && loader != null) {
            if (queueEndLoadJob?.isActive == true) return
            _state.value = _state.value.copy(
                resolving = true,
                warning = "正在获取下一批汽水电台歌曲…",
                error = null,
            )
            queueEndLoadJob = scope.launch {
                val fresh = runCatching { loader() }.getOrDefault(emptyList())
                val cur = _state.value
                // Guard: user switched to another queue while fetching.
                if (onQueueEndLoader !== loader) return@launch
                val existingIds = cur.queue.asSequence().map { it.id }.toHashSet()
                val appended = fresh.filter { it.id !in existingIds }.ifEmpty { fresh }
                if (appended.isNotEmpty()) {
                    val startAt = cur.queue.size
                    _state.value = cur.copy(
                        queue = cur.queue + appended,
                        warning = null,
                    )
                    playAt(startAt)
                } else {
                    _state.value = cur.copy(resolving = false, warning = "暂未获取到更多电台歌曲")
                    if (cur.repeatMode != RepeatMode.OFF) playAt(0) else player.pause()
                }
            }
            return
        }
        val nextIdx = when {
            s.shuffle -> if (s.queue.size <= 1) s.index else randomOther(s.index, s.queue.size)
            s.index + 1 < s.queue.size -> s.index + 1
            s.repeatMode != RepeatMode.OFF -> 0
            else -> { player.pause(); return }
        }
        playAt(nextIdx)
    }

    fun prev() {
        val s = _state.value
        if (s.queue.isEmpty()) return
        if (player.currentPosition > 3000) { player.seekTo(0); return }
        val prevIdx = when {
            s.shuffle -> if (s.queue.size <= 1) s.index else randomOther(s.index, s.queue.size)
            s.index - 1 >= 0 -> s.index - 1
            else -> s.queue.size - 1
        }
        playAt(prevIdx)
    }

    fun seekTo(ms: Long) = player.seekTo(ms.coerceAtLeast(0))

    fun setRepeatMode(mode: RepeatMode) { _state.value = _state.value.copy(repeatMode = mode) }

    fun toggleShuffle() { _state.value = _state.value.copy(shuffle = !_state.value.shuffle) }

    fun stop() {
        resolveJob?.cancel()
        cancelBackgroundPlaybackJobs()
        queueEndLoadJob?.cancel()
        queueEndLoadJob = null
        onQueueEndLoader = null
        player.stop()
        player.clearMediaItems()
        _state.value = PlaybackState()
        _lyrics.value = emptyList()
    }

    // MARK: - MV

    /** Play an MV video url on the same player (UI attaches a PlayerView for output). */
    fun playMvUrl(url: String) {
        resolveJob?.cancel()
        cancelBackgroundPlaybackJobs()
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        player.playWhenReady = true
        _state.value = _state.value.copy(isMv = true, resolving = false, error = null)
    }

    /** Exit MV and resume the current audio track. */
    fun exitMv() {
        if (!_state.value.isMv) return
        _state.value = _state.value.copy(isMv = false)
        playAt(_state.value.index)
    }

    // MARK: - internals

    private fun handleEnded() {
        if (_state.value.repeatMode == RepeatMode.ONE) {
            player.seekTo(0); player.play(); return
        }
        next()
    }

    private fun loadLyrics(track: Track) {
        _lyrics.value = emptyList()
        scope.launch {
            val lines = runCatching { lyricsFetcher.fetch(track) }.getOrDefault(emptyList())
            if (_state.value.currentTrack?.id == track.id) _lyrics.value = lines
        }
    }

    /** Start the MediaSessionService once, so background audio + remote controls work. */
    private fun ensureService() {
        if (serviceStarted) return
        serviceStarted = true
        runCatching {
            ContextCompat.startForegroundService(appContext, Intent(appContext, PlaybackService::class.java))
        }
    }

    private fun randomOther(current: Int, size: Int): Int {
        var i = current
        while (i == current) i = Random.nextInt(size)
        return i
    }

    private fun startPositionTicker() {
        scope.launch {
            while (true) {
                if (player.isPlaying || _state.value.isMv) {
                    _state.value = _state.value.copy(
                        positionMs = player.currentPosition.coerceAtLeast(0),
                        durationMs = player.duration.coerceAtLeast(0),
                    )
                }
                delay(1000)
            }
        }
    }

    fun release() {
        resolveJob?.cancel()
        cancelBackgroundPlaybackJobs()
        clearOldPreloadFiles()
        player.release()
    }

    /** Current ExoPlayer audio session id — what an `Equalizer` etc must bind to. */
    val audioSessionId: Int get() = player.audioSessionId
}
