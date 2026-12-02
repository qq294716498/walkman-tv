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
            val previous = _loaded.value.firstOrNull { it.script.id == script.id }
            val next = _loaded.value.toMutableList()
            val index = next.indexOfFirst { it.script.id == script.id }
            val loaded = LoadedScript(script, runtime, caps)
            if (index >= 0) next[index] = loaded else next.add(loaded)
            _loaded.value = next
            previous?.runtime?.destroy()
            Result.success(caps)
        } catch (e: Exception) {
            runtime.destroy()
            Log.e(TAG, "load failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun unload(scriptId: String) {
        _loaded.value.firstOrNull { it.script.id == scriptId }?.runtime?.destroy()
        _loaded.value = _loaded.value.filter { it.script.id != scriptId }
    }

    private fun scriptsFor(source: SourceID, action: String): List<LoadedScript> =
        _loaded.value.filter { it.capabilities.sources[source]?.actions?.contains(action) == true }

    private fun scriptFor(source: SourceID, action: String): LoadedScript? =
        scriptsFor(source, action).firstOrNull()

    /**
     * Resolve a play URL with minimal upstream script requests (avoids triggering rate limits on
     * third-party LX source servers):
     * 1. Original platform's user scripts along a compacted quality ladder.
     * 2. For Qishui (`qs`), try plaintext direct audio before cross-platform script fallback when
     *    no `qs` script succeeded (uses 0 user-source quota).
     * 3. Cross-platform candidates (at most 1 best match per platform, max 4) respecting each
     *    candidate's declared `qualities` so 128k/320k tracks don't waste 5+ high-tier probes.
     * 4. Built-in direct fallback as last resort when [fallbackEnabled] is true.
     */
    suspend fun resolveMusicURL(track: Track, quality: Quality? = null): ResolvedTrack {
        val preferred = quality ?: Quality.MASTER
        val originalScripts = scriptsFor(track.source, "musicUrl")
        val timedOutScriptSources = HashSet<Pair<String, SourceID>>()

        // 1. Original platform scripts (compacted quality ladder)
        originalScripts.forEachIndexed { scriptIdx, ls ->
            if ((ls.script.id to track.source) in timedOutScriptSources) return@forEachIndexed
            val scriptQs = ls.capabilities.sources[track.source]?.qualities?.toSet() ?: emptySet()
            val probeTiers = compactProbeTiers(preferred, track.qualities.toSet(), scriptQs)
            for (tier in probeTiers) {
                if ((ls.script.id to track.source) in timedOutScriptSources) break
                runCatching { resolveViaScript(track, tier, ls) }
                    .onSuccess { url ->
                        val warn = when {
                            scriptIdx > 0 -> "已切换到音源「${ls.script.name}」"
                            tier != preferred -> "${preferred.displayName} 不可用，已自动降档至 ${tier.displayName}"
                            else -> null
                        }
                        return ResolvedTrack(url, ResolveOrigin.Script(ls.script.name), tier, warn)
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
        if (fallbackEnabled && track.source == SourceID.QS) {
            runCatching { builtIn.resolve(track, preferred) }.getOrNull()?.let { res ->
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
        val alternatives = runCatching { otherSourceFinder.findMatches(track) }
            .getOrDefault(emptyList())
            .take(4)

        for (alt in alternatives) {
            val altScripts = scriptsFor(alt.source, "musicUrl")
            for (altLs in altScripts) {
                if ((altLs.script.id to alt.source) in timedOutScriptSources) continue
                val scriptQs = altLs.capabilities.sources[alt.source]?.qualities?.toSet() ?: emptySet()
                val probeTiers = compactProbeTiers(preferred, alt.qualities.toSet(), scriptQs)
                for (tier in probeTiers) {
                    if ((altLs.script.id to alt.source) in timedOutScriptSources) break
                    runCatching { resolveViaScript(alt, tier, altLs) }
                        .onSuccess { url ->
                            val warn = buildString {
                                append("已换到 ${alt.source.displayName} 播放")
                                if (tier != preferred) append("（${tier.displayName}）")
                            }
                            return ResolvedTrack(url, ResolveOrigin.OtherSource(alt.source), tier, warn)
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
            if (track.source != SourceID.QS) {
                runCatching { builtIn.resolve(track, preferred) }.getOrNull()?.let { res ->
                    val actualQuality = res.quality ?: preferred
                    return ResolvedTrack(res.url, ResolveOrigin.DirectFallback, actualQuality, res.warning)
                }
            }
            for (alt in alternatives) {
                runCatching { builtIn.resolve(alt, preferred) }.getOrNull()?.let { res ->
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
     * Build a compact quality probe list (at most 4 tiers) to avoid hammering rate-limited
     * LX source servers with 8 sequential probes per candidate.
     *
     * - If [trackQs] is known and has no lossless tier, skip extended/lossless probes entirely.
     * - When [preferred] is an extended tier (MASTER/ATMOS_PLUS/ATMOS/HIRES), try [preferred]
     *   once and then jump straight to FLAC → 320k → 128k instead of probing every extended tier.
     */
    private fun compactProbeTiers(
        preferred: Quality,
        trackQs: Set<Quality>,
        scriptQs: Set<Quality>,
    ): List<Quality> {
        fun scriptSupports(q: Quality): Boolean =
            q == Quality.K128 || scriptQs.isEmpty() || q in scriptQs

        val hasLosslessMeta = trackQs.isEmpty() ||
            Quality.FLAC in trackQs ||
            Quality.FLAC24 in trackQs ||
            trackQs.any { it.isExtendedTier }

        val out = ArrayList<Quality>(4)
        fun addIfEligible(q: Quality) {
            if (q !in out && scriptSupports(q)) out.add(q)
        }

        if (preferred.isExtendedTier) {
            if (hasLosslessMeta) addIfEligible(preferred)
        } else if (preferred == Quality.FLAC24) {
            if (hasLosslessMeta) addIfEligible(Quality.FLAC24)
        }

        val startRank = Quality.rank(preferred)
        if (startRank <= Quality.rank(Quality.FLAC) && hasLosslessMeta) {
            addIfEligible(Quality.FLAC)
        }
        if (startRank <= Quality.rank(Quality.K320) && (trackQs.isEmpty() || Quality.K320 in trackQs || hasLosslessMeta)) {
            addIfEligible(Quality.K320)
        }
        addIfEligible(Quality.K128)
        return out
    }

    /**
     * Background quality upgrade lookup: called after playback has already started at a downgraded
     * [currentQuality] (< [preferred]). Searches other platforms for a track with the **same title**
     * (and compatible duration so seeking to the current position stays aligned) and resolves the
     * **highest playable** quality tier strictly above [currentQuality] (short-circuiting only once
     * [preferred] itself is reached).
     */
    suspend fun findHigherQualityUpgrade(
        track: Track,
        preferred: Quality,
        currentQuality: Quality,
        excludeSource: SourceID? = null,
    ): ResolvedTrack? {
        val currentRank = Quality.rank(currentQuality)
        val preferredRank = Quality.rank(preferred)
        if (currentRank <= preferredRank) return null

        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val alternatives = runCatching { otherSourceFinder.findMatches(track) }
            .getOrDefault(emptyList())
            .filter { cand ->
                cand.source != track.source &&
                    cand.source != excludeSource &&
                    isUpgradeCandidateCompatible(track, cand)
            }
            .take(4)

        if (alternatives.isEmpty()) return null

        val timedOutScriptSources = HashSet<Pair<String, SourceID>>()
        var best: ResolvedTrack? = null
        var bestRank = currentRank

        for (alt in alternatives) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val altScripts = scriptsFor(alt.source, "musicUrl")
            for (altLs in altScripts) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if ((altLs.script.id to alt.source) in timedOutScriptSources) continue
                val scriptQs = altLs.capabilities.sources[alt.source]?.qualities?.toSet() ?: emptySet()
                // Only probe tiers strictly better than the best candidate we already found.
                val higherTiers = compactProbeTiers(preferred, alt.qualities.toSet(), scriptQs)
                    .filter { Quality.rank(it) < bestRank }
                for (tier in higherTiers) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if ((altLs.script.id to alt.source) in timedOutScriptSources) break
                    val res = runCatching { resolveViaScript(alt, tier, altLs) }
                    res.onSuccess { url ->
                        val tierRank = Quality.rank(tier)
                        if (tierRank < bestRank) {
                            bestRank = tierRank
                            best = ResolvedTrack(
                                url = url,
                                origin = ResolveOrigin.OtherSource(alt.source),
                                quality = tier,
                                warning = null,
                            )
                            // Already reached the user's top preferred tier — no need to probe further.
                            if (bestRank <= preferredRank) return best
                        }
                    }.onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        Log.d(TAG, "upgrade ${alt.source.key} '${altLs.script.name}' @${tier.key} failed: ${it.message}")
                        if (it is JsScriptRuntime.ScriptTimeoutException) {
                            timedOutScriptSources.add(altLs.script.id to alt.source)
                        }
                    }
                    // This script already returned its highest available tier for this alt.
                    if (res.isSuccess) break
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
