package com.walkman.tv.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.tv.material3.Text
import com.walkman.tv.data.model.Track
import com.walkman.tv.data.store.FoliaBackground
import com.walkman.tv.data.store.FoliaRenderQuality
import com.walkman.tv.data.store.FoliaTemplate
import com.walkman.tv.playback.LyricLine
import com.walkman.tv.ui.appContainer
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "FoliaWebViewStage"
private const val FOLIA_ORIGIN_HOST = "appassets.androidplatform.net"
private const val FOLIA_ASSET_PREFIX = "/assets/folia/"
private const val FOLIA_COVER_PROXY_PATH = "/__cover__"
private const val FOLIA_ENTRY_URL = "https://$FOLIA_ORIGIN_HOST${FOLIA_ASSET_PREFIX}tv-stage.html"

/**
 * Plan B WebView GPU stage hosting the genuine `whycfawa/folia-android` visualizer engine
 * (PixiJS v8 + Three.js + GLSL shaders + all 18 official templates & 6 backgrounds).
 *
 * Served offline from `assets/folia/` via Android's reserved `appassets.androidplatform.net`
 * virtual HTTPS origin so ES modules, dynamic chunks, WebGL2 shaders, and fetch() work offline.
 * External album cover URLs are proxied through `/__cover__` with `Access-Control-Allow-Origin: *`
 * so WebGL texture uploads never fail CORS on CDNs like QQ Music (`y.gtimg.cn`).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun FoliaWebViewStage(
    track: Track,
    lyrics: List<LyricLine>,
    lyricOffsetMs: Int,
    template: FoliaTemplate,
    background: FoliaBackground,
    beatReactive: Boolean,
    glowEnabled: Boolean,
    filmGrain: Boolean,
    renderQuality: FoliaRenderQuality,
    showBottomSubtitle: Boolean,
    isDaylight: Boolean,
    bgStatic: Boolean,
    fontStyle: com.walkman.tv.data.store.FoliaFontStyle,
    animIntensity: com.walkman.tv.data.store.FoliaAnimIntensity,
    fontScale: com.walkman.tv.data.store.FoliaFontScale,
    moodLabel: String,
    isPlaying: Boolean,
    accentColor: Color,
    brightColor: Color,
    orbPrimary: Color,
    orbSecondary: Color,
    showDebugInfo: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val controller = appContainer.playbackController
    val httpClient = appContainer.httpClient
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pageReady by remember { mutableStateOf(false) }
    var jsReady by remember { mutableStateOf(false) }
    var lastLyrics by remember { mutableStateOf<Triple<String, List<LyricLine>, Int>?>(null) }
    var stageError by remember { mutableStateOf<String?>(null) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val lyricsKey = remember(track.id, lyrics, lyricOffsetMs) { Triple(track.id, lyrics, lyricOffsetMs) }

    LaunchedEffect(
        pageReady,
        jsReady,
        webViewRef,
        track.id,
        track.name,
        track.singer,
        track.picURL,
        lyricsKey,
        template,
        background,
        beatReactive,
        glowEnabled,
        filmGrain,
        renderQuality,
        showBottomSubtitle,
        isDaylight,
        bgStatic,
        fontStyle,
        animIntensity,
        fontScale,
        moodLabel,
        accentColor,
        brightColor,
        orbPrimary,
        orbSecondary,
    ) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (!pageReady && !jsReady) return@LaunchedEffect
        val includeLyrics = lastLyrics != lyricsKey
        val stateJson = buildStateJson(
            track = track,
            lyrics = lyrics,
            lyricOffsetMs = lyricOffsetMs,
            includeLyrics = includeLyrics,
            template = template,
            background = background,
            beatReactive = beatReactive,
            glowEnabled = glowEnabled,
            filmGrain = filmGrain,
            renderQuality = renderQuality,
            showBottomSubtitle = showBottomSubtitle,
            isDaylight = isDaylight,
            bgStatic = bgStatic,
            fontStyle = fontStyle,
            animIntensity = animIntensity,
            fontScale = fontScale,
            moodLabel = moodLabel,
            accent = accentColor,
            bright = brightColor,
            orb1 = if (orbPrimary.alpha > 0.05f) orbPrimary else Color(0xFF1E3A8A),
            orb2 = if (orbSecondary.alpha > 0.05f) orbSecondary else Color(0xFF312E81),
        )
        if (includeLyrics) lastLyrics = lyricsKey
        val safeJson = stateJson
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        wv.evaluateJavascript(
            "if(window.__foliaState){window.__foliaState($safeJson);}else{window.__foliaPendingState=$safeJson;}",
            null,
        )
        val pos = controller.livePositionMs
        wv.evaluateJavascript(
            "if(window.__foliaTick){window.__foliaTick($pos, $isPlaying, 0, true);}",
            null,
        )
    }

    // Smooth low-IPC clock sync: JS advances playback time monotonically in rAF using
    // performance.now() and gently corrects drift, so we only need 500ms calibration (or
    // 120ms when beatReactive audio level is enabled) instead of hammering WebView every 50ms.
    LaunchedEffect(pageReady, jsReady, isPlaying, beatReactive, track.id, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (!pageReady && !jsReady) return@LaunchedEffect
        var lastSentPos = -1L
        var first = true
        while (true) {
            val pos = controller.livePositionMs
            val level = if (beatReactive && isPlaying) controller.audioLevel.value.coerceIn(0f, 1f) else 0f
            if (first || isPlaying || pos != lastSentPos) {
                val snap = first || !isPlaying
                wv.evaluateJavascript(
                    "if(window.__foliaTick){window.__foliaTick($pos, $isPlaying, $level, $snap);}",
                    null,
                )
                lastSentPos = pos
                first = false
            }
            delay(
                when {
                    !isPlaying -> 300L
                    beatReactive -> 200L
                    else -> 500L
                },
            )
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.apply {
                runCatching {
                    removeJavascriptInterface("FoliaNative")
                    stopLoading()
                    onPause()
                    clearHistory()
                    loadUrl("about:blank")
                    destroy()
                }
            }
            webViewRef = null
        }
    }

    Box(modifier = modifier) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                // Always create WebView with the Activity context (never applicationContext) and
                // never detach/re-attach a paused WebGL WebView — on Android TV GPUs, reusing a
                // detached WebView invalidates the Chromium EGL/WebGL surface (black screen).
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    // IMPORTANT: Do NOT force LAYER_TYPE_HARDWARE here — WebView uses Chromium's
                    // native GPU compositor by default, and forcing an offscreen hardware layer
                    // breaks WebGL canvas compositing (black screen) on many Android TV GPUs.
                    setBackgroundColor(android.graphics.Color.parseColor("#070A12"))
                    isFocusable = false
                    isFocusableInTouchMode = false
                    isClickable = false
                    isLongClickable = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        allowFileAccess = true
                        allowContentAccess = true
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        cacheMode = WebSettings.LOAD_DEFAULT
                        mediaPlaybackRequiresUserGesture = false
                        useWideViewPort = true
                        loadWithOverviewMode = true
                    }
                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onReady() {
                                mainHandler.post { jsReady = true }
                            }
                        },
                        "FoliaNative",
                    )
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                            if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                Log.e(TAG, "JS ERROR: ${msg.message()} (${msg.sourceId()}:${msg.lineNumber()})")
                                mainHandler.post {
                                    if (stageError == null && !msg.message().contains("ReadPixels")) {
                                        stageError = msg.message()
                                    }
                                }
                            }
                            return true
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val uri = request?.url ?: return null
                            if (uri.host != FOLIA_ORIGIN_HOST) return null
                            val path = uri.path ?: "${FOLIA_ASSET_PREFIX}tv-stage.html"
                            if (path == FOLIA_COVER_PROXY_PATH) {
                                return serveProxiedCover(httpClient, uri.getQueryParameter("url"))
                            }
                            return serveFoliaAsset(ctx, path)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            pageReady = true
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?,
                        ) {
                            if (request?.isForMainFrame == true) {
                                val desc = error?.description?.toString() ?: "load error"
                                Log.e(TAG, "WebView main frame error: $desc")
                                mainHandler.post { stageError = desc }
                            }
                        }
                    }
                    webViewRef = this
                    loadUrl(FOLIA_ENTRY_URL)
                }
            },
        )

        if (showDebugInfo) {
            stageError?.let { err ->
                Text(
                    text = "Folia WebView 诊断：$err",
                    color = Color(0xFFFCA5A5),
                    fontSize = 11.sp,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(horizontal = 24.dp, vertical = 14.dp),
                )
            }
        }
    }
}

private fun toProxiedCoverUrl(rawUrl: String?): String {
    val trimmed = rawUrl?.trim().orEmpty()
    if (trimmed.isEmpty()) return ""
    val normalized = when {
        trimmed.startsWith("https://") || trimmed.startsWith("http://") -> trimmed
        trimmed.startsWith("//") -> "https:$trimmed"
        else -> return trimmed
    }
    val encoded = java.net.URLEncoder.encode(normalized, "UTF-8")
    return "https://$FOLIA_ORIGIN_HOST$FOLIA_COVER_PROXY_PATH?url=$encoded"
}

private fun serveProxiedCover(
    httpClient: okhttp3.OkHttpClient,
    rawUrl: String?,
): WebResourceResponse {
    val corsHeaders = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, OPTIONS",
        "Cache-Control" to "public, max-age=86400",
    )
    val target = rawUrl?.trim().orEmpty()
    if (!target.startsWith("https://") && !target.startsWith("http://")) {
        return WebResourceResponse("text/plain", "UTF-8", 400, "Bad Request", corsHeaders, null)
    }
    return try {
        val reqBuilder = okhttp3.Request.Builder()
            .url(target)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
            )
        when {
            target.contains("gtimg.cn") || target.contains("y.qq.com") ->
                reqBuilder.header("Referer", "https://y.qq.com/")
            target.contains("music.126.net") || target.contains("163.com") ->
                reqBuilder.header("Referer", "https://music.163.com/")
        }
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val bytes = resp.body?.bytes()
            if (!resp.isSuccessful || bytes == null || bytes.isEmpty()) {
                return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", corsHeaders, null)
            }
            val contentType = resp.header("Content-Type")
                ?.substringBefore(';')
                ?.trim()
                ?.takeIf { it.startsWith("image/") }
                ?: guessMimeType(target.substringBefore('?')).takeIf { it.startsWith("image/") }
                ?: "image/jpeg"
            WebResourceResponse(
                contentType,
                null,
                200,
                "OK",
                corsHeaders,
                java.io.ByteArrayInputStream(bytes),
            )
        }
    } catch (e: Throwable) {
        Log.w(TAG, "cover proxy failed for $target: ${e.message}")
        WebResourceResponse("text/plain", "UTF-8", 502, "Bad Gateway", corsHeaders, null)
    }
}

private fun serveFoliaAsset(context: Context, rawPath: String): WebResourceResponse {
    val clean = when {
        rawPath.startsWith(FOLIA_ASSET_PREFIX) -> rawPath.removePrefix(FOLIA_ASSET_PREFIX)
        else -> rawPath.trimStart('/')
    }.ifEmpty { "tv-stage.html" }
    val assetPath = "folia/$clean"
    val headers = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Cache-Control" to "public, max-age=31536000, immutable",
    )
    return try {
        val stream = context.assets.open(assetPath)
        val mime = guessMimeType(clean)
        val encoding = if (isTextMime(mime)) "UTF-8" else null
        WebResourceResponse(mime, encoding, 200, "OK", headers, stream)
    } catch (_: Throwable) {
        WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", headers, null)
    }
}

private fun isTextMime(mime: String): Boolean =
    mime.startsWith("text/") ||
        mime == "application/javascript" ||
        mime == "application/json" ||
        mime == "image/svg+xml"

private fun guessMimeType(path: String): String {
    val lower = path.lowercase()
    return when {
        lower.endsWith(".html") -> "text/html"
        lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript"
        lower.endsWith(".css") -> "text/css"
        lower.endsWith(".json") -> "application/json"
        lower.endsWith(".svg") -> "image/svg+xml"
        lower.endsWith(".png") -> "image/png"
        lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
        lower.endsWith(".webp") -> "image/webp"
        lower.endsWith(".woff2") -> "font/woff2"
        lower.endsWith(".woff") -> "font/woff"
        lower.endsWith(".ttf") -> "font/ttf"
        lower.endsWith(".wasm") -> "application/wasm"
        else -> "application/octet-stream"
    }
}

private fun Color.toHexRgb(): String {
    val rgb = toArgb() and 0xFFFFFF
    return String.format("#%06X", rgb)
}

private fun buildStateJson(
    track: Track,
    lyrics: List<LyricLine>,
    lyricOffsetMs: Int,
    includeLyrics: Boolean = true,
    template: FoliaTemplate,
    background: FoliaBackground,
    beatReactive: Boolean,
    glowEnabled: Boolean,
    filmGrain: Boolean,
    renderQuality: FoliaRenderQuality,
    showBottomSubtitle: Boolean,
    isDaylight: Boolean,
    bgStatic: Boolean,
    fontStyle: com.walkman.tv.data.store.FoliaFontStyle,
    animIntensity: com.walkman.tv.data.store.FoliaAnimIntensity,
    fontScale: com.walkman.tv.data.store.FoliaFontScale,
    moodLabel: String,
    accent: Color,
    bright: Color,
    orb1: Color,
    orb2: Color,
): String {
    val root = JSONObject()
    root.put("template", template.id)
    root.put("background", background.id)
    root.put("beatReactive", beatReactive)
    root.put("glowEnabled", glowEnabled)
    root.put("filmGrain", filmGrain)
    root.put("renderScale", renderQuality.scale.toDouble())
    root.put("showBottomSubtitle", showBottomSubtitle)
    root.put("isDaylight", isDaylight)
    root.put("bgStatic", bgStatic)
    root.put("fontStyle", fontStyle.id)
    root.put("animIntensity", animIntensity.id)
    root.put("fontScale", fontScale.scale.toDouble())
    root.put("moodLabel", moodLabel)
    root.put("accent", accent.toHexRgb())
    root.put("bright", bright.toHexRgb())
    root.put("orb1", orb1.toHexRgb())
    root.put("orb2", orb2.toHexRgb())

    val trackObj = JSONObject()
    trackObj.put("id", track.id)
    trackObj.put("name", track.name)
    trackObj.put("singer", track.singer)
    trackObj.put("picURL", toProxiedCoverUrl(track.picURL))
    root.put("track", trackObj)

    if (includeLyrics) {
        val arr = JSONArray()
        for (line in lyrics) {
            if (line.text.isBlank()) continue
            val item = JSONObject()
            // Shift lyric cues on Folia's timeline while keeping its playback and visual clocks intact.
            val time = if (line.time < 0.0) 0.0 else (line.time - lyricOffsetMs / 1000.0).coerceAtLeast(0.0)
            item.put("t", time)
            item.put("text", line.text)
            item.put("trans", line.translation ?: "")
            arr.put(item)
        }
        root.put("lyrics", arr)
    }
    return root.toString()
}
