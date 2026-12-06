package com.walkman.tv.di

import android.content.Context
import com.walkman.tv.data.store.LibraryStore
import com.walkman.tv.data.store.PlaybackSnapshotStore
import com.walkman.tv.data.store.ScriptStore
import com.walkman.tv.data.store.SearchHistoryStore
import com.walkman.tv.data.store.SettingsStore
import com.walkman.tv.playback.EqualizerManager
import com.walkman.tv.playback.LyricsFetcher
import com.walkman.tv.playback.PlaybackController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import com.walkman.tv.source.OtherSourceFinder
import com.walkman.tv.source.SourceManager
import com.walkman.tv.source.builtin.BuiltInLyricResolver
import com.walkman.tv.source.builtin.BuiltInResolver
import com.walkman.tv.source.catalog.Boards
import com.walkman.tv.source.catalog.CatalogHttp
import com.walkman.tv.source.catalog.Catalogs
import com.walkman.tv.source.catalog.MvResolver
import com.walkman.tv.source.catalog.Songlists
import com.walkman.tv.source.js.ScriptHttpClient
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Hand-rolled dependency container (no Hilt). Holds app-wide singletons; created once in [App].
 */
class AppContainer(val appContext: Context) {

    /** Process-wide event bus for hardware-key events (e.g. KEYCODE_MENU). */
    val events: AppEvents = AppEvents()

    /** In-app HTTP server backing the phone-to-TV QR flow. null when start failed. */
    @Volatile var localServer: LocalServer? = null
        private set

    val httpClient: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 12
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .dns(Ipv4FirstDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val preload: String by lazy {
        appContext.assets.open("script/user-api-preload.js").use { it.readBytes().toString(Charsets.UTF_8) }
    }

    val catalogHttp by lazy { CatalogHttp(httpClient) }
    val qishuiAccount by lazy { com.walkman.tv.cloud.QishuiAccount(appContext, httpClient) }
    val neteaseAccount by lazy { com.walkman.tv.cloud.NeteaseAccount(appContext, catalogHttp) }
    val qqAccount by lazy { com.walkman.tv.cloud.QqAccount(appContext, httpClient, catalogHttp) }
    val cloudSelection by lazy { com.walkman.tv.cloud.CloudSelection(appContext) }

    val catalogs by lazy { Catalogs(catalogHttp, qishuiAccount) }
    val hotSearch by lazy { com.walkman.tv.source.catalog.HotSearch(catalogHttp) }
    val boards by lazy { Boards(catalogHttp) }
    val songlists by lazy { Songlists(catalogHttp, qishuiAccount) }
    /** Backs the recommend (discover) right column — heroes / recommendations / boards. */
    val homeStore by lazy { com.walkman.tv.ui.recommend.HomeStore(songlists, boards) }
    val mvResolver by lazy { MvResolver(catalogHttp) }

    private val scriptHttp by lazy { ScriptHttpClient(httpClient) }
    private val builtInResolver by lazy { BuiltInResolver(httpClient, qishuiAccount) }
    private val builtInLyricResolver by lazy { BuiltInLyricResolver(catalogHttp, qishuiAccount) }
    private val otherSourceFinder by lazy { OtherSourceFinder(catalogs) }

    val sourceManager: SourceManager by lazy {
        SourceManager(preload, scriptHttp, otherSourceFinder, builtInResolver)
    }

    private val lyricsFetcher by lazy {
        LyricsFetcher(sourceManager, builtInLyricResolver, otherSourceFinder)
    }

    /** Created eagerly on the main thread in [App] (ExoPlayer needs a consistent looper). */
    lateinit var playbackController: PlaybackController
        private set

    val equalizerManager: EqualizerManager by lazy {
        EqualizerManager { playbackController.audioSessionId }
    }

    /** In-app updater — checks GitHub Releases, downloads the ABI-matched APK, launches install. */
    val updateManager: com.walkman.tv.playback.update.UpdateManager by lazy {
        com.walkman.tv.playback.update.UpdateManager(appContext, httpClient)
    }

    val scriptStore: ScriptStore by lazy { ScriptStore(appContext, sourceManager) }
    val libraryStore: LibraryStore by lazy { LibraryStore(appContext) }
    val lxSyncClient by lazy { com.walkman.tv.cloud.LxSyncClient(appContext, httpClient, libraryStore) }
    val settingsStore: SettingsStore by lazy { SettingsStore(appContext) }
    val playbackSnapshotStore: PlaybackSnapshotStore by lazy { PlaybackSnapshotStore(appContext) }
    val searchHistoryStore: SearchHistoryStore by lazy { SearchHistoryStore(appContext) }
    val coverCache: com.walkman.tv.data.store.CoverCache by lazy {
        com.walkman.tv.data.store.CoverCache(appContext)
    }
    val downloadStore: com.walkman.tv.data.store.DownloadStore by lazy {
        com.walkman.tv.data.store.DownloadStore(appContext)
    }
    val localFolderStore: com.walkman.tv.data.store.LocalFolderStore by lazy {
        com.walkman.tv.data.store.LocalFolderStore(appContext)
    }
    val downloadCoordinator: com.walkman.tv.playback.download.DownloadCoordinator by lazy {
        com.walkman.tv.playback.download.DownloadCoordinator(
            store = downloadStore,
            sources = sourceManager,
            coverCache = coverCache,
            http = httpClient,
            lyricsFetcher = lyricsFetcher,
            catalogHttp = catalogHttp,
        )
    }
    val localMusicStore: com.walkman.tv.playback.local.LocalMusicStore by lazy {
        com.walkman.tv.playback.local.LocalMusicStore(
            context = appContext,
            localFolderStore = localFolderStore,
            coverCache = coverCache,
        )
    }

    val playbackCacheStore: com.walkman.tv.playback.PlaybackCacheStore by lazy {
        com.walkman.tv.playback.PlaybackCacheStore(appContext)
    }

    /** Process-lived scope used for operations that mustn't be cancelled by a UI navigation
     *  (e.g. settings → script delete). Public so screens can opt into it explicitly. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun initPlayback() {
        if (!::playbackController.isInitialized) {
            playbackController = PlaybackController(
                appContext,
                sourceManager,
                lyricsFetcher,
                com.walkman.tv.playback.AudioSpecProbe(httpClient),
                playbackCacheStore,
            )
            playbackController.onTrackStarted = { track ->
                appScope.launch { libraryStore.recordHistory(track) }
            }
            // Local-first URL resolver — downloads + SAF imports skip the online cascade.
            // Doubles as the play-time file check: if a COMPLETED download's file is gone we
            // flag it missing (badge disappears, 已下载 tab shows 文件缺失) and fall through to
            // the online cascade; if it's there we clear any stale missing flag.
            playbackController.localUrlResolver = { track ->
                // Resolves both File downloads and SAF-exported downloads to a playable Uri.
                val playable = downloadStore.localPlayableUri(track.id)
                when {
                    playable != null -> {
                        downloadStore.markPresent(track.id)
                        playable
                    }
                    else -> {
                        if (downloadStore.isDownloaded(track.id)) downloadStore.markMissing(track.id)
                        localMusicStore.fileUri(track)?.toString()
                    }
                }
            }
        }
    }

    // Hot-search JSON cache for the phone page (/api/hotsearch). Fetched at most once per 5 min;
    // called from NanoHTTPD's worker thread, so blocking here is fine.
    @Volatile private var hotSearchCache: String = "[]"
    @Volatile private var hotSearchCachedAt: Long = 0L

    /** Blocking hot-search JSON: [{"source":"kw","name":"酷我","words":[...]}, ...]. */
    private fun hotSearchJsonBlocking(): String {
        val now = System.currentTimeMillis()
        if (now - hotSearchCachedAt < 5 * 60_000L && hotSearchCache != "[]") return hotSearchCache
        val json = runCatching {
            kotlinx.coroutines.runBlocking {
                val cols = hotSearch.fetchAll()
                buildString {
                    append('[')
                    cols.forEachIndexed { i, col ->
                        if (i > 0) append(',')
                        append("{\"source\":\"").append(col.source.key)
                        append("\",\"name\":\"").append(col.source.displayName)
                        append("\",\"words\":[")
                        col.words.forEachIndexed { j, w ->
                            if (j > 0) append(',')
                            append('"').append(jsonEscape(w)).append('"')
                        }
                        append("]}")
                    }
                    append(']')
                }
            }
        }.getOrDefault("[]")
        if (json != "[]") { hotSearchCache = json; hotSearchCachedAt = now }
        return json
    }

    private fun jsonEscape(s: String): String = buildString {
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
    }

    /** Fetch a remote text resource (used to import a custom-source script from a URL). */
    suspend fun fetchText(url: String): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        okhttp3.Request.Builder().url(url).build().let { req ->
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                resp.body?.string() ?: throw IllegalStateException("空响应")
            }
        }
    }

    /** Bounded HTTPS download for automatic script replacement. Never logs the URL (it may contain a key). */
    private suspend fun fetchScriptUpdate(url: String): String = fetchBoundedScript(url, requireHttps = true)

    /** Bounded download for user-configured script source URLs (supports http/https). */
    private suspend fun fetchScriptSource(url: String): String = fetchBoundedScript(url, requireHttps = false)

    private suspend fun fetchBoundedScript(url: String, requireHttps: Boolean): String =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val request = okhttp3.Request.Builder().url(url).build()
            httpClient.newCall(request).execute().use { response ->
                val schemeOk = !requireHttps || response.request.url.scheme == "https"
                if (!schemeOk || !response.isSuccessful) {
                    throw IllegalStateException("无法下载更新脚本")
                }
                val stream = response.body?.byteStream() ?: throw IllegalStateException("更新脚本为空")
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (out.size() + count > 1024 * 1024) throw IllegalStateException("更新脚本过大")
                    out.write(buffer, 0, count)
                }
                out.toString(Charsets.UTF_8.name())
            }
        }

    /** Check all installed custom audio sources for updates. */
    suspend fun checkAllScriptUpdates(probeAllWithoutUrl: Boolean = true) {
        scriptStore.checkAllUpdates(::fetchScriptSource, probeAllWithoutUrl = probeAllWithoutUrl)
    }

    /** Load persisted data and wire settings → playback. Called once at startup. */
    fun bootstrap() {
        // Bring up the LAN HTTP server (best-effort; QR features just won't work if it fails).
        if (localServer == null) {
            localServer = LocalServer.start(events, hotSearchJson = { hotSearchJsonBlocking() })
        }
        appScope.launch {
            settingsStore.loadAll()
            libraryStore.loadAll()
            settingsStore.settings.onEach { s ->
                playbackController.preferredQuality = s.preferredQuality
                // 硬件直通会把未解码的数据直接交给音频硬件，绕过解码器；强制软解时一并关掉。
                playbackController.setAudioOffloadEnabled(s.audioOffloadEnabled && !s.forceSoftwareDecoding)
                playbackController.forceSoftwareDecoding = s.forceSoftwareDecoding
                sourceManager.fallbackEnabled = s.fallbackEnabled
                downloadStore.configuredRoot = s.customDownloadDir?.let { java.io.File(it) }
                downloadStore.downloadTreeUri = s.customDownloadTreeUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
                downloadCoordinator.setMaxConcurrent(s.maxConcurrentDownloads)
            }.launchIn(appScope)
            sourceManager.onUpdateAlert = { script, log, updateUrl ->
                appScope.launch {
                    scriptStore.updateFromAlert(script, log, updateUrl, ::fetchScriptUpdate)
                }
            }
            scriptStore.loadAll()
            // Every app launch checks all installed audio sources for updates in the background.
            appScope.launch {
                scriptStore.checkAllUpdates(::fetchScriptSource, probeAllWithoutUrl = false)
            }
            searchHistoryStore.load()
            coverCache.loadAll()
            downloadStore.loadAll()
            localFolderStore.loadAll()

            // Restore last session's queue + index + playing state. Run after scripts load so
            // any custom-source needed to resolve URLs is ready.
            val snapshot = playbackSnapshotStore.load()
            playbackController.restoreSnapshot(snapshot)

            // LX Sync Server: match lx-music behavior — silently sync on startup if previously
            // connected, and debounce-sync whenever local favorites or custom playlists change.
            if (lxSyncClient.state.value.connected) {
                appScope.launch {
                    runCatching { lxSyncClient.autoSyncIfConnected(isLocalEdit = false) }
                }
            }
            var lxEditSyncJob: kotlinx.coroutines.Job? = null
            kotlinx.coroutines.flow.combine(
                libraryStore.love.map { it.tracks.map { t -> t.id } },
                libraryStore.userLists.map { lists -> lists.map { p -> p.id to p.tracks.map { t -> t.id } } },
            ) { loveIds, listIds -> loveIds to listIds }
                .distinctUntilChanged()
                .drop(1)
                .onEach {
                    if (lxSyncClient.state.value.connected && !lxSyncClient.isRecentlyAppliedRemote()) {
                        lxEditSyncJob?.cancel()
                        lxEditSyncJob = appScope.launch {
                            kotlinx.coroutines.delay(3_000L)
                            runCatching { lxSyncClient.autoSyncIfConnected(isLocalEdit = true) }
                        }
                    }
                }
                .launchIn(appScope)

            // Auto-save the snapshot whenever queue/index/isPlaying changes. distinctUntilChanged
            // already coalesces the high-frequency position ticks since we only project the three
            // fields that matter here.
            playbackController.state
                .map { Triple(it.queue.map { t -> t.id }, it.index, it.isPlaying) }
                .distinctUntilChanged()
                .onEach { playbackSnapshotStore.save(playbackController.snapshot()) }
                .launchIn(appScope)
        }
    }

    /** Synchronous final save — called right before the process is killed on user-confirmed exit. */
    fun saveSnapshotNow() {
        if (::playbackController.isInitialized) {
            runCatching { playbackSnapshotStore.saveBlocking(playbackController.snapshot()) }
        }
    }
}

/**
 * Prefer IPv4 addresses ahead of IPv6 on dual-stack networks. Many Android TV ROMs / home routers
 * advertise IPv6 addresses whose external route drops packets, causing OkHttp to stall on IPv6
 * until connectTimeout before ever trying IPv4. Pure-IPv6 networks still work via the fallback.
 */
private object Ipv4FirstDns : okhttp3.Dns {
    override fun lookup(hostname: String): List<java.net.InetAddress> {
        val all = okhttp3.Dns.SYSTEM.lookup(hostname)
        if (all.size <= 1) return all
        val v4 = all.filterIsInstance<java.net.Inet4Address>()
        if (v4.isEmpty() || v4.size == all.size) return all
        val others = all.filter { it !is java.net.Inet4Address }
        return v4 + others
    }
}
