package com.walkman.tv.ui.recommend

import com.walkman.tv.data.model.BoardInfo
import com.walkman.tv.data.model.SonglistInfo
import com.walkman.tv.data.model.SonglistTag
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.source.catalog.Boards
import com.walkman.tv.source.catalog.Songlists
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A hero banner card — top of the discover page. */
data class HeroItem(val songlist: SonglistInfo, val source: SourceID)

data class HomeState(
    val isLoading: Boolean = false,
    val heroes: List<HeroItem> = emptyList(),
    val recommendations: List<SonglistInfo> = emptyList(),
    val boards: List<BoardInfo> = emptyList(),
    val sources: List<SourceID> = emptyList(),
    val error: String? = null,
)

/**
 * Backs the discover (home) page right column. Implements the data flow in spec
 * docs/discover-page-spec-android-tv.md §3:
 *   1. Parallel fetch each enabled source's top recommended songlists (1st order, ALL tag, page 1).
 *   2. Hero pool = first songlist of each source.
 *   3. Recommendations row = drop-first interleave across sources, take 15.
 *   4. Boards row = quota-balanced across sources, target total 12.
 *
 * Streams results incrementally as each platform responds (bounded by a per-source timeout) so
 * one slow or unreachable platform never blocks the whole home screen.
 */
class HomeStore(
    private val songlists: Songlists,
    private val boards: Boards,
) {
    private val _state = MutableStateFlow(HomeState())
    val state: StateFlow<HomeState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loadJob: Job? = null

    /** Identity of the last load — sorted joined source keys. */
    private var lastSourcesKey: String = ""
    private var lastSources: List<SourceID> = emptyList()

    fun loadIfNeeded(homeSources: Set<SourceID>, force: Boolean = false) {
        val srcs = SourceID.homePageOrder.filter { it in homeSources }
        val key = srcs.joinToString(",") { it.key }
        val cur = _state.value
        val hasContent = cur.heroes.isNotEmpty() || cur.recommendations.isNotEmpty()
        if (!force && key == lastSourcesKey && (cur.isLoading || hasContent)) return
        lastSourcesKey = key
        lastSources = srcs
        load(srcs)
    }

    fun reload() {
        if (lastSources.isNotEmpty()) load(lastSources)
    }

    private fun load(srcs: List<SourceID>) {
        loadJob?.cancel()
        if (srcs.isEmpty()) {
            _state.update {
                it.copy(
                    isLoading = false, heroes = emptyList(), recommendations = emptyList(),
                    boards = emptyList(), sources = emptyList(), error = null,
                )
            }
            return
        }
        loadJob = scope.launch {
            _state.update { it.copy(isLoading = true, sources = srcs, error = null) }

            val groups = java.util.concurrent.ConcurrentHashMap<SourceID, List<SonglistInfo>>()
            val boardsBySource = java.util.concurrent.ConcurrentHashMap<SourceID, List<BoardInfo>>()
            val errors = java.util.concurrent.CopyOnWriteArrayList<String>()

            fun publish(stillLoading: Boolean) {
                val heroes = srcs.mapNotNull { s -> groups[s]?.firstOrNull()?.let { HeroItem(it, s) } }
                val tails = srcs.associateWith { groups[it].orEmpty().drop(1).take(8) }
                val recs = mutableListOf<SonglistInfo>()
                val maxSize = tails.values.maxOfOrNull { it.size } ?: 0
                for (i in 0 until maxSize) {
                    for (s in srcs) tails[s]?.getOrNull(i)?.let { recs += it }
                }
                val recommendations = recs.take(15)
                val boardList = balanceBoards(srcs, boardsBySource, totalTarget = 12)
                val finalError = if (!stillLoading && heroes.isEmpty() && recommendations.isEmpty()) {
                    errors.firstOrNull() ?: "未能获取到推荐内容，请检查电视网络连接后重试"
                } else {
                    null
                }
                _state.update {
                    it.copy(
                        isLoading = stillLoading,
                        heroes = heroes,
                        recommendations = recommendations,
                        boards = boardList,
                        sources = srcs,
                        error = finalError,
                    )
                }
            }

            // Launch songlist & board fetches concurrently per platform; publish incrementally as
            // each platform responds so fast platforms appear immediately.
            coroutineScope {
                val songlistJobs = srcs.mapNotNull { s ->
                    val svc = songlists.serviceFor(s) ?: return@mapNotNull null
                    val order = svc.orders.firstOrNull() ?: return@mapNotNull null
                    launch {
                        try {
                            val list = kotlinx.coroutines.withTimeout(PER_SOURCE_TIMEOUT_MS) {
                                svc.fetchRecommended(order, SonglistTag.ALL, 1)
                            }
                            if (list.isNotEmpty()) {
                                groups[s] = list
                                publish(stillLoading = true)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            if (e is kotlinx.coroutines.TimeoutCancellationException) {
                                errors += "${s.displayName}请求超时"
                            } else {
                                throw e
                            }
                        } catch (e: Throwable) {
                            errors += "${s.displayName}：${describeNetworkError(e)}"
                        }
                    }
                }

                val boardJobs = srcs.mapNotNull { s ->
                    val svc = boards.serviceFor(s) ?: return@mapNotNull null
                    launch {
                        try {
                            val list = kotlinx.coroutines.withTimeout(PER_SOURCE_TIMEOUT_MS) {
                                svc.fetchBoards()
                            }
                            if (list.isNotEmpty()) {
                                boardsBySource[s] = list
                                publish(stillLoading = true)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                        } catch (_: Throwable) {
                            // Boards are secondary; songlist errors already surface if everything failed.
                        }
                    }
                }

                (songlistJobs + boardJobs).forEach { it.join() }
            }

            publish(stillLoading = false)
        }
    }

    /**
     * Quota algorithm (spec §3): each source gets `totalTarget / n` slots; remaining slots are
     * round-robin'd to whichever source still has more to offer. Bail after 2n cursor laps to
     * avoid infinite loops when every source is exhausted.
     */
    private fun balanceBoards(
        srcs: List<SourceID>,
        bySource: Map<SourceID, List<BoardInfo>>,
        totalTarget: Int,
    ): List<BoardInfo> {
        val n = srcs.size
        if (n == 0) return emptyList()
        val perSource = (totalTarget / n).coerceAtLeast(1)
        val picked: Map<SourceID, MutableList<BoardInfo>> = srcs.associateWith { s ->
            bySource[s].orEmpty().take(perSource).toMutableList()
        }
        var remaining = totalTarget - picked.values.sumOf { it.size }
        var cursor = 0
        while (remaining > 0 && cursor <= 2 * n) {
            val s = srcs[cursor % n]
            cursor++
            val current = picked[s]!!.size
            val available = bySource[s]?.size ?: 0
            if (current < available) {
                picked[s]!!.add(bySource[s]!![current])
                remaining--
            }
        }
        // Stable per-source order then flatten.
        return srcs.flatMap { picked[it].orEmpty() }
    }

    companion object {
        private const val PER_SOURCE_TIMEOUT_MS = 10_000L

        internal fun describeNetworkError(t: Throwable): String = when (t) {
            is kotlinx.coroutines.TimeoutCancellationException,
            is java.net.SocketTimeoutException -> "连接超时"
            is java.net.UnknownHostException -> "DNS 解析失败"
            is javax.net.ssl.SSLException -> "HTTPS 握手失败（请检查电视系统时间）"
            is java.net.ConnectException -> "无法连接服务器"
            else -> t.message?.take(40) ?: t.javaClass.simpleName
        }
    }
}
