package com.walkman.tv.playback

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import com.walkman.tv.data.store.PlaybackSnapshot
import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.data.model.Track
import com.walkman.tv.source.ResolveOrigin
import com.walkman.tv.source.ResolvedTrack
import com.walkman.tv.source.SourceManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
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
@OptIn(UnstableApi::class)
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

    private var recovery = PlaybackRecovery()
    private var activeStream: ResolvedTrack? = null
    private var historyRecorded = false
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

    private val appContext = context.applicationContext

    // Allow http <-> https 302 redirects (common across Kuwo/NetEase/QQ/Qishui CDNs),
    // send a standard browser UA so strict CDNs don't stall/reject ExoPlayer's default UA,
    // and bound connect/read timeouts so dead streams never hang indefinitely at 00:00.
    private val httpDataSourceFactory: DefaultHttpDataSource.Factory = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(10_000)
        .setReadTimeoutMs(12_000)
        .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")

    /** Direct (uncached) factory used for MV videos so video segments never evict audio buffers. */
    private val directMediaSourceFactory: MediaSource.Factory = DefaultMediaSourceFactory(
        DefaultDataSource.Factory(appContext, httpDataSourceFactory),
    )

    /**
     * Audio factory wrapping HTTP streams with Media3 [SimpleCache] (sparse byte-range cache) so
     * position-aware background preloading and seamless handoff reuse cached header + audio ranges
     * immediately. `file://` and `content://` bypass [CacheDataSource] via [DefaultDataSource].
     */
    private val audioMediaSourceFactory: MediaSource.Factory = run {
        val streamCache = cacheStore?.getOrCreateStreamCache()
        if (streamCache != null) {
            val cacheDataSourceFactory = CacheDataSource.Factory()
                .setCache(streamCache)
                .setUpstreamDataSourceFactory(httpDataSourceFactory)
                .setCacheReadDataSourceFactory(FileDataSource.Factory())
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            DefaultMediaSourceFactory(DefaultDataSource.Factory(appContext, cacheDataSourceFactory))
        } else {
            directMediaSourceFactory
        }
    }

    val player: ExoPlayer = buildPlayer(
        appContext = appContext,
        mediaSourceFactory = audioMediaSourceFactory,
        levelProcessor = audioLevelProcessor,
        softwareOnly = { forceSoftwareDecoding },
    )

    private val preloadBandwidthMeter by lazy { DefaultBandwidthMeter.getSingletonInstance(appContext) }
    private var preloadTrackSelectorInstance: DefaultTrackSelector? = null
    @Volatile private var activePreloadSource: PreloadMediaSource? = null

    private fun getOrCreatePreloadTrackSelector(): DefaultTrackSelector {
        preloadTrackSelectorInstance?.let { return it }
        return DefaultTrackSelector(appContext).apply {
            init({}, preloadBandwidthMeter)
            preloadTrackSelectorInstance = this
        }
    }

    private fun releaseActivePreloadSource() {
        val src = activePreloadSource
        activePreloadSource = null
        if (src != null) runCatching { src.releasePreloadMediaSource() }
    }

    /**
     * Dedicated [LoadControl] for [PreloadMediaSource].
     *
     * Media3's `PreloadMediaSource` passes the absolute `mediaPeriod.getBufferedPositionUs()`
     * (not relative to `startPositionUs`) into `LoadControl.shouldContinueLoading`, which would
     * cause `DefaultLoadControl`'s 50s cap to refuse preloading past 00:50 of a song. Bounding by
     * allocated bytes lets preloading work identically at any playback position while our
     * [PreloadMediaSource.PreloadControl] governs exact buffered duration ahead of playback.
     */
    private class UpgradePreloadLoadControl(
        private val maxBufferBytes: Int = 32 * 1024 * 1024,
    ) : DefaultLoadControl() {
        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
            getAllocator(parameters.playerId).totalBytesAllocated < maxBufferBytes
    }

    private companion object {
        /** ExoPlayer error codes that point at transient network issues — connection drops,
         *  flaky CDN, expired URL on a paused track, etc. Worth retrying a few times before
         *  giving up on the track. */
        val NETWORK_RETRY_CODES = setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        )

        /** Stop auto-skipping once this many tracks fail back-to-back (a whole playlist of dead
         *  links shouldn't spin forever). */
        const val MAX_CONSECUTIVE_FAILURES = 5

        /**
         * Build the ExoPlayer with settings tuned for music playback on Android TV:
         *
         * - Larger LoadControl buffers (60s max / 30s min target) so a Hi-Res FLAC at
         *   ~10 Mbps doesn't constantly underrun on slower connections; the start
         *   threshold (1.5s) keeps perceived play latency low.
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
            mediaSourceFactory: MediaSource.Factory,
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
        queueEndLoadJob?.cancel()
        queueEndLoadJob = null
        probeJob?.cancel()
        probeJob = null
        qualityUpgradeJob?.cancel()
        qualityUpgradeJob = null
        releaseActivePreloadSource()
        cacheJob?.cancel()
        cacheJob = null
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
    }

    private fun recoverStream(reason: String, transient: Boolean, position: Long) {
        val stream = activeStream ?: return
        val track = _state.value.currentTrack ?: return
        activeStream = null
        val attempt = recovery.afterFailure(
            track.source, stream, transient, sources::hasAlternativeScript,
        )
        if (attempt == null) {
            failAndAdvance(reason)
            return
        }
        player.stop()
        val message = when {
            attempt.delayMs > 0 -> "网络不稳定，正在重试…"
            Quality.rank(attempt.quality) > Quality.rank(stream.quality) ->
                "$reason，已降档至 ${attempt.quality.displayName}"
            else -> "$reason，正在尝试其他音源…"
        }
        _state.value = _state.value.copy(warning = message)
        playAt(_state.value.index, attempt.quality, position, attempt.excludedScripts, attempt.delayMs)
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

            recoverStream("缓冲超时", transient = false, position = startPos)
        }
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _state.value = _state.value.copy(isPlaying = isPlaying)
                if (isPlaying) {
                    ensureService()
                    stallWatchdogJob?.cancel()
                    if (!_state.value.isMv && activeStream != null && !historyRecorded) {
                        historyRecorded = true
                        _state.value.currentTrack?.let { onTrackStarted?.invoke(it) }
                    }
                }
                // Pause: drop the audio level immediately so the waveform settles instead
                // of holding whatever amplitude the last decoded chunk reported.
                if (!isPlaying) _audioLevel.value = 0f
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) stallWatchdogJob?.cancel()
                else if (player.playbackState == Player.STATE_BUFFERING) armStallWatchdog()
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
                    _state.value = _state.value.copy(durationMs = player.duration.coerceAtLeast(0))
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (_state.value.isMv) {
                    exitMv()
                    return
                }
                recoverStream(
                    error.errorCodeName, error.errorCode in NETWORK_RETRY_CODES,
                    player.currentPosition.coerceAtLeast(0L),
                )
            }
        })
        startPositionTicker()
    }

    // MARK: - queue control

    private var onQueueEndLoader: (suspend () -> List<Track>)? = null
    private var queueEndLoadJob: Job? = null
    internal val canLoadMoreTracks: Boolean get() = onQueueEndLoader != null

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
        recovery = PlaybackRecovery()
        playAt(idx, qualityCap = quality, resumePositionMs = resumePos)
    }

    fun playAt(index: Int) = playAt(index, qualityCap = null)

    private fun playAt(
        index: Int,
        qualityCap: Quality?,
        resumePositionMs: Long = 0L,
        excludeScriptIds: Set<String> = emptySet(),
        retryDelayMs: Long = 0,
    ) {
        val track = _state.value.queue.getOrNull(index) ?: return
        val isFreshAttempt = qualityCap == null && excludeScriptIds.isEmpty()
        activeStream = null
        if (isFreshAttempt) {
            recovery = PlaybackRecovery()
            historyRecorded = false
            // Silence the previous song right away. Resolving can take a long time with a slow or
            // dead source (every quality tier × 15s script timeout, then other-platform lookups),
            // and the old track playing on under the new title looked like "切歌没成功".
            runCatching { player.stop() }
            _state.value = _state.value.copy(positionMs = 0)
        }
        val effectivePreferred = qualityCap ?: preferredQuality
        val isManualQualitySwitch = qualityCap != null && !recovery.recovering
        val resolveStartQuality = PlaybackUpgradePolicy.initialPlayQuality(
            source = track.source,
            preferred = effectivePreferred,
            isManualQualitySwitch = isManualQualitySwitch,
        )
        val startedFastOnQishui = track.source == SourceID.QS &&
            !isManualQualitySwitch &&
            Quality.rank(resolveStartQuality) > Quality.rank(effectivePreferred)
        val preservedWarning = if (recovery.recovering) _state.value.warning else null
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
        val session = recovery
        val generation = playbackGeneration
        resolveJob = scope.launch {
            if (retryDelayMs > 0) delay(retryDelayMs)
            // Local fast-path: downloaded tracks + SAF-imported tracks skip the online cascade.
            // localUrlResolver is set up at AppContainer init time.
            val localUrl = if (session.recovering) null else runCatching { localUrlResolver?.invoke(track) }.getOrNull()
            ensureActive()
            // App-private playback cache fast-path (when user didn't explicitly switch quality or failover).
            val cached = if (localUrl == null && isFreshAttempt) {
                runCatching { cacheStore?.findCached(track) }.getOrNull()
            } else {
                null
            }
            ensureActive()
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
                    sources.resolveMusicURL(
                        track, resolveStartQuality,
                        excludeScriptIds = excludeScriptIds,
                        excludeDirectSources = session.excludedDirectSources,
                        excludeUrls = session.rejectedUrls,
                    )
                }
            }
            ensureActive()
            if (generation != playbackGeneration) return@launch
            val isFromCache = localUrl == null && cached != null
            val usedFastStart = startedFastOnQishui && localUrl == null
            runCatching {
                playResolvedOrFail(
                    track = track,
                    resolved = resolved,
                    resumePositionMs = resumePositionMs,
                    targetQualityForUpgrade = preferredQuality,
                    isFromCache = isFromCache,
                    usedExcludedScripts = excludeScriptIds.isNotEmpty(),
                    startedFastOnQishui = usedFastStart,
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
        startedFastOnQishui: Boolean = false,
    ) {
        resolved.onSuccess { r ->
                val gen = playbackGeneration
                val item = buildMediaItem(track, r.url)
                activeStream = r
                player.setMediaSource(directMediaSourceFactory.createMediaSource(item))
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
                            val shouldUpgradeAfterProbe = !recovery.recovering &&
                                (r.origin != ResolveOrigin.LocalFile || isFromCache) &&
                                    Quality.rank(measured) > Quality.rank(targetQualityForUpgrade) &&
                                    qualityUpgradeJob?.isActive != true
                            if (shouldUpgradeAfterProbe) {
                                scheduleBackgroundQualityUpgrade(
                                    track = track,
                                    targetQuality = targetQualityForUpgrade,
                                    currentResolved = r.copy(quality = measured),
                                    generation = gen,
                                    startedFastOnQishui = startedFastOnQishui,
                                )
                            }
                        }
                    }
                }
                player.playWhenReady = true
                val canUpgrade = !recovery.recovering && (r.origin != ResolveOrigin.LocalFile || isFromCache) &&
                    Quality.rank(r.quality) > Quality.rank(targetQualityForUpgrade)
                val initialWarning = r.warning ?: if (startedFastOnQishui && canUpgrade) {
                    "已先以 ${r.quality.displayName} 播放，后台查找更高音质…"
                } else {
                    null
                }
                _state.value = _state.value.copy(
                    resolving = false,
                    warning = initialWarning,
                    originLabel = if (isFromCache) "本地缓存" else r.origin.label,
                    quality = r.quality,
                )

                // If playback started below preferred quality (including Qishui FLAC24 fast-start,
                // lower-tier cache, or < SQ), keep playing immediately while silently finding a
                // verified higher-quality stream, pre-buffering from the current playback position
                // onwards, and swapping cleanly once enough buffer is ready.
                if (canUpgrade) {
                    scheduleBackgroundQualityUpgrade(
                        track = track,
                        targetQuality = targetQualityForUpgrade,
                        currentResolved = r,
                        generation = gen,
                        startedFastOnQishui = startedFastOnQishui,
                    )
                } else if (r.url.startsWith("http")) {
                    // Cache every listened online track into app-private cacheDir in the background
                    // so future plays are instant and cache vanishes cleanly on uninstall.
                    scheduleBackgroundTrackCache(track, r.url, r.quality, gen)
                }
                // (lyrics already loaded in playAt when the track switched)
            }.onFailure { e ->
                // If backup scripts couldn't resolve this track, fall back to stepping down quality
                // on the original script before giving up and skipping the track.
                if (usedExcludedScripts) {
                    recovery.lowerTier()?.let { next ->
                        _state.value = _state.value.copy(
                            warning = "备用音源不可用，已降档至 ${next.quality.displayName} 重试",
                        )
                        playAt(_state.value.index, next.quality, resumePositionMs)
                        return@onFailure
                    }
                }
                // Couldn't get a play URL for this track — auto-skip (or stop after too many).
                failAndAdvance(e.message ?: "无法播放")
            }
    }

    private fun buildMediaItem(track: Track, url: String, cacheKey: String? = null): MediaItem =
        MediaItem.Builder()
            .setUri(url)
            .apply { if (cacheKey != null) setCustomCacheKey(cacheKey) }
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.name)
                    .setArtist(track.singer)
                    .setAlbumTitle(track.albumName)
                    .apply { track.picURL?.let { setArtworkUri(android.net.Uri.parse(it)) } }
                    .build(),
            )
            .build()

    private fun streamCacheKey(track: Track, quality: Quality, url: String): String {
        val raw = "${track.id}|${quality.key}|$url"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return "st_" + digest.take(12).joinToString("") { "%02x".format(it) }
    }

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

    private sealed interface PreloadOutcome {
        data class Ready(val bufferedEndMs: Long, val loadedToEnd: Boolean) : PreloadOutcome
        data class Failed(val reason: String) : PreloadOutcome
    }

    private enum class UpgradeSwitchOutcome {
        SWITCHED,
        REPRELOAD_NEEDED,
        TRACK_ENDING,
        FAILED,
        ABORTED,
    }

    private fun isStillCurrentTrack(trackId: String, generation: Long): Boolean =
        playbackGeneration == generation && _state.value.currentTrack?.id == trackId && !_state.value.isMv

    private fun clearSearchingWarningIfPresent() {
        val w = _state.value.warning ?: return
        if (w.contains("后台查找")) {
            _state.value = _state.value.copy(warning = null)
        }
    }

    private fun scheduleBackgroundQualityUpgrade(
        track: Track,
        targetQuality: Quality,
        currentResolved: ResolvedTrack,
        generation: Long,
        startedFastOnQishui: Boolean = false,
    ) {
        qualityUpgradeJob?.cancel()
        releaseActivePreloadSource()
        cacheJob?.cancel()
        cacheJob = null
        qualityUpgradeJob = scope.launch {
            // Let the initial stream settle before issuing background upgrade probes.
            delay(400)
            if (!isStillCurrentTrack(track.id, generation)) return@launch

            // Give the in-flight header probe a short window so we compare against the real
            // measured quality (catches scripts that claimed FLAC24/FLAC but returned MP3).
            val inFlightProbe = probeJob
            if (inFlightProbe != null && inFlightProbe.isActive) {
                withTimeoutOrNull(1_200L) { inFlightProbe.join() }
            }
            if (!isStillCurrentTrack(track.id, generation)) return@launch

            val effectiveCurrentQuality = displayQuality(currentResolved.quality, _audioSpec.value)
                ?: currentResolved.quality
            val currentRank = Quality.rank(effectiveCurrentQuality)
            if (currentRank <= Quality.rank(targetQuality)) {
                clearSearchingWarningIfPresent()
                if (currentResolved.url.startsWith("http")) {
                    scheduleBackgroundTrackCache(track, currentResolved.url, effectiveCurrentQuality, generation)
                }
                return@launch
            }

            // Skip upgrading if the track is already near its outro.
            if (PlaybackUpgradePolicy.computePreloadStartMs(
                    currentPositionMs = player.currentPosition.coerceAtLeast(0L),
                    durationMs = player.duration.coerceAtLeast(0L),
                    isPlaying = player.isPlaying,
                ) == null
            ) {
                clearSearchingWarningIfPresent()
                return@launch
            }

            // If Qishui fast-start fell through to another platform capped at FLAC24, keep that
            // platform eligible for higher tiers (MASTER..HIRES) in the background.
            val excludeSource = if (startedFastOnQishui) {
                null
            } else {
                (currentResolved.origin as? ResolveOrigin.OtherSource)?.source
            }
            val probe = audioSpecProbe
            val rejectedUrls = mutableSetOf(currentResolved.url)

            for (attempt in 0 until 2) {
                if (!isStillCurrentTrack(track.id, generation)) return@launch

                val upgrade = runCatching {
                    sources.findHigherQualityUpgrade(
                        track = track,
                        preferred = targetQuality,
                        currentQuality = effectiveCurrentQuality,
                        excludeSource = excludeSource,
                        currentScriptId = currentResolved.origin.scriptIdOrNull,
                        startedFastOnQishui = startedFastOnQishui,
                        excludeUrls = rejectedUrls,
                        verifyCandidate = { candidate ->
                            if (probe == null) {
                                SourceManager.VerifiedUpgrade(candidate, candidate.quality)
                            } else {
                                val check = probe.verifyPlayableAndProbe(candidate.url)
                                if (!check.playable) {
                                    null
                                } else {
                                    val measured = displayQuality(candidate.quality, check.spec) ?: candidate.quality
                                    if (Quality.rank(measured) < currentRank) {
                                        SourceManager.VerifiedUpgrade(
                                            track = candidate.copy(quality = measured),
                                            effectiveQuality = measured,
                                            spec = check.spec,
                                        )
                                    } else {
                                        // Reject fake-downgraded streams that aren't actually better.
                                        null
                                    }
                                }
                            }
                        },
                    )
                }.getOrNull()

                if (!isStillCurrentTrack(track.id, generation)) return@launch

                if (upgrade == null) {
                    clearSearchingWarningIfPresent()
                    if (currentResolved.url.startsWith("http")) {
                        scheduleBackgroundTrackCache(track, currentResolved.url, effectiveCurrentQuality, generation)
                    }
                    return@launch
                }

                // Pre-buffer starting from the current playback position (+ short lead) via Media3
                // PreloadMediaSource + SimpleCache — avoids downloading already-played intro bytes
                // and swaps as soon as ~8s ahead is buffered instead of waiting for 100% of the file.
                val outcome = prebufferAndSwitchUpgrade(track, upgrade, generation)
                when (outcome) {
                    UpgradeSwitchOutcome.SWITCHED -> return@launch
                    UpgradeSwitchOutcome.ABORTED -> return@launch
                    UpgradeSwitchOutcome.TRACK_ENDING -> {
                        clearSearchingWarningIfPresent()
                        return@launch
                    }
                    UpgradeSwitchOutcome.REPRELOAD_NEEDED, UpgradeSwitchOutcome.FAILED -> {
                        rejectedUrls.add(upgrade.track.url)
                    }
                }
            }

            if (isStillCurrentTrack(track.id, generation)) {
                clearSearchingWarningIfPresent()
                if (currentResolved.url.startsWith("http")) {
                    scheduleBackgroundTrackCache(track, currentResolved.url, effectiveCurrentQuality, generation)
                }
            }
        }
    }

    /**
     * Incrementally pre-buffer [upgrade] starting at the current playback position (via HTTP Range
     * seek inside Media3 [PreloadMediaSource] backed by [SimpleCache]) and swap ExoPlayer cleanly
     * once [PlaybackUpgradePolicy.TARGET_PRELOAD_BUFFER_MS] ahead is buffered.
     */
    private suspend fun prebufferAndSwitchUpgrade(
        track: Track,
        upgrade: SourceManager.VerifiedUpgrade,
        generation: Long,
    ): UpgradeSwitchOutcome {
        val cacheKey = if (upgrade.track.url.startsWith("http")) {
            streamCacheKey(track, upgrade.effectiveQuality, upgrade.track.url)
        } else {
            null
        }
        val upgradeItem = buildMediaItem(track, upgrade.track.url, cacheKey)

        // Allow at most 1 re-preload if the user scrubs far away or pauses mid-preload.
        repeat(2) {
            if (!isStillCurrentTrack(track.id, generation)) return UpgradeSwitchOutcome.ABORTED

            val startPos = PlaybackUpgradePolicy.computePreloadStartMs(
                currentPositionMs = player.currentPosition.coerceAtLeast(0L),
                durationMs = player.duration.coerceAtLeast(0L),
                isPlaying = player.isPlaying,
            ) ?: return UpgradeSwitchOutcome.TRACK_ENDING

            val outcome = runSinglePreloadAttempt(
                track = track,
                upgrade = upgrade,
                upgradeItem = upgradeItem,
                preloadStartMs = startPos,
                generation = generation,
            )
            if (outcome != UpgradeSwitchOutcome.REPRELOAD_NEEDED) return outcome
        }
        return UpgradeSwitchOutcome.FAILED
    }

    private suspend fun runSinglePreloadAttempt(
        track: Track,
        upgrade: SourceManager.VerifiedUpgrade,
        upgradeItem: MediaItem,
        preloadStartMs: Long,
        generation: Long,
    ): UpgradeSwitchOutcome {
        val liveMainPosMs = AtomicLong(player.currentPosition.coerceAtLeast(0L))
        val lastBufferedEndMs = AtomicLong(preloadStartMs)
        val preloadDeferred = CompletableDeferred<PreloadOutcome>()

        val preloadControl = object : PreloadMediaSource.PreloadControl {
            override fun onSourcePrepared(mediaSource: PreloadMediaSource): Boolean =
                !preloadDeferred.isCompleted

            override fun onTracksSelected(mediaSource: PreloadMediaSource): Boolean =
                !preloadDeferred.isCompleted

            override fun onContinueLoadingRequested(
                mediaSource: PreloadMediaSource,
                bufferedDurationUs: Long,
            ): Boolean {
                if (preloadDeferred.isCompleted) return false
                val bufMs = (bufferedDurationUs / 1_000L).coerceAtLeast(0L)
                val bufEndMs = preloadStartMs + bufMs
                lastBufferedEndMs.set(bufEndMs)
                val ready = PlaybackUpgradePolicy.isPreloadReadyForSwitch(
                    preloadStartMs = preloadStartMs,
                    bufferedDurationMs = bufMs,
                    livePositionMs = liveMainPosMs.get(),
                    loadedToEnd = false,
                )
                if (ready) {
                    preloadDeferred.complete(PreloadOutcome.Ready(bufferedEndMs = bufEndMs, loadedToEnd = false))
                    return false
                }
                return true
            }

            override fun onLoadedToTheEndOfSource(mediaSource: PreloadMediaSource) {
                preloadDeferred.complete(
                    PreloadOutcome.Ready(bufferedEndMs = lastBufferedEndMs.get(), loadedToEnd = true),
                )
            }

            override fun onLoadingUnableToContinue(mediaSource: PreloadMediaSource): Boolean {
                val bufEnd = lastBufferedEndMs.get()
                val effectiveStart = maxOf(preloadStartMs, liveMainPosMs.get())
                if (bufEnd - effectiveStart >= PlaybackUpgradePolicy.MIN_SWITCH_AHEAD_MS) {
                    preloadDeferred.complete(PreloadOutcome.Ready(bufferedEndMs = bufEnd, loadedToEnd = false))
                } else {
                    preloadDeferred.complete(PreloadOutcome.Failed("unable to continue preloading"))
                }
                return false
            }

            override fun onUsedByPlayer(mediaSource: PreloadMediaSource) = Unit

            override fun onPreloadError(error: PreloadException, mediaSource: PreloadMediaSource) {
                preloadDeferred.complete(PreloadOutcome.Failed(error.message ?: "preload error"))
            }
        }

        val rendererCaps = Array(player.rendererCount) { idx -> player.getRenderer(idx).capabilities }
        val preloadSource = PreloadMediaSource.Factory(
            audioMediaSourceFactory,
            preloadControl,
            getOrCreatePreloadTrackSelector(),
            preloadBandwidthMeter,
            rendererCaps,
            UpgradePreloadLoadControl(),
            player.playbackLooper,
        ).createMediaSource(upgradeItem)

        activePreloadSource = preloadSource
        var handedToPlayer = false
        try {
            preloadSource.preload(preloadStartMs * 1_000L)

            val deadlineNanos = System.nanoTime() + PlaybackUpgradePolicy.PRELOAD_TIMEOUT_MS * 1_000_000L
            var result: PreloadOutcome? = null
            while (result == null) {
                if (!isStillCurrentTrack(track.id, generation)) return UpgradeSwitchOutcome.ABORTED
                val curPos = player.currentPosition.coerceAtLeast(0L)
                liveMainPosMs.set(curPos)
                val dur = player.duration.coerceAtLeast(0L)
                if (dur > 0L && dur - curPos < PlaybackUpgradePolicy.MIN_REMAINING_FOR_UPGRADE_MS) {
                    return UpgradeSwitchOutcome.TRACK_ENDING
                }
                val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) {
                    android.util.Log.d("PlaybackController", "upgrade preload timed out for ${upgrade.track.origin.label}@${upgrade.effectiveQuality.key}")
                    return UpgradeSwitchOutcome.FAILED
                }
                result = withTimeoutOrNull(minOf(150L, remainingMs)) { preloadDeferred.await() }
            }

            val ready = when (result) {
                is PreloadOutcome.Ready -> result
                is PreloadOutcome.Failed -> {
                    android.util.Log.d("PlaybackController", "upgrade preload failed: ${result.reason}")
                    return UpgradeSwitchOutcome.FAILED
                }
            }

            // Coordinate the exact switch moment so the user hears neither a backward repeat nor a
            // forward skip, preferring zero-copy PreloadMediaPeriod reuse when right at preloadStartMs
            // and falling back to instant SimpleCache playback if playback moved ahead while buffering.
            while (true) {
                if (!isStillCurrentTrack(track.id, generation)) return UpgradeSwitchOutcome.ABORTED
                val curPos = player.currentPosition.coerceAtLeast(0L)
                val dur = player.duration.coerceAtLeast(0L)
                if (dur > 0L && dur - curPos < PlaybackUpgradePolicy.MIN_REMAINING_FOR_UPGRADE_MS) {
                    return UpgradeSwitchOutcome.TRACK_ENDING
                }
                when (
                    val decision = PlaybackUpgradePolicy.decideHandoffMode(
                        preloadStartMs = preloadStartMs,
                        bufferedEndMs = ready.bufferedEndMs,
                        loadedToEnd = ready.loadedToEnd,
                        livePositionMs = curPos,
                        isPlaying = player.isPlaying,
                    )
                ) {
                    is PlaybackUpgradePolicy.HandoffDecision.WaitForStart -> {
                        delay(minOf(decision.waitMs, 50L).coerceAtLeast(16L))
                    }
                    is PlaybackUpgradePolicy.HandoffDecision.DirectPreloadPeriod -> {
                        val wasPlaying = player.playWhenReady
                        handedToPlayer = true
                        if (activePreloadSource === preloadSource) activePreloadSource = null
                        commitUpgradedStream(upgrade, upgrade.track.url)
                        player.setMediaSource(preloadSource, decision.positionMs)
                        player.prepare()
                        player.playWhenReady = wasPlaying
                        return UpgradeSwitchOutcome.SWITCHED
                    }
                    is PlaybackUpgradePolicy.HandoffDecision.CachedMediaItem -> {
                        val wasPlaying = player.playWhenReady
                        if (activePreloadSource === preloadSource) activePreloadSource = null
                        runCatching { preloadSource.releasePreloadMediaSource() }
                        handedToPlayer = true // already released above
                        commitUpgradedStream(upgrade, upgrade.track.url)
                        player.setMediaItem(upgradeItem, decision.positionMs)
                        player.prepare()
                        player.playWhenReady = wasPlaying
                        return UpgradeSwitchOutcome.SWITCHED
                    }
                    PlaybackUpgradePolicy.HandoffDecision.RepreloadAtCurrent -> {
                        return UpgradeSwitchOutcome.REPRELOAD_NEEDED
                    }
                }
            }
        } finally {
            if (!handedToPlayer) {
                if (activePreloadSource === preloadSource) activePreloadSource = null
                runCatching { preloadSource.releasePreloadMediaSource() }
            }
        }
    }

    private fun commitUpgradedStream(upgrade: SourceManager.VerifiedUpgrade, streamUrl: String) {
        activeStream = upgrade.track
        probingUrl = streamUrl
        probeJob?.cancel()
        _audioSpec.value = upgrade.spec
        val upgradeMsg = "已无缝切换至 ${upgrade.track.origin.label} · ${upgrade.effectiveQuality.displayName}"
        _state.value = _state.value.copy(
            originLabel = upgrade.track.origin.label,
            quality = upgrade.effectiveQuality,
            warning = upgradeMsg,
        )
    }

    /**
     * A track has definitively failed (couldn't resolve a URL, or an unrecoverable player error).
     * Auto-skip to the next track so the queue keeps going; only stop once
     * [MAX_CONSECUTIVE_FAILURES] tracks fail back-to-back.
     */
    private fun failAndAdvance(reason: String) {
        activeStream = null
        cancelBackgroundPlaybackJobs()
        player.stop()
        player.clearMediaItems()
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
        val failedGeneration = playbackGeneration
        scope.launch {
            delay(400)
            // Only auto-advance if we're still parked on the track that failed (the user may
            // have manually picked another song during the delay).
            if (playbackGeneration == failedGeneration) next()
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
        if (s.resolving) return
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
            resolveJob?.cancel()
            cancelBackgroundPlaybackJobs()
            _state.value = _state.value.copy(
                resolving = true,
                warning = "正在获取下一批汽水电台歌曲…",
                error = null,
            )
            val generation = playbackGeneration
            queueEndLoadJob = scope.launch {
                val fresh = runCatching { loader() }.getOrDefault(emptyList())
                val cur = _state.value
                ensureActive()
                if (playbackGeneration != generation || onQueueEndLoader !== loader) return@launch
                val existingIds = cur.queue.asSequence().map { it.id }.toHashSet()
                val appended = fresh.filter { existingIds.add(it.id) }
                if (appended.isNotEmpty()) {
                    val startAt = cur.queue.size
                    _state.value = cur.copy(
                        queue = cur.queue + appended,
                        warning = null,
                    )
                    playAt(startAt)
                } else {
                    _state.value = cur.copy(resolving = false, warning = "暂未获取到更多电台歌曲")
                    if (cur.repeatMode != RepeatMode.OFF && cur.queue.size > 1) playAt(0)
                    else player.pause()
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
        onQueueEndLoader = null
        activeStream = null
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
        activeStream = null
        player.setMediaSource(directMediaSourceFactory.createMediaSource(MediaItem.fromUri(url)))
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

    /** Check on each playback start so resuming can restore a service Android stopped. */
    private fun ensureService() {
        if (PlaybackService.running) return
        runCatching {
            // Media3 promotes itself when it posts the media notification. A foreground
            // service start would arm Android's watchdog before that notification is ready.
            appContext.startService(Intent(appContext, PlaybackService::class.java))
        }.onFailure {
            android.util.Log.w("PlaybackController", "Could not start media session service", it)
        }
    }

    /** Main-thread playback position for lyrics. In idle, ExoPlayer may still point at the old track. */
    val livePositionMs: Long
        get() = if (player.playbackState == Player.STATE_IDLE) _state.value.positionMs
        else player.currentPosition.coerceAtLeast(0L)

    private fun randomOther(current: Int, size: Int): Int {
        var i = current
        while (i == current) i = Random.nextInt(size)
        return i
    }

    private fun startPositionTicker() {
        scope.launch {
            while (true) {
                if (player.isPlaying && activeStream != null && player.currentPosition >= 5_000L) {
                    consecutiveFailures = 0
                }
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
        runCatching { preloadTrackSelectorInstance?.release() }
        preloadTrackSelectorInstance = null
        clearOldPreloadFiles()
        scope.cancel()
        player.release()
    }

    /** Current ExoPlayer audio session id — what an `Equalizer` etc must bind to. */
    val audioSessionId: Int get() = player.audioSessionId
}
