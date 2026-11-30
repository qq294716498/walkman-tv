package com.walkman.tv.source

import com.walkman.tv.data.model.SourceID
import com.walkman.tv.data.model.Track
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs

/**
 * lx-music "换源播放" (cross-source fallback), ported from iOS `OtherSourceFinder`.
 * Searches the same name+singer on every other platform and ranks candidates like `findMusic`.
 */
class OtherSourceFinder(private val searcher: MusicSearcher) {

    suspend fun findMatches(track: Track, maxIntervalDiff: Int = 5): List<Track> {
        val cleanName = track.name.trim()
        val baseName = stripTitleSuffix(cleanName).ifBlank { cleanName }
        val usableSinger = track.singer.trim().takeUnless { isUnknownSinger(it) }.orEmpty()
        val primarySinger = splitSingers(usableSinger).firstOrNull().orEmpty()
        val primaryQuery = listOf(cleanName, primarySinger).filter { it.isNotBlank() }.joinToString(" ")

        val firstGroups = searchAllOtherSources(track.source, primaryQuery)
        val firstRanked = rank(firstGroups, track, maxIntervalDiff)
        if (firstRanked.isNotEmpty()) return firstRanked

        // Fallback search with clean title only (strips "(Live)"/"(完整版)" and avoids multi-artist
        // or unknown-artist strings that often return 0 results on QQ/NetEase/Kuwo/Kugou).
        val titleQuery = baseName.ifBlank { cleanName }
        if (titleQuery.isBlank() || titleQuery == primaryQuery) return firstRanked

        val secondGroups = searchAllOtherSources(track.source, titleQuery)
        val mergedGroups = HashMap<SourceID, List<Track>>()
        for (src in SourceID.onlineSources) {
            if (src == track.source) continue
            val combined = (firstGroups[src].orEmpty() + secondGroups[src].orEmpty()).distinctBy { it.id }
            if (combined.isNotEmpty()) mergedGroups[src] = combined
        }
        return rank(mergedGroups, track, maxIntervalDiff)
    }

    private suspend fun searchAllOtherSources(exclude: SourceID, query: String): Map<SourceID, List<Track>> {
        if (query.isBlank()) return emptyMap()
        return coroutineScope {
            SourceID.onlineSources
                .filter { it != exclude }
                .map { src ->
                    async {
                        src to (runCatching { searcher.search(src, query, 1) }.getOrDefault(emptyList()))
                    }
                }
                .awaitAll()
                .toMap()
        }
    }

    private data class Annotated(
        val track: Track,
        val fName: String,
        val fBaseName: String,
        val fSinger: String,
        val singerTokens: Set<String>,
        val fAlbum: String,
        val fInterval: Int,
    )

    private data class Picked(val item: Annotated, val tier: Int)

    private fun rank(groups: Map<SourceID, List<Track>>, target: Track, maxIntervalDiff: Int): List<Track> {
        val fName = filterStr(target.name).lowercase()
        val fBaseName = filterStr(stripTitleSuffix(target.name)).lowercase().ifEmpty { fName }
        val unknownSinger = isUnknownSinger(target.singer)
        val fSinger = if (unknownSinger) "" else filterStr(sortSingle(target.singer)).lowercase()
        val targetTokens = if (unknownSinger) emptySet() else splitSingers(target.singer)
            .map { filterStr(it).lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        val fAlbum = filterStr(target.albumName ?: "").lowercase()
        val fInterval = target.duration ?: 0

        fun intervalDiff(intv: Int): Int =
            abs((if (fInterval == 0) intv else fInterval) - (if (intv == 0) fInterval else intv))

        fun intervalOk(intv: Int, limit: Int): Boolean = intervalDiff(intv) <= limit

        fun includesName(cand: Annotated): Boolean =
            (fName.isNotEmpty() && (fName.contains(cand.fName) || cand.fName.contains(fName))) ||
                (fBaseName.length >= 2 && (fBaseName.contains(cand.fBaseName) || cand.fBaseName.contains(fBaseName)))

        fun exactOrBaseName(cand: Annotated): Boolean =
            cand.fName == fName || (fBaseName.length >= 2 && cand.fBaseName == fBaseName)

        fun includesSinger(cand: Annotated): Boolean {
            if (fSinger.isEmpty() || targetTokens.isEmpty()) return true
            if (cand.fSinger.isEmpty()) return false
            if (fSinger.contains(cand.fSinger) || cand.fSinger.contains(fSinger)) return true
            return targetTokens.any { t ->
                cand.singerTokens.any { c -> c == t || (t.length >= 2 && c.length >= 2 && (c.contains(t) || t.contains(c))) }
            }
        }

        fun equalsAlbum(album: String) = if (fAlbum.isEmpty()) true else fAlbum == album

        val picked = mutableListOf<Picked>()
        for ((_, list) in groups) {
            val annotated = list.map {
                val cleanSinger = if (isUnknownSinger(it.singer)) "" else it.singer
                val tokens = splitSingers(cleanSinger)
                    .map { tok -> filterStr(tok).lowercase() }
                    .filter { tok -> tok.isNotEmpty() }
                    .toSet()
                val fn = filterStr(it.name).lowercase()
                val fb = filterStr(stripTitleSuffix(it.name)).lowercase().ifEmpty { fn }
                Annotated(
                    track = it,
                    fName = fn,
                    fBaseName = fb,
                    fSinger = filterStr(sortSingle(cleanSinger)).lowercase(),
                    singerTokens = tokens,
                    fAlbum = filterStr(it.albumName ?: "").lowercase(),
                    fInterval = it.duration ?: 0,
                )
            }

            val perSource = mutableListOf<Picked>()
            fun addUnique(candidate: Annotated?, tier: Int) {
                if (candidate == null) return
                if (perSource.size >= MAX_PER_SOURCE) return
                if (perSource.none { it.item.track.id == candidate.track.id }) {
                    perSource.add(Picked(candidate, tier))
                }
            }

            // Tier 1: strict duration (<= maxIntervalDiff)
            val strict = annotated.filter { intervalOk(it.fInterval, maxIntervalDiff) }
            addUnique(strict.firstOrNull { it.fName == fName && includesSinger(it) }, 1)
            addUnique(strict.firstOrNull { it.fSinger == fSinger && fSinger.isNotEmpty() && includesName(it) }, 1)
            addUnique(strict.firstOrNull { exactOrBaseName(it) && includesSinger(it) }, 1)
            addUnique(strict.firstOrNull { equalsAlbum(it.fAlbum) && includesSinger(it) && includesName(it) }, 1)

            // Tier 2: relaxed duration (<= 20s) — common for Qishui/Douyin versions vs QQ/NetEase masters
            if (perSource.size < MAX_PER_SOURCE) {
                val relaxed = annotated.filter { intervalOk(it.fInterval, RELAXED_INTERVAL_DIFF) }
                addUnique(relaxed.firstOrNull { exactOrBaseName(it) && includesSinger(it) }, 2)
                addUnique(relaxed.firstOrNull { includesName(it) && includesSinger(it) }, 2)
            }

            // Tier 3: ignore duration diff as long as both name and singer match
            if (perSource.isEmpty()) {
                addUnique(annotated.firstOrNull { exactOrBaseName(it) && includesSinger(it) }, 3)
                addUnique(annotated.firstOrNull { includesName(it) && includesSinger(it) }, 3)
            }

            // Tier 4: last-resort exact title match (covers viral/cover/re-uploaded tracks where
            // Qishui credits a different uploader/alias than QQ/NetEase)
            if (perSource.isEmpty() && fBaseName.length >= 2) {
                addUnique(annotated.firstOrNull { it.fName == fName }, 4)
                addUnique(annotated.firstOrNull { it.fBaseName == fBaseName }, 4)
            }

            picked.addAll(perSource)
        }
        if (picked.isEmpty()) return emptyList()

        // Sort by tier first, then precision predicates inside each tier.
        return picked
            .sortedWith(
                compareBy<Picked> { it.tier }
                    .thenBy { if (it.item.fName == fName && includesSinger(it.item)) 0 else 1 }
                    .thenBy { if (exactOrBaseName(it.item) && includesSinger(it.item)) 0 else 1 }
                    .thenBy { if (intervalOk(it.item.fInterval, maxIntervalDiff)) 0 else 1 }
                    .thenBy { intervalDiff(it.item.fInterval) }
                    .thenBy { if (it.item.fAlbum == fAlbum && fAlbum.isNotEmpty()) 0 else 1 },
            )
            .map { it.item.track }
            .distinctBy { it.id }
    }

    private companion object {
        const val MAX_PER_SOURCE = 1
        const val RELAXED_INTERVAL_DIFF = 20

        val singersRxp = Regex("[、&;；/,，|]")
        val dropCharsRxp = Regex("[\\s'.,，&\"、()（）`~\\-<>|/\\[\\]!！?？·•]")
        val trailingParenRxp = Regex("""\s*([(\[（【][^)\]）】]*[)\]）】]|\s+-\s+.+)$""")
        val unknownSingers = setOf("", "未知歌手", "未知", "unknown", "various artists", "群星")

        fun isUnknownSinger(singer: String): Boolean =
            singer.trim().lowercase() in unknownSingers

        fun splitSingers(singer: String): List<String> =
            singer.split(singersRxp).map { it.trim() }.filter { it.isNotEmpty() && !isUnknownSinger(it) }

        fun stripTitleSuffix(name: String): String {
            var cur = name.trim()
            repeat(3) {
                val next = trailingParenRxp.replace(cur, "").trim()
                if (next.isEmpty() || next == cur) return cur
                cur = next
            }
            return cur
        }

        fun sortSingle(singer: String): String {
            if (!singersRxp.containsMatchIn(singer)) return singer
            return singer.replace(singersRxp, "、").split("、").map { it.trim() }.filter { it.isNotEmpty() }.sorted().joinToString("、")
        }

        fun filterStr(s: String): String = s.replace(dropCharsRxp, "")
    }
}
