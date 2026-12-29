package com.walkman.tv.playback

import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.SourceID

/**
 * Pure decision logic for Qishui fast-start playback, background quality upgrade ordering,
 * and position-aware incremental pre-buffering before seamless stream handoff.
 *
 * Kept free of Android/ExoPlayer dependencies so every rule is covered by JVM unit tests.
 */
internal object PlaybackUpgradePolicy {
    /** Default initial quality for Qishui (`qs`) tracks: FLAC 24-Bit lossless (`flac24bit`). */
    val QISHUI_DEFAULT_START_QUALITY: Quality = Quality.FLAC24

    /** How far ahead of the live playback position to start preloading the upgraded stream. */
    const val PRELOAD_LEAD_MS: Long = 3_000L

    /** Minimum audio buffered ahead of the switch point before swapping to the upgraded stream. */
    const val TARGET_PRELOAD_BUFFER_MS: Long = 8_000L

    /** Skip upgrading when fewer than this many milliseconds remain in the current track. */
    const val MIN_REMAINING_FOR_UPGRADE_MS: Long = 12_000L

    /** Minimum buffered cushion required ahead of live playback when switching via SimpleCache. */
    const val MIN_SWITCH_AHEAD_MS: Long = 4_000L

    /** Maximum drift past [preloadStartMs] where reusing the in-memory PreloadMediaPeriod is still seamless. */
    const val EXACT_HANDOFF_TOLERANCE_MS: Long = 350L

    /** Maximum wait behind [preloadStartMs] before treating it as a user backward seek and re-preloading. */
    const val MAX_WAIT_FOR_START_MS: Long = PRELOAD_LEAD_MS + 2_000L

    /** Abort preloading a single upgrade candidate if it cannot reach readiness within this window. */
    const val PRELOAD_TIMEOUT_MS: Long = 20_000L

    sealed interface HandoffDecision {
        /** Playback hasn't reached [preloadStartMs] yet — wait [waitMs] before handing off. */
        data class WaitForStart(val waitMs: Long) : HandoffDecision

        /** Live playback is right at [preloadStartMs] — hand the PreloadMediaSource directly to ExoPlayer. */
        data class DirectPreloadPeriod(val positionMs: Long) : HandoffDecision

        /** Live playback moved past [preloadStartMs] but is well inside the cached buffer — switch via SimpleCache. */
        data class CachedMediaItem(val positionMs: Long) : HandoffDecision

        /** User seeked outside the preloaded window — release and re-preload at the current position. */
        data object RepreloadAtCurrent : HandoffDecision
    }

    /**
     * Pick the initial quality tier to resolve when starting playback.
     *
     * For Qishui (`qs`), normal playback defaults to [QISHUI_DEFAULT_START_QUALITY] (`flac24bit`)
     * when the user's preferred tier is higher, avoiding 4 sequential failed/slow probes on
     * `master` → `atmos_plus` → `atmos` → `hires` before sound starts. Higher tiers are then
     * probed silently in the background.
     *
     * Explicit manual quality picks (`isManualQualitySwitch = true`) and lower preferred tiers
     * (`FLAC`, `320k`, `128k`) are always honoured directly.
     */
    fun initialPlayQuality(
        source: SourceID,
        preferred: Quality,
        isManualQualitySwitch: Boolean = false,
    ): Quality {
        if (source == SourceID.QS && !isManualQualitySwitch &&
            Quality.rank(preferred) < Quality.rank(QISHUI_DEFAULT_START_QUALITY)
        ) {
            return QISHUI_DEFAULT_START_QUALITY
        }
        return preferred
    }

    /**
     * Quality tiers (strictly highest → lowest) to probe on a given original-platform script
     * during background quality upgrade.
     *
     * - When Qishui fast-started at `FLAC24` (`startedFastOnQishui = true`), tiers above `FLAC24`
     *   (`MASTER`, `ATMOS_PLUS`, `ATMOS`, `HIRES`) were skipped on every Qishui script and must
     *   be tried from highest down before touching any other platform.
     * - If Qishui actually fell below `FLAC24` during initial resolve (e.g. `FLAC` or `320k`),
     *   `currentScriptId` already failed `FLAC24..currentQuality` so it only probes the skipped
     *   high tiers above `FLAC24`, while secondary scripts (or when `currentScriptId == null`)
     *   probe every tier strictly above `currentQuality`.
     * - For non-Qishui tracks, `currentScriptId` already walked `preferred..currentQuality`, so
     *   only secondary scripts (when below SQ, or when playing from cache/direct with no script)
     *   are probed on the original platform.
     */
    fun samePlatformUpgradeTiers(
        source: SourceID,
        preferred: Quality,
        currentQuality: Quality,
        startedFastOnQishui: Boolean,
        currentScriptId: String?,
        candidateScriptId: String,
    ): List<Quality> {
        val preferredRank = Quality.rank(preferred)
        val currentRank = Quality.rank(currentQuality)
        if (currentRank <= preferredRank) return emptyList()

        val allStrictlyHigher = Quality.orderedHighToLow.filter {
            val r = Quality.rank(it)
            r in preferredRank until currentRank
        }
        if (allStrictlyHigher.isEmpty()) return emptyList()

        val isSameScript = currentScriptId != null && candidateScriptId == currentScriptId

        if (source == SourceID.QS && startedFastOnQishui) {
            val fastStartRank = Quality.rank(QISHUI_DEFAULT_START_QUALITY)
            return if (isSameScript) {
                // This script already probed [FLAC24..currentQuality] during fast-start;
                // only try the skipped tiers strictly above FLAC24 (down to, not repeating, FLAC24).
                allStrictlyHigher.filter { Quality.rank(it) < fastStartRank }
            } else {
                // Secondary script or direct/cached playback: try every tier strictly above currentQuality.
                allStrictlyHigher
            }
        }

        if (isSameScript) return emptyList()

        // Non-QS (or non-fast-start QS): probe original-platform scripts when either no script was
        // tried yet (cache / direct fallback) or current quality is below SQ (< FLAC).
        val belowSq = currentRank > Quality.rank(Quality.FLAC)
        return if (currentScriptId == null || belowSq) allStrictlyHigher else emptyList()
    }

    /**
     * All quality tiers strictly better than [currentQuality] down from [preferred], ordered
     * highest → lowest.
     */
    fun higherTiers(preferred: Quality, currentQuality: Quality): List<Quality> {
        val preferredRank = Quality.rank(preferred)
        val currentRank = Quality.rank(currentQuality)
        if (currentRank <= preferredRank) return emptyList()
        return Quality.orderedHighToLow.filter {
            val r = Quality.rank(it)
            r in preferredRank until currentRank
        }
    }

    /**
     * Compute the start position (ms) for range-based background preloading.
     *
     * Starts from the current playback position (+ a short lead while actively playing) so
     * ExoPlayer issues an HTTP Range request directly at that offset instead of wasting time
     * and bandwidth downloading the already-played intro from byte 0.
     *
     * Returns `null` when the track is too close to ending to justify switching streams.
     */
    fun computePreloadStartMs(
        currentPositionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
    ): Long? {
        val pos = currentPositionMs.coerceAtLeast(0L)
        if (durationMs > 0L && durationMs - pos < MIN_REMAINING_FOR_UPGRADE_MS) {
            return null
        }
        if (!isPlaying) return pos
        val desired = pos + PRELOAD_LEAD_MS
        return if (durationMs > 0L) {
            val maxStart = (durationMs - TARGET_PRELOAD_BUFFER_MS).coerceAtLeast(pos)
            desired.coerceAtMost(maxStart)
        } else {
            desired
        }
    }

    /**
     * Whether enough audio has been pre-buffered ahead of the switch point to perform a smooth,
     * stall-free swap without waiting for 100% of the file to download.
     */
    fun isPreloadReadyForSwitch(
        preloadStartMs: Long,
        bufferedDurationMs: Long,
        livePositionMs: Long,
        loadedToEnd: Boolean,
    ): Boolean {
        if (loadedToEnd) return true
        val bufferedEndMs = preloadStartMs + bufferedDurationMs.coerceAtLeast(0L)
        val effectiveStartMs = maxOf(preloadStartMs, livePositionMs.coerceAtLeast(0L))
        return bufferedEndMs - effectiveStartMs >= TARGET_PRELOAD_BUFFER_MS
    }

    /**
     * Decide how to hand off the preloaded upgrade stream to the active ExoPlayer once preloading
     * completes.
     */
    fun decideHandoffMode(
        preloadStartMs: Long,
        bufferedEndMs: Long,
        loadedToEnd: Boolean,
        livePositionMs: Long,
        isPlaying: Boolean,
    ): HandoffDecision {
        val pos = livePositionMs.coerceAtLeast(0L)
        if (pos < preloadStartMs) {
            val delta = preloadStartMs - pos
            return if (isPlaying && delta <= MAX_WAIT_FOR_START_MS) {
                HandoffDecision.WaitForStart(delta)
            } else {
                HandoffDecision.RepreloadAtCurrent
            }
        }
        if (pos <= preloadStartMs + EXACT_HANDOFF_TOLERANCE_MS) {
            return HandoffDecision.DirectPreloadPeriod(preloadStartMs)
        }
        val remainingBuffered = bufferedEndMs - pos
        return if (loadedToEnd || remainingBuffered >= MIN_SWITCH_AHEAD_MS) {
            HandoffDecision.CachedMediaItem(pos)
        } else {
            HandoffDecision.RepreloadAtCurrent
        }
    }
}
