package com.walkman.tv.playback

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * App-private audio playback cache stored under `context.cacheDir/audio_cache/` plus a sparse
 * Media3 [SimpleCache] under `context.cacheDir/stream_upgrade_cache/` for incremental range-based
 * prebuffering of upgraded high-resolution streams.
 *
 * - Automatically removed by Android when the app is uninstalled.
 * - Caches played tracks in the background so replaying listened songs starts instantaneously
 *   with zero network buffering.
 * - Enforces an LRU size budget ([MAX_CACHE_BYTES] for full tracks, [MAX_STREAM_CACHE_BYTES] for
 *   range stream buffers) so TV internal storage never fills up.
 * - Exposed in Settings so the user can inspect cache size and clear it anytime.
 */
@OptIn(UnstableApi::class)
class PlaybackCacheStore(
    context: Context,
    private val maxCacheBytes: Long = MAX_CACHE_BYTES,
    private val maxStreamCacheBytes: Long = MAX_STREAM_CACHE_BYTES,
) {
    data class CachedEntry(
        val file: File,
        val quality: Quality,
    )

    data class CacheStats(
        val trackCount: Int,
        val totalBytes: Long,
    )

    private val appContext = context.applicationContext
    private val cacheRoot = File(appContext.cacheDir, "audio_cache")
    private val legacyPreloadRoot = File(appContext.cacheDir, "upgrade_preload")
    private val streamCacheRoot = File(appContext.cacheDir, "stream_upgrade_cache")

    private val streamCacheLock = Any()
    @Volatile private var streamCacheInstance: SimpleCache? = null
    @Volatile private var streamCacheInitAttempted = false

    /**
     * Shared Media3 [SimpleCache] for sparse byte-range caching (file header + from current
     * playback position onwards). Returns null if initialization fails on a restricted filesystem,
     * in which case ExoPlayer falls back to direct HTTP streaming without crashing.
     */
    fun getOrCreateStreamCache(): SimpleCache? {
        streamCacheInstance?.let { return it }
        if (streamCacheInitAttempted) return null
        return synchronized(streamCacheLock) {
            streamCacheInstance?.let { return@synchronized it }
            if (streamCacheInitAttempted) return@synchronized null
            streamCacheInitAttempted = true
            runCatching {
                streamCacheRoot.mkdirs()
                SimpleCache(
                    streamCacheRoot,
                    LeastRecentlyUsedCacheEvictor(maxStreamCacheBytes),
                    StandaloneDatabaseProvider(appContext),
                )
            }.onFailure { e ->
                Log.w(TAG, "SimpleCache init failed, falling back to direct HTTP: ${e.message}")
            }.getOrNull().also {
                streamCacheInstance = it
            }
        }
    }

    fun findCached(track: Track): CachedEntry? {
        val key = keyFor(track)
        val audioFile = File(cacheRoot, "$key.audio")
        if (!audioFile.exists() || audioFile.length() < MIN_VALID_BYTES) return null
        // Touch mtime for LRU tracking.
        runCatching { audioFile.setLastModified(System.currentTimeMillis()) }
        val metaFile = File(cacheRoot, "$key.meta")
        val quality = runCatching {
            if (metaFile.exists()) Quality.fromKey(metaFile.readText().trim()) else null
        }.getOrNull() ?: Quality.K320
        return CachedEntry(audioFile, quality)
    }

    /** Target file path for caching [track]; caller writes atomically then calls [commit]. */
    fun targetFileFor(track: Track): File {
        cacheRoot.mkdirs()
        return File(cacheRoot, "${keyFor(track)}.audio")
    }

    /** Record quality metadata for a completed cache file and enforce the LRU size cap. */
    suspend fun commit(track: Track, quality: Quality) = withContext(Dispatchers.IO) {
        val key = keyFor(track)
        val audioFile = File(cacheRoot, "$key.audio")
        if (!audioFile.exists() || audioFile.length() < MIN_VALID_BYTES) {
            runCatching { audioFile.delete() }
            return@withContext
        }
        runCatching {
            audioFile.setLastModified(System.currentTimeMillis())
            File(cacheRoot, "$key.meta").writeText(quality.key)
        }
        enforceSizeLimitLocked(keepKey = key)
    }

    suspend fun stats(): CacheStats = withContext(Dispatchers.IO) {
        val files = cacheRoot.listFiles { f -> f.isFile && f.name.endsWith(".audio") } ?: emptyArray()
        var total = 0L
        for (f in files) total += f.length()
        val streamBytes = synchronized(streamCacheLock) {
            streamCacheInstance?.let { runCatching { it.cacheSpace }.getOrDefault(0L) }
                ?: directorySizeBytes(streamCacheRoot)
        }
        CacheStats(trackCount = files.size, totalBytes = total + streamBytes)
    }

    suspend fun clearAll(): CacheStats = withContext(Dispatchers.IO) {
        runCatching {
            cacheRoot.listFiles()?.forEach { it.delete() }
            legacyPreloadRoot.listFiles()?.forEach { it.delete() }
        }
        synchronized(streamCacheLock) {
            val active = streamCacheInstance
            if (active != null) {
                runCatching {
                    active.keys.toList().forEach { key ->
                        runCatching { active.removeResource(key) }
                    }
                }
            } else {
                runCatching { streamCacheRoot.deleteRecursively() }
            }
        }
        CacheStats(trackCount = 0, totalBytes = 0L)
    }

    fun release() {
        synchronized(streamCacheLock) {
            runCatching { streamCacheInstance?.release() }
            streamCacheInstance = null
            streamCacheInitAttempted = false
        }
    }

    private fun directorySizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) sum += f.length()
        }
        return sum
    }

    private fun enforceSizeLimitLocked(keepKey: String) {
        val audioFiles = cacheRoot.listFiles { f -> f.isFile && f.name.endsWith(".audio") } ?: return
        var total = audioFiles.sumOf { it.length() }
        if (total <= maxCacheBytes) return
        val sortedOldestFirst = audioFiles.sortedBy { it.lastModified() }
        for (f in sortedOldestFirst) {
            if (total <= maxCacheBytes) break
            val stem = f.name.removeSuffix(".audio")
            if (stem == keepKey) continue
            val len = f.length()
            if (f.delete()) {
                total -= len
                runCatching { File(cacheRoot, "$stem.meta").delete() }
            }
        }
    }

    private fun keyFor(track: Track): String {
        val raw = "${track.id}|${track.source.key}|${track.songmid}"
        val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return bytes.take(12).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "PlaybackCacheStore"
        const val MAX_CACHE_BYTES: Long = 2L * 1024 * 1024 * 1024 // 2 GB
        const val MAX_STREAM_CACHE_BYTES: Long = 256L * 1024 * 1024 // 256 MB sparse range buffer cache
        private const val MIN_VALID_BYTES: Long = 16_384L

        fun formatBytes(bytes: Long): String = when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
            else -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }
}
