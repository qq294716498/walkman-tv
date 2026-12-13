package com.walkman.tv.playback

import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.source.ResolveOrigin
import com.walkman.tv.source.ResolvedTrack

/** One instance per user selection. Resolving a URL does not prove that it plays. */
internal class PlaybackRecovery {
    private val failedScripts = mutableSetOf<String>()
    private val failedDirect = mutableSetOf<SourceID>()
    private val failedUrls = mutableSetOf<String>()
    private var attempts = 0
    private var networkRetries = 0
    private var ceiling = Quality.MASTER

    val excludedDirectSources get() = failedDirect.toSet()
    val rejectedUrls get() = failedUrls.toSet()
    val recovering get() = attempts > 0

    data class Attempt(
        val quality: Quality,
        val excludedScripts: Set<String> = emptySet(),
        val delayMs: Long = 0,
    )

    fun afterFailure(
        source: SourceID,
        stream: ResolvedTrack,
        transient: Boolean,
        hasBackup: (Set<String>) -> Boolean,
    ): Attempt? {
        if (attempts >= MAX_RECOVERIES) return null
        attempts++
        val origin = stream.origin
        if (Quality.rank(stream.quality) > Quality.rank(ceiling)) ceiling = stream.quality
        if (origin == ResolveOrigin.LocalFile) {
            if (source == SourceID.LOCAL) return null
            return Attempt(ceiling)
        }
        // Multiple scripts and quality labels may point to the same unplayable stream.
        if (!transient || networkRetries >= 3) failedUrls.add(stream.url)
        val script = origin.scriptIdOrNull
        if (script == null) {
            val platform = (origin as? ResolveOrigin.OtherSource)?.source ?: source
            if (!failedDirect.add(platform)) return null
            return Attempt(ceiling, failedScripts.toSet())
        }
        if (failedScripts.add(script) && hasBackup(failedScripts)) {
            return Attempt(ceiling, failedScripts.toSet())
        }
        if (transient && networkRetries < 3) {
            val delayMs = 500L shl networkRetries
            networkRetries++
            return Attempt(ceiling, failedScripts - script, delayMs)
        }
        // Even the last script at 128k may have a working built-in alternative.
        return lowerTier() ?: Attempt(ceiling, failedScripts.toSet())
    }

    fun lowerTier(): Attempt? {
        ceiling = Quality.orderedHighToLow.getOrNull(Quality.rank(ceiling) + 1) ?: return null
        failedScripts.clear()
        return Attempt(ceiling)
    }

    private companion object {
        const val MAX_RECOVERIES = 8
    }
}
