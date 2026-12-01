package com.walkman.tv.playback

import android.content.Context
import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * App-private audio playback cache stored under `context.cacheDir/audio_cache/`.
 *
 * - Automatically removed by Android when the app is uninstalled.
 * - Caches played tracks in the background so replaying listened songs starts instantaneously
 *   with zero network buffering.
 * - Enforces an LRU size budget ([MAX_CACHE_BYTES]) so TV internal storage never fills up.
 * - Exposed in Settings so the user can inspect cache size and clear it anytime.
 */
class PlaybackCacheStore(
    context: Context,
    private val maxCacheBytes: Long = MAX_CACHE_BYTES,
) {
    data class CachedEntry(
        val file: File,
        val quality: Quality,
    )

    data class CacheStats(
        val trackCount: Int,
        val totalBytes: Long,
    )

    private val cacheRoot = File(context.applicationContext.cacheDir, "audio_cache")
    private val legacyPreloadRoot = File(context.applicationContext.cacheDir, "upgrade_preload")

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
        CacheStats(trackCount = files.size, totalBytes = total)
    }

    suspend fun clearAll(): CacheStats = withContext(Dispatchers.IO) {
        runCatching {
            cacheRoot.listFiles()?.forEach { it.delete() }
            legacyPreloadRoot.listFiles()?.forEach { it.delete() }
        }
        CacheStats(trackCount = 0, totalBytes = 0L)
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
        const val MAX_CACHE_BYTES: Long = 2L * 1024 * 1024 * 1024 // 2 GB
        private const val MIN_VALID_BYTES: Long = 16_384L

        fun formatBytes(bytes: Long): String = when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
            else -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }
}
