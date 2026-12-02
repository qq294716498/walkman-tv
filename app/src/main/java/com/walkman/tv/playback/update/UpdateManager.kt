package com.walkman.tv.playback.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** A GitHub release resolved to the one APK asset that fits this device's ABI. */
data class AppRelease(
    val versionName: String,   // tag without the leading 'v', e.g. "1.3.2"
    val tag: String,           // raw tag, e.g. "v1.3.2"
    val notes: String,         // release body (markdown; shown as plain text)
    val apkUrl: String,        // browser_download_url of the chosen asset
    val apkName: String,
)

/** Drives the whole in-app update flow. Consumed by the settings 检查更新 section. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    data class Downloading(
        val progress: Float,
        val speedBytesPerSec: Long = 0L,
        val mirrorName: String = "",
        val testingMirrors: Boolean = false,
    ) : UpdateState
    data class Downloaded(val file: File, val release: AppRelease) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * In-app updater: checks GitHub Releases for a newer version, downloads the ABI-matched APK to
 * the app cache, and hands it to the system package installer. No auto-install — the system
 * always shows its own confirm dialog, and on Android 8+ the user must have granted "install
 * unknown apps" to us first (we route them to that settings screen when needed).
 */
class UpdateManager(
    private val appContext: Context,
    private val http: OkHttpClient,
) {
    private data class MirrorNode(
        val name: String,
        val prefix: String, // empty for direct GitHub
    ) {
        fun wrap(rawUrl: String): String = if (prefix.isEmpty()) rawUrl else prefix + rawUrl
    }

    private class SlowMirrorException(message: String) : IOException(message)

    /** Current installed version, read from the package — avoids a BuildConfig dependency. */
    val currentVersion: String = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
    }.getOrNull() ?: "?"

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /**
     * Query GitHub for the latest release and compare against the installed version.
     * Races multiple domestic GitHub API mirrors concurrently with the official host so a blocked
     * or stalled api.github.com never delays checking.
     */
    suspend fun check() {
        _state.value = UpdateState.Checking
        val apiUrl = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
        val checkClient = http.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()

        _state.value = withContext(Dispatchers.IO) {
            coroutineScope {
                val results = Channel<Result<Pair<String, AppRelease>>>(Channel.UNLIMITED)
                val activeCalls = CopyOnWriteArrayList<Call>()
                val jobs = API_MIRRORS.map { node ->
                    launch {
                        val url = node.wrap(apiUrl)
                        val req = Request.Builder()
                            .url(url)
                            .header("User-Agent", UA) // GitHub 403s requests without a UA
                            .header("Accept", "application/vnd.github+json")
                            .build()
                        val call = checkClient.newCall(req)
                        activeCalls.add(call)
                        val res = runCatching {
                            val body = call.execute().use { resp ->
                                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                                val contentType = resp.header("Content-Type").orEmpty()
                                if (contentType.contains("text/html", ignoreCase = true)) {
                                    throw IOException("镜像返回 HTML 页面")
                                }
                                resp.body?.string() ?: throw IOException("空响应")
                            }
                            node.name to parseRelease(JSONObject(body))
                        }
                        results.trySend(res)
                    }
                }

                var winner: Pair<String, AppRelease>? = null
                var lastError: String? = null
                repeat(API_MIRRORS.size) {
                    val res = results.receive()
                    res.onSuccess { pair ->
                        if (winner == null) {
                            winner = pair
                            Log.i(TAG, "check won by mirror=${pair.first} tag=${pair.second.tag}")
                        }
                    }.onFailure { err ->
                        lastError = err.message
                        Log.w(TAG, "check candidate failed: ${err.message}")
                    }
                    if (winner != null) {
                        // Cancel remaining slow/blocked mirror probes immediately.
                        activeCalls.forEach { runCatching { it.cancel() } }
                        jobs.forEach { it.cancel() }
                        return@coroutineScope if (isNewer(winner!!.second.versionName, currentVersion)) {
                            UpdateState.Available(winner!!.second)
                        } else {
                            UpdateState.UpToDate
                        }
                    }
                }
                UpdateState.Failed(lastError ?: "检查更新失败")
            }
        }
    }

    /**
     * Stream the chosen APK into the app cache, reporting progress and speed.
     * Concurrently probes domestic GitHub accelerator mirrors + official direct host to pick the
     * fastest valid node first, and automatically fails over if a mirror stalls (< 80 KB/s).
     */
    suspend fun download(release: AppRelease) {
        _state.value = UpdateState.Downloading(0f, testingMirrors = true)
        val dest = File(File(appContext.cacheDir, "update"), "walkman-tv-${release.versionName}.apk")
        _state.value = withContext(Dispatchers.IO) {
            val ranked = rankMirrors(release.apkUrl)
            var lastError: String? = null
            for ((idx, node) in ranked.withIndex()) {
                val url = node.wrap(release.apkUrl)
                val hasFallback = idx < ranked.lastIndex
                _state.value = UpdateState.Downloading(0f, speedBytesPerSec = 0L, mirrorName = node.name)
                val result = runCatching {
                    downloadTo(url, dest, enforceMinSpeed = hasFallback) { progress, speed ->
                        _state.value = UpdateState.Downloading(
                            progress = progress,
                            speedBytesPerSec = speed,
                            mirrorName = node.name,
                        )
                    }
                }
                if (result.isSuccess) return@withContext UpdateState.Downloaded(dest, release)
                lastError = result.exceptionOrNull()?.message
                Log.w(TAG, "download attempt ${idx + 1}/${ranked.size} via ${node.name} ($url) failed: $lastError")
            }
            UpdateState.Failed(lastError ?: "下载失败")
        }
    }

    /**
     * Launch the system installer for [file]. On Android 8+ this needs the "install unknown apps"
     * grant; if we don't have it we send the user to that settings screen and return false so the
     * caller can prompt them to come back and tap install again.
     */
    fun install(context: Context, file: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val pkgUri = Uri.parse("package:${context.packageName}")
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure {
                // Some TV firmwares lack the per-app screen — fall back to the global one.
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "install intent failed", it) }
        return true
    }

    fun reset() { _state.value = UpdateState.Idle }

    // MARK: - internals

    /**
     * Probe all download mirrors in parallel with a small Range request, verify ZIP/APK magic
     * bytes (`PK`), and rank reachable mirrors from lowest to highest latency. Unreachable mirrors
     * are appended at the tail as last-resort fallbacks.
     */
    private suspend fun rankMirrors(apkUrl: String): List<MirrorNode> = coroutineScope {
        val probeClient = http.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(4500, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()

        val probeResults = DOWNLOAD_MIRRORS.map { node ->
            async(Dispatchers.IO) {
                val url = node.wrap(apkUrl)
                val startNs = System.nanoTime()
                val latencyMs = runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", UA)
                        .header("Range", "bytes=0-65535")
                        .build()
                    probeClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                        val contentType = resp.header("Content-Type").orEmpty()
                        if (contentType.contains("text/html", ignoreCase = true)) {
                            throw IOException("HTML response")
                        }
                        val stream = resp.body?.byteStream() ?: throw IOException("empty body")
                        val magic = ByteArray(2)
                        var got = 0
                        while (got < 2) {
                            val n = stream.read(magic, got, 2 - got)
                            if (n < 0) break
                            got += n
                        }
                        if (got < 2 || magic[0] != ZIP_MAGIC_0 || magic[1] != ZIP_MAGIC_1) {
                            throw IOException("invalid APK magic")
                        }
                    }
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                }.getOrNull()
                node to latencyMs
            }
        }.awaitAll()

        val reachable = probeResults
            .filter { it.second != null }
            .sortedBy { it.second!! }
        val unreachable = probeResults
            .filter { it.second == null }
            .map { it.first }

        Log.i(
            TAG,
            "mirror probe ranked=${reachable.joinToString { "${it.first.name}:${it.second}ms" }} " +
                "failed=${unreachable.joinToString { it.name }}",
        )
        reachable.map { it.first } + unreachable
    }

    private fun parseRelease(json: JSONObject): AppRelease {
        val tag = json.optString("tag_name").ifEmpty { throw IOException("无有效发布") }
        val version = tag.trimStart('v', 'V')
        val notes = json.optString("body").trim()
        val assets = json.optJSONArray("assets") ?: JSONArray()
        val apks = (0 until assets.length())
            .mapNotNull { assets.optJSONObject(it) }
            .filter { it.optString("name").endsWith(".apk", ignoreCase = true) }
        if (apks.isEmpty()) throw IOException("该版本没有可用的 APK")
        // Prefer an APK matching the device's ABI (highest-priority ABI first); the asset names
        // are like walkman-tv-1.3.2-arm64-v8a-release.apk. Fall back to the universal build.
        val chosen = Build.SUPPORTED_ABIS.firstNotNullOfOrNull { abi ->
            apks.firstOrNull { it.optString("name").contains("-$abi-") }
        } ?: apks.firstOrNull { it.optString("name").contains("-universal-") }
            ?: apks.first()
        return AppRelease(
            versionName = version,
            tag = tag,
            notes = notes,
            apkUrl = chosen.optString("browser_download_url"),
            apkName = chosen.optString("name"),
        )
    }

    private fun downloadTo(
        url: String,
        dest: File,
        enforceMinSpeed: Boolean,
        onProgress: (progress: Float, speedBytesPerSec: Long) -> Unit,
    ) {
        // Dedicated client: no total call timeout for large APKs, bounded connect/read timeouts
        // so dead mirrors fail quickly instead of hanging for 60s.
        val client = http.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val contentType = resp.header("Content-Type").orEmpty()
            if (contentType.contains("text/html", ignoreCase = true)) {
                throw IOException("镜像返回无效页面")
            }
            val body = resp.body ?: throw IOException("空响应")
            val total = body.contentLength()
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".part")
            tmp.delete()

            var read = 0L
            val magic = ByteArray(2)
            var magicRead = 0
            val downloadStartMs = System.nanoTime() / 1_000_000L
            var sampleStartMs = downloadStartMs
            var sampleBytes = 0L
            var slowSinceMs = -1L
            var lastSpeed = 0L
            var lastReportMs = downloadStartMs
            var lastPct = -1

            try {
                body.byteStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break

                            // Verify ZIP/APK header (`PK`) on the very first bytes to reject error pages.
                            if (magicRead < 2) {
                                val take = minOf(2 - magicRead, n)
                                System.arraycopy(buf, 0, magic, magicRead, take)
                                magicRead += take
                                if (magicRead == 2 && (magic[0] != ZIP_MAGIC_0 || magic[1] != ZIP_MAGIC_1)) {
                                    throw IOException("下载文件非有效 APK")
                                }
                            }

                            output.write(buf, 0, n)
                            read += n
                            sampleBytes += n

                            val nowMs = System.nanoTime() / 1_000_000L
                            val sampleElapsedMs = nowMs - sampleStartMs
                            if (sampleElapsedMs >= 1000L) {
                                lastSpeed = sampleBytes * 1000L / sampleElapsedMs
                                sampleStartMs = nowMs
                                sampleBytes = 0L

                                if (enforceMinSpeed && (nowMs - downloadStartMs) >= SLOW_GRACE_PERIOD_MS) {
                                    if (lastSpeed < MIN_SPEED_BYTES_PER_SEC) {
                                        if (slowSinceMs < 0L) {
                                            slowSinceMs = nowMs
                                        } else if (nowMs - slowSinceMs >= SLOW_FAILOVER_DURATION_MS) {
                                            throw SlowMirrorException("镜像下载过慢 (${formatSpeed(lastSpeed)})，自动切换节点")
                                        }
                                    } else {
                                        slowSinceMs = -1L
                                    }
                                }
                            }

                            val pct = if (total > 0) (read * 100 / total).toInt().coerceIn(0, 99) else -1
                            if ((pct >= 0 && pct != lastPct) || (nowMs - lastReportMs) >= 400L) {
                                if (pct >= 0) lastPct = pct
                                lastReportMs = nowMs
                                val progress = if (total > 0) (read.toFloat() / total.toFloat()).coerceIn(0f, 0.99f) else 0f
                                onProgress(progress, lastSpeed)
                            }
                        }
                    }
                }

                if (magicRead < 2 || magic[0] != ZIP_MAGIC_0 || magic[1] != ZIP_MAGIC_1) {
                    throw IOException("下载文件非有效 APK")
                }
                if (read < MIN_APK_BYTES) {
                    throw IOException("APK 文件异常过小 (${read / 1024} KB)")
                }
                if (total > 0 && read != total) {
                    throw IOException("下载不完整 ($read/$total)")
                }
            } catch (e: Throwable) {
                tmp.delete()
                throw e
            }

            onProgress(1f, lastSpeed)
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val TAG = "UpdateManager"
        private const val OWNER = "qq294716498"
        private const val REPO = "walkman-tv"
        private const val UA = "walkman-tv-updater"

        private const val ZIP_MAGIC_0: Byte = 0x50 // 'P'
        private const val ZIP_MAGIC_1: Byte = 0x4B // 'K'
        private const val MIN_APK_BYTES = 1_000_000L
        private const val MIN_SPEED_BYTES_PER_SEC = 80L * 1024L // 80 KB/s
        private const val SLOW_GRACE_PERIOD_MS = 6_000L
        private const val SLOW_FAILOVER_DURATION_MS = 8_000L

        // Mirrors that support proxying api.github.com JSON, raced concurrently with direct GitHub.
        private val API_MIRRORS = listOf(
            MirrorNode("gh-proxy", "https://gh-proxy.com/"),
            MirrorNode("gh-proxy香港", "https://hk.gh-proxy.com/"),
            MirrorNode("gh-proxy边缘", "https://edgeone.gh-proxy.com/"),
            MirrorNode("ghfast", "https://ghfast.top/"),
            MirrorNode("ghproxy", "https://ghproxy.net/"),
            MirrorNode("GitHub直连", ""),
        )

        // Mirrors that accelerate GitHub Release APK downloads; probed concurrently before download.
        private val DOWNLOAD_MIRRORS = listOf(
            MirrorNode("ghfast", "https://ghfast.top/"),
            MirrorNode("gh-proxy", "https://gh-proxy.com/"),
            MirrorNode("gh-proxy香港", "https://hk.gh-proxy.com/"),
            MirrorNode("gh-proxy边缘", "https://edgeone.gh-proxy.com/"),
            MirrorNode("ghproxy", "https://ghproxy.net/"),
            MirrorNode("gh.llkk", "https://gh.llkk.cc/"),
            MirrorNode("gh.ddlc", "https://gh.ddlc.top/"),
            MirrorNode("gh-proxy.net", "https://gh-proxy.net/"),
            MirrorNode("GitHub直连", ""),
        )

        /** Format download speed for UI display, e.g. "3.4 MB/s" or "420 KB/s". */
        fun formatSpeed(bytesPerSec: Long): String = when {
            bytesPerSec <= 0L -> ""
            bytesPerSec >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
            bytesPerSec >= 1024L -> String.format(Locale.US, "%d KB/s", bytesPerSec / 1024L)
            else -> "${bytesPerSec} B/s"
        }

        /** Dotted numeric compare: "1.3.10" > "1.3.2". Non-numeric parts count as 0. */
        fun isNewer(remote: String, current: String): Boolean {
            val r = remote.split('.', '-').map { it.toIntOrNull() ?: 0 }
            val c = current.split('.', '-').map { it.toIntOrNull() ?: 0 }
            for (i in 0 until maxOf(r.size, c.size)) {
                val rv = r.getOrElse(i) { 0 }
                val cv = c.getOrElse(i) { 0 }
                if (rv != cv) return rv > cv
            }
            return false
        }
    }
}
