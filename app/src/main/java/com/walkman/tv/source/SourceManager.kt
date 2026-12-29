package com.walkman.tv.source

import android.util.Log
import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.ScriptCapabilities
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.data.model.Track
import com.walkman.tv.data.model.UserScript
import com.walkman.tv.source.builtin.BuiltInResolver
import com.walkman.tv.source.js.JsScriptRuntime
import com.walkman.tv.source.js.ScriptHttpClient
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owns loaded user scripts and resolves play URLs, ported from iOS `SourceManager`.
 * Resolve order: user script (with quality cascade) → other-source search → built-in direct.
 */
class SourceManager(
    private val preload: String,
    private val http: ScriptHttpClient,
    private val otherSourceFinder: OtherSourceFinder,
    private val builtIn: BuiltInResolver,
) {
    data class LoadedScript(
        val script: UserScript,
        val runtime: JsScriptRuntime,
        val capabilities: ScriptCapabilities,
    )

    private val loadedLock = Any()
    private val _loaded = MutableStateFlow<List<LoadedScript>>(emptyList())
    val loaded: StateFlow<List<LoadedScript>> = _loaded.asStateFlow()

    @Volatile var fallbackEnabled: Boolean = true

    /** Raised by an installed source script when it announces a newer script. */
    var onUpdateAlert: ((script: UserScript, log: String, updateUrl: String?) -> Unit)? = null

    class SourceException(message: String) : Exception(message)

    suspend fun load(script: UserScript): Result<ScriptCapabilities> {
        val runtime = JsScriptRuntime(script, preload, http) { log, url ->
            onUpdateAlert?.invoke(script, log, url)
        }
        return try {
            val caps = runtime.load()
            val previous = synchronized(loadedLock) {
                val prev = _loaded.value.firstOrNull { it.script.id == script.id }
                val next = _loaded.value.toMutableList()
                val index = next.indexOfFirst { it.script.id == script.id }
                val loaded = LoadedScript(script, runtime, caps)
                if (index >= 0) next[index] = loaded else next.add(loaded)
                _loaded.value = next
                prev
            }
            previous?.runtime?.destroy()
            Result.success(caps)
        } catch (e: Exception) {
            runtime.destroy()
            Log.e(TAG, "load failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun unload(scriptId: String) {
        val removed = synchronized(loadedLock) {
            val prev = _loaded.value.firstOrNull { it.script.id == scriptId }
            _loaded.value = _loaded.value.filter { it.script.id != scriptId }
            prev
        }
        removed?.runtime?.destroy()
    }

    /** Reorder loaded scripts to match [orderedIds] priority order. */
    fun reorder(orderedIds: List<String>) {
        val orderMap = orderedIds.withIndex().associate { it.value to it.index }
        synchronized(loadedLock) {
            _loaded.value = _loaded.value.sortedBy { orderMap[it.script.id] ?: Int.MAX_VALUE }
        }
    }

    /** True if at least one loaded script capable of `musicUrl` is not in [excludeScriptIds]. */
    fun hasAlternativeScript(excludeScriptIds: Set<String>): Boolean =
        _loaded.value.any { ls ->
            ls.script.id !in excludeScriptIds &&
                ls.capabilities.sources.values.any { "musicUrl" in it.actions }
        }

    /**
     * Temporarily evaluate a disabled script in an isolated runtime just long enough for it
     * to emit `updateAlert` on startup, without adding it to the active playback pool.
     */
    suspend fun probeUpdateAlert(script: UserScript, waitMs: Long = 5_000L) {
        val alertReceived = kotlinx.coroutines.CompletableDeferred<Unit>()
        val runtime = JsScriptRuntime(script, preload, http) { log, url ->
            onUpdateAlert?.invoke(script, log, url)
            alertReceived.complete(Unit)
        }
        try {
            runCatching { runtime.load(timeoutMs = 8_000L) }
            kotlinx.coroutines.withTimeoutOrNull(waitMs) { alertReceived.await() }
        } finally {
            runtime.destroy()
        }
    }

    private fun scriptsFor(source: SourceID, action: String): List<LoadedScript> =
        _loaded.value.filter { it.capabilities.sources[source]?.actions?.contains(action) == true }

    private fun scriptFor(source: SourceID, action: String): LoadedScript? =
        scriptsFor(source, action).firstOrNull()

    /**
     * Resolve a play URL with minimal upstream script requests (avoids triggering rate limits on
     * third-party LX source servers):
     * 1. Original platform's user scripts along a compacted quality ladder (in user-configured order).
     * 2. For Qishui (`qs`), try plaintext direct audio before cross-platform script fallback when
     *    no `qs` script succeeded (uses 0 user-source quota).
     * 3. Cross-platform candidates (at most 1 best match per platform, max 4) respecting each
     *    candidate's declared `qualities` so 128k/320k tracks don't waste 5+ high-tier probes.
     * 4. Built-in direct fallback as last resort when [fallbackEnabled] is true.
     */
    suspend fun resolveMusicURL(
        track: Track,
        quality: Quality? = null,
        excludeScriptIds: Set<String> = emptySet(),
        excludeDirectSources: Set<SourceID> = emptySet(),
        excludeUrls: Set<String> = emptySet(),
    ): ResolvedTrack {
        val preferred = quality ?: Quality.MASTER
        val originalScripts = scriptsFor(track.source, "musicUrl")
            .filter { it.script.id !in excludeScriptIds }
        val timedOutScriptSources = HashSet<Pair<String, SourceID>>()

        // 1. Original platform scripts (compacted quality ladder)
        originalScripts.forEachIndexed { scriptIdx, ls ->
            if ((ls.script.id to track.source) in timedOutScriptSources) return@forEachIndexed
            val scriptQs = ls.capabilities.sources[track.source]?.qualities?.toSet() ?: emptySet()
            val probeTiers = compactProbeTiers(preferred, track.qualities.toSet(), scriptQs)
            for (tier in probeTiers) {
                if ((ls.script.id to track.source) in timedOutScriptSources) break
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                runCatching { resolveViaScript(track, tier, ls) }
                    .onSuccess { url ->
                        if (url in excludeUrls) return@onSuccess
                        val switchedScript = scriptIdx > 0 || excludeScriptIds.isNotEmpty()
                        val warn = when {
                            switchedScript && tier != preferred -> "已切换到音源「${ls.script.name}」（${tier.displayName}）"
                            switchedScript -> "已切换到音源「${ls.script.name}」"
                            tier != preferred -> "${preferred.displayName} 不可用，已自动降档至 ${tier.displayName}"
                            else -> null
                        }
                        return ResolvedTrack(url, ResolveOrigin.Script(ls.script.name, ls.script.id), tier, warn)
                    }
                    .onFailure {
                        Log.d(TAG, "script '${ls.script.name}' ${track.source.key}@${tier.key} failed: ${it.message}")
                        if (it is JsScriptRuntime.ScriptTimeoutException) {
                            timedOutScriptSources.add(ls.script.id to track.source)
                        }
                    }
            }
        }

        // 2. For Qishui radio/playlist tracks, try Qishui plaintext audio before burning cross-source
        //    LX script quota (many Qishui tracks play directly without hitting third-party APIs).
        if (fallbackEnabled && track.source == SourceID.QS && track.source !in excludeDirectSources) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            runCatching { builtIn.resolve(track, preferred) }.getOrNull()?.takeUnless { it.url in excludeUrls }?.let { res ->
                val actualQuality = res.quality ?: preferred
                val warn = res.warning ?: if (Quality.rank(actualQuality) > Quality.rank(preferred)) {
                    "${preferred.displayName} 不可用，已先以 ${actualQuality.displayName} 播放，后台查找更高音质…"
                } else {
                    null
                }
                return ResolvedTrack(res.url, ResolveOrigin.DirectFallback, actualQuality, warn)
            }
        }

        // 3. Cross-platform fallback (at most 1 best match per platform, max 4)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val alternatives = runCatching { otherSourceFinder.findMatches(track) }
            .getOrDefault(emptyList())
            .take(4)

        for (alt in alternatives) {
            val altScripts = scriptsFor(alt.source, "musicUrl")
                .filter { it.script.id !in excludeScriptIds }
            for (altLs in altScripts) {
                if ((altLs.script.id to alt.source) in timedOutScriptSources) continue
                val scriptQs = altLs.capabilities.sources[alt.source]?.qualities?.toSet() ?: emptySet()
                val probeTiers = compactProbeTiers(preferred, alt.qualities.toSet(), scriptQs)
                for (tier in probeTiers) {
                    if ((altLs.script.id to alt.source) in timedOutScriptSources) break
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    runCatching { resolveViaScript(alt, tier, altLs) }
                        .onSuccess { url ->
                            if (url in excludeUrls) return@onSuccess
                            val warn = buildString {
                                append("已换到 ${alt.source.displayName} 播放")
                                if (tier != preferred) append("（${tier.displayName}）")
                            }
                            return ResolvedTrack(url, ResolveOrigin.OtherSource(alt.source, altLs.script.id), tier, warn)
                        }
                        .onFailure {
                            Log.d(TAG, "other-source ${alt.source.key} '${altLs.script.name}' @${tier.key} failed: ${it.message}")
                            if (it is JsScriptRuntime.ScriptTimeoutException) {
                                timedOutScriptSources.add(altLs.script.id to alt.source)
                            }
                        }
                }
            }
        }

        // 4. Built-in direct fallback (original non-QS + cross-platform)
        if (fallbackEnabled) {
            if (track.source != SourceID.QS && track.source !in excludeDirectSources) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                runCatching { builtIn.resolve(track, preferred) }.getOrNull()?.takeUnless { it.url in excludeUrls }?.let { res ->
                    val actualQuality = res.quality ?: preferred
                    return ResolvedTrack(res.url, ResolveOrigin.DirectFallback, actualQuality, res.warning)
                }
            }
            for (alt in alternatives) {
                if (alt.source in excludeDirectSources) continue
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                runCatching { builtIn.resolve(alt, preferred) }.getOrNull()?.takeUnless { it.url in excludeUrls }?.let { res ->
                    val actualQuality = res.quality ?: preferred
                    return ResolvedTrack(
                        res.url,
                        ResolveOrigin.OtherSource(alt.source),
                        actualQuality,
                        res.warning ?: "已换到 ${alt.source.displayName} 直连播放",
                    )
                }
            }
        }

        if (originalScripts.isEmpty() && _loaded.value.none { it.capabilities.sources.values.any { c -> "musicUrl" in c.actions } }) {
            throw SourceException("没有脚本提供 ${track.source.displayName} 源，请到设置 → 自定义音源 导入脚本")
        }
        throw SourceException("这首 ${track.source.displayName} 歌曲在各平台均无法获取播放地址")
    }

    /**
     * Build the quality probe list from [preferred] down to 128k, keeping only tiers the script
     * actually declares support for (or the standard ladder when the script leaves qualities empty).
     *
     * Never skip intermediate high-res tiers (ATMOS_PLUS / ATMOS / HIRES / FLAC24) when falling
     * down from MASTER, and never skip lossless/extended tiers solely because catalog metadata
     * omitted them — many platform search/playlist APIs only advertise 128k/320k even when the
     * custom script can resolve Master / Hi-Res / FLAC.
     */
    private fun scriptSupports(q: Quality, scriptQs: Set<Quality>): Boolean =
        q == Quality.K128 || scriptQs.isEmpty() || q in scriptQs

    private fun compactProbeTiers(
        preferred: Quality,
        @Suppress("UNUSED_PARAMETER") trackQs: Set<Quality>,
        scriptQs: Set<Quality>,
    ): List<Quality> {
        val startRank = Quality.rank(preferred)
        val out = ArrayList<Quality>(Quality.orderedHighToLow.size)
        for (q in Quality.orderedHighToLow) {
            if (Quality.rank(q) >= startRank && scriptSupports(q, scriptQs)) {
                out.add(q)
            }
        }
        if (Quality.K128 !in out) out.add(Quality.K128)
        return out
    }

    /** A candidate upgrade whose stream URL has passed playability/header verification. */
    data class VerifiedUpgrade(
        val track: ResolvedTrack,
        val effectiveQuality: Quality = track.quality,
        val spec: com.walkman.tv.playback.AudioSpec? = null,
    )

    internal data class UpgradeScriptEndpoint(
        val id: String,
        val name: String,
        val qualities: Set<Quality>,
        val resolveUrl: suspend (Track, Quality) -> String,
    )

    /**
     * Background quality upgrade lookup: called after playback has already started at a lower
     * [currentQuality] (< [preferred]).
     *
     * Probing order (strictly highest tier → lowest tier strictly above [currentQuality]):
     * 1. **Same platform ([track.source]) first**:
     *    - When Qishui (`qs`) fast-started at `FLAC24` ([startedFastOnQishui] = true), probes all
     *      `qs` scripts from [preferred] (`MASTER` → `ATMOS_PLUS` → `ATMOS` → `HIRES`) down to
     *      strictly above `FLAC24` (or `currentQuality` on secondary scripts) before touching any
     *      other platform. If Qishui itself yields a verified stream strictly better than `FLAC24`,
     *      returns immediately without searching other platforms.
     *    - Otherwise, when below SQ (`< FLAC`) or playing without a script (cache/direct), probes
     *      secondary scripts on [track.source] first.
     * 2. **Other platforms ([OtherSourceFinder])**:
     *    - Only reached when Phase 1 did not already satisfy the upgrade. Walks tiers strictly
     *      highest → lowest across compatible cross-platform matches, short-circuiting as soon as
     *      a verified stream at the current tier is found.
     *
     * Each returned URL is checked via [verifyCandidate] so dead links or fake-downgraded streams
     * are rejected cleanly without stopping the search for lower tiers / other platforms.
     */
    suspend fun findHigherQualityUpgrade(
        track: Track,
        preferred: Quality,
        currentQuality: Quality,
        excludeSource: SourceID? = null,
        currentScriptId: String? = null,
        startedFastOnQishui: Boolean = false,
        excludeUrls: Set<String> = emptySet(),
        verifyCandidate: suspend (ResolvedTrack) -> VerifiedUpgrade? = { VerifiedUpgrade(it, it.quality) },
    ): VerifiedUpgrade? = findHigherQualityUpgradeInternal(
        track = track,
        preferred = preferred,
        currentQuality = currentQuality,
        excludeSource = excludeSource,
        currentScriptId = currentScriptId,
        startedFastOnQishui = startedFastOnQishui,
        excludeUrls = excludeUrls,
        endpointsForSource = { src ->
            scriptsFor(src, "musicUrl").map { ls ->
                UpgradeScriptEndpoint(
                    id = ls.script.id,
                    name = ls.script.name,
                    qualities = ls.capabilities.sources[src]?.qualities?.toSet() ?: emptySet(),
                    resolveUrl = { target, tier -> resolveViaScript(target, tier, ls) },
                )
            }
        },
        findOtherMatches = { target ->
            runCatching { otherSourceFinder.findMatches(target) }.getOrDefault(emptyList())
        },
        verifyCandidate = verifyCandidate,
    )

    internal suspend fun findHigherQualityUpgradeInternal(
        track: Track,
        preferred: Quality,
        currentQuality: Quality,
        excludeSource: SourceID? = null,
        currentScriptId: String? = null,
        startedFastOnQishui: Boolean = false,
        excludeUrls: Set<String> = emptySet(),
        endpointsForSource: (SourceID) -> List<UpgradeScriptEndpoint>,
        findOtherMatches: suspend (Track) -> List<Track>,
        verifyCandidate: suspend (ResolvedTrack) -> VerifiedUpgrade? = { VerifiedUpgrade(it, it.quality) },
    ): VerifiedUpgrade? {
        val currentRank = Quality.rank(currentQuality)
        val preferredRank = Quality.rank(preferred)
        if (currentRank <= preferredRank) return null

        val allHigherTiers = com.walkman.tv.playback.PlaybackUpgradePolicy.higherTiers(preferred, currentQuality)
        if (allHigherTiers.isEmpty()) return null

        val belowSq = isBelowSq(currentQuality)
        val timedOutScriptSources = HashSet<Pair<String, SourceID>>()
        val triedUrls = HashSet<String>(excludeUrls)
        var best: VerifiedUpgrade? = null
        var bestRank = currentRank

        fun logDebug(msg: String) {
            runCatching { Log.d(TAG, msg) }
        }

        suspend fun verifySafely(candidate: ResolvedTrack): VerifiedUpgrade? = try {
            verifyCandidate(candidate)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            logDebug("upgrade verify failed for ${candidate.origin.label}@${candidate.quality.key}: ${e.message}")
            null
        }

        // Phase 1: Original platform scripts, strictly highest tier → lowest tier above currentQuality.
        val originalEndpoints = endpointsForSource(track.source)
        if (originalEndpoints.isNotEmpty()) {
            val allowedByScript = originalEndpoints.associate { ep ->
                val policyTiers = com.walkman.tv.playback.PlaybackUpgradePolicy.samePlatformUpgradeTiers(
                    source = track.source,
                    preferred = preferred,
                    currentQuality = currentQuality,
                    startedFastOnQishui = startedFastOnQishui,
                    currentScriptId = currentScriptId,
                    candidateScriptId = ep.id,
                ).filter { scriptSupports(it, ep.qualities) }
                ep.id to policyTiers.toSet()
            }

            for (tier in allHigherTiers) {
                val tierRank = Quality.rank(tier)
                if (tierRank >= bestRank) break
                for (ep in originalEndpoints) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if ((ep.id to track.source) in timedOutScriptSources) continue
                    if (tier !in allowedByScript[ep.id].orEmpty()) continue

                    val res = runCatching { ep.resolveUrl(track, tier) }
                    res.onSuccess { url ->
                        if (!triedUrls.add(url)) return@onSuccess
                        val candidate = ResolvedTrack(
                            url = url,
                            origin = ResolveOrigin.Script(ep.name, ep.id),
                            quality = tier,
                            warning = null,
                        )
                        val verified = verifySafely(candidate) ?: return@onSuccess
                        val verifiedRank = Quality.rank(verified.effectiveQuality)
                        if (verifiedRank < bestRank) {
                            bestRank = verifiedRank
                            best = verified
                        }
                    }.onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        logDebug("same-platform upgrade ${track.source.key} '${ep.name}' @${tier.key} failed: ${it.message}")
                        if (it is JsScriptRuntime.ScriptTimeoutException) {
                            timedOutScriptSources.add(ep.id to track.source)
                        }
                    }
                    if (bestRank <= tierRank) break
                }
            }

            if (best != null) {
                val qishuiAboveDefault = track.source == SourceID.QS &&
                    startedFastOnQishui &&
                    bestRank < Quality.rank(com.walkman.tv.playback.PlaybackUpgradePolicy.QISHUI_DEFAULT_START_QUALITY)
                if (bestRank <= preferredRank || qishuiAboveDefault) return best
            }
        }

        // Phase 2: Cross-platform search, strictly highest tier → lowest tier above bestRank.
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val alternatives = findOtherMatches(track)
            .filter { cand ->
                cand.source != track.source &&
                    cand.source != excludeSource &&
                    isUpgradeCandidateCompatible(track, cand)
            }
            .take(4)

        if (alternatives.isEmpty()) return best

        val scriptsByAlt = alternatives.associate { alt ->
            val allAltScripts = endpointsForSource(alt.source)
            val ordered = if (belowSq && currentScriptId != null) {
                prioritizeSecondary(allAltScripts, currentScriptId) { it.id }
            } else {
                allAltScripts
            }
            alt.id to ordered
        }

        for (tier in allHigherTiers) {
            val tierRank = Quality.rank(tier)
            if (tierRank >= bestRank) break
            for (alt in alternatives) {
                if (tierRank >= bestRank) break
                val altScripts = scriptsByAlt[alt.id].orEmpty()
                for (ep in altScripts) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if ((ep.id to alt.source) in timedOutScriptSources) continue
                    if (!scriptSupports(tier, ep.qualities)) continue

                    val res = runCatching { ep.resolveUrl(alt, tier) }
                    res.onSuccess { url ->
                        if (!triedUrls.add(url)) return@onSuccess
                        val candidate = ResolvedTrack(
                            url = url,
                            origin = ResolveOrigin.OtherSource(alt.source, ep.id),
                            quality = tier,
                            warning = null,
                        )
                        val verified = verifySafely(candidate) ?: return@onSuccess
                        val verifiedRank = Quality.rank(verified.effectiveQuality)
                        if (verifiedRank < bestRank) {
                            bestRank = verifiedRank
                            best = verified
                        }
                    }.onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        logDebug("upgrade ${alt.source.key} '${ep.name}' @${tier.key} failed: ${it.message}")
                        if (it is JsScriptRuntime.ScriptTimeoutException) {
                            timedOutScriptSources.add(ep.id to alt.source)
                        }
                    }
                    if (bestRank <= tierRank) return best
                }
            }
        }
        return best
    }

    private fun isUpgradeCandidateCompatible(target: Track, candidate: Track): Boolean {
        val tNorm = normalizeTitleForUpgrade(target.name)
        val cNorm = normalizeTitleForUpgrade(candidate.name)
        if (tNorm.isEmpty() || cNorm.isEmpty() || tNorm != cNorm) return false

        val tSingers = normalizeSingersForUpgrade(target.singer)
        val cSingers = normalizeSingersForUpgrade(candidate.singer)
        if (tSingers.isEmpty() || cSingers.isEmpty() || tSingers != cSingers) return false

        val tDur = target.duration ?: 0
        val cDur = candidate.duration ?: 0
        if (tDur > 0 && cDur > 0 && kotlin.math.abs(tDur - cDur) > 8) return false
        return true
    }

    private fun normalizeTitleForUpgrade(raw: String): String {
        val noSuffix = raw.trim().replace(Regex("""\s*([(\[（【][^)\]）】]*[)\]）】]|\s+-\s+.+)$"""), "")
        return noSuffix.replace(Regex("[\\s'.,，&\"、()（）`~\\-<>|/\\[\\]!！?？·•]"), "").lowercase()
    }

    private fun normalizeSingersForUpgrade(raw: String): Set<String> {
        val unknown = setOf("", "未知歌手", "未知", "unknown", "various artists", "群星")
        return raw.split(Regex("[、&;；/,，|]"))
            .map { it.trim() }
            .filter { it.lowercase() !in unknown }
            .map { it.replace(Regex("[\\s'.,，&\"、()（）`~\\-<>|/\\[\\]!！?？·•]"), "").lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private suspend fun resolveViaScript(track: Track, quality: Quality, ls: LoadedScript): String {
        val rawKey = ls.runtime.rawSourceKey(track.source)
        val info = JSONObject()
            .put("type", quality.key)
            .put("musicInfo", makeOldMusicInfo(track, rawKey))
        val result = ls.runtime.requestAction(track.source, "musicUrl", info)
        val obj = result as? JSONObject
        val url = obj?.optJSONObject("data")?.optString("url")?.ifEmpty { null }
            ?: obj?.optString("url")?.ifEmpty { null }
        return url ?: throw SourceException("脚本返回了无效结果")
    }

    /** Ask a user script for lyric data — raw `{lyric, tlyric, rlyric, lxlyric}` (iOS `requestLyric`). */
    suspend fun requestLyric(track: Track): JSONObject? {
        val ls = scriptFor(track.source, "lyric") ?: throw SourceException("没有脚本提供 ${track.source.displayName} 歌词")
        val rawKey = ls.runtime.rawSourceKey(track.source)
        val info = JSONObject().put("type", "").put("musicInfo", makeOldMusicInfo(track, rawKey))
        return ls.runtime.requestAction(track.source, "lyric", info) as? JSONObject
    }

    fun availableQualities(source: SourceID): List<Quality> {
        val set = mutableSetOf<Quality>()
        _loaded.value.forEach { it.capabilities.sources[source]?.qualities?.forEach(set::add) }
        return Quality.entries.filter { set.contains(it) }
    }

    fun supportedSources(): List<SourceID> {
        val set = mutableSetOf<SourceID>()
        _loaded.value.forEach { ls ->
            ls.capabilities.sources.forEach { (src, cap) -> if (cap.actions.contains("musicUrl")) set.add(src) }
        }
        return SourceID.entries.filter { set.contains(it) }
    }

    /** Build the v4 "old format" musicInfo a script expects (iOS `makeOldMusicInfo`). */
    fun makeOldMusicInfo(track: Track, sourceKeyOverride: String? = null): JSONObject {
        val types = JSONArray()
        val typesObj = JSONObject()
        Quality.orderedHighToLow.filter { track.qualities.contains(it) }.forEach { q ->
            types.put(JSONObject().put("type", q.key).put("size", ""))
            typesObj.put(q.key, JSONObject().put("size", ""))
        }
        val info = JSONObject()
            .put("name", track.name)
            .put("singer", track.singer)
            .put("source", sourceKeyOverride ?: track.source.key)
            .put("songmid", track.songmid)
            .put("interval", track.intervalText)
            .put("albumName", track.albumName ?: "")
            .put("img", track.picURL ?: "")
            .put("typeUrl", JSONObject())
            .put("albumId", track.albumId ?: "")
            .put("types", types)
            .put("_types", typesObj)
        track.extras.forEach { (k, v) -> info.put(k, v) }
        return info
    }

    companion object {
        private const val TAG = "SourceManager"

        /** True when [quality] is below SQ (`FLAC`), i.e. 320k (HQ) or 128k (STD). */
        fun isBelowSq(quality: Quality): Boolean = Quality.rank(quality) > Quality.rank(Quality.FLAC)

        /** Move scripts other than [currentScriptId] ahead while preserving relative priority order. */
        fun <T> prioritizeSecondary(items: List<T>, currentScriptId: String?, idOf: (T) -> String): List<T> {
            if (currentScriptId == null || items.size <= 1) return items
            return items.filter { idOf(it) != currentScriptId } + items.filter { idOf(it) == currentScriptId }
        }

        /**
         * Pick the starting playback tier for a track.
         *
         * Always prioritizes [preferred]: walks [Quality.orderedHighToLow] starting at [preferred]
         * and returns the first tier declared by [scriptQs] (or [preferred] itself if [scriptQs] is
         * empty), never prematurely dropping tiers just because catalog/playlist metadata omitted
         * [trackQs]. Missing or failed tiers then step down automatically via [qualityCascade].
         */
        @Suppress("UNUSED_PARAMETER")
        fun pickPlayQuality(preferred: Quality, trackQs: Set<Quality>, scriptQs: Set<Quality>): Quality {
            if (scriptQs.isEmpty()) return preferred
            val full = Quality.orderedHighToLow
            val startIdx = full.indexOf(preferred).coerceAtLeast(0)
            for (i in startIdx until full.size) {
                val q = full[i]
                if (q == Quality.K128 || scriptQs.contains(q)) return q
            }
            return Quality.K128
        }

        /**
         * Build the descending cascade from [first] down to [Quality.K128].
         * Every tier declared by [scriptQs] (or all tiers when [scriptQs] is empty) is tried in
         * descending order; [Quality.K128] is always included as the universal floor.
         */
        @Suppress("UNUSED_PARAMETER")
        fun qualityCascade(first: Quality, trackQs: Set<Quality>, scriptQs: Set<Quality>): List<Quality> {
            val full = Quality.orderedHighToLow
            val startIdx = full.indexOf(first).coerceAtLeast(0)
            val out = mutableListOf<Quality>()
            for (i in startIdx until full.size) {
                val q = full[i]
                val eligible = q == Quality.K128 || scriptQs.isEmpty() || scriptQs.contains(q)
                if (eligible) out.add(q)
            }
            return out.ifEmpty { listOf(first) }
        }
    }
}
