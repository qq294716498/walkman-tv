package com.walkman.tv.data.store

import android.content.Context
import com.walkman.tv.data.model.UserScript
import com.walkman.tv.source.SourceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.Collections

/** Stores imported custom-source scripts and (re)loads enabled ones into [SourceManager]. */
class ScriptStore(private val context: Context, private val sourceManager: SourceManager) {
    private val store = JsonStore(
        File(context.filesDir, "scripts.json"),
        ListSerializer(UserScript.serializer()),
        emptyList(),
    )

    private val _scripts = MutableStateFlow<List<UserScript>>(emptyList())
    val scripts: StateFlow<List<UserScript>> = _scripts.asStateFlow()
    private val mutex = Mutex()
    private val updating: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private val _updateStatus = MutableStateFlow<String?>(null)
    val updateStatus: StateFlow<String?> = _updateStatus.asStateFlow()

    /** Load persisted scripts and start the enabled ones concurrently, preserving priority order.
     *  First-run users start with no custom source — they configure their own via Settings. */
    suspend fun loadAll() = mutex.withLock {
        val list = withContext(Dispatchers.IO) { store.load() }
        _scripts.value = list
        coroutineScope {
            list.filter { it.enabled }.map { script ->
                async { sourceManager.load(script) }
            }.awaitAll()
        }
        sourceManager.reorder(list.map { it.id })
    }

    /** Result of [import]: [replaced] is the older copy of the same script (same name + author)
     *  that this import updated in place, or null when it was added as a new source. */
    data class Imported(val script: UserScript, val replaced: UserScript?) {
        val message: String
            get() = if (replaced == null) "已添加音源：${script.name}"
            else "已更新音源：${script.name}（替换了同名旧版本${replaced.version.takeIf { it.isNotBlank() }?.let { " v$it" } ?: ""}）"
    }

    /**
     * Import a raw script: parse its header, load it, persist. Several sources can coexist; only
     * a script with the same name AND author counts as a new version of an existing one and
     * replaces it (keeping its place in the list). The old runtime is unloaded — previously it
     * stayed loaded in [SourceManager] invisibly — and same-named scripts by different authors
     * are kept side by side instead of silently overwriting each other.
     */
    suspend fun import(raw: String, sourceUrl: String = ""): Result<Imported> = mutex.withLock {
        val meta = parseHeader(raw)
        val parsedName = meta["name"] ?: "未命名脚本"
        val parsedAuthor = meta["author"] ?: ""
        val old = _scripts.value.firstOrNull { it.name == parsedName && it.author == parsedAuthor }
        val effectiveUrl = sourceUrl.trim().ifEmpty { old?.sourceUrl ?: "" }
        val script = UserScript(
            name = parsedName,
            description = meta["description"] ?: "",
            version = meta["version"] ?: "",
            author = parsedAuthor,
            homepage = meta["homepage"] ?: "",
            rawScript = raw,
            enabled = true,
            sourceUrl = effectiveUrl,
        )
        val result = sourceManager.load(script)
        result.fold(
            onSuccess = {
                if (old != null) {
                    sourceManager.unload(old.id)
                    _scripts.value = _scripts.value.map { if (it.id == old.id) script else it }
                } else {
                    _scripts.value = _scripts.value + script
                }
                sourceManager.reorder(_scripts.value.map { it.id })
                persist()
                Result.success(Imported(script, old))
            },
            onFailure = { Result.failure(it) },
        )
    }

    /** Move a script up (`delta < 0`) or down (`delta > 0`) in priority order and persist. */
    suspend fun move(id: String, delta: Int) = mutex.withLock {
        val current = _scripts.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@withLock
        val target = (idx + delta).coerceIn(0, current.lastIndex)
        if (target == idx) return@withLock
        val reordered = reorderList(current, idx, target)
        _scripts.value = reordered
        sourceManager.reorder(reordered.map { it.id })
        persist()
    }

    /** Follow an update notice from an installed script, keeping its identity and priority slot. */
    suspend fun updateFromAlert(
        origin: UserScript,
        log: String,
        updateUrl: String?,
        fetch: suspend (String) -> String,
    ) {
        // Suppress repeated notices while a download is running for the same script.
        if (!updating.add(origin.id)) return
        try {
            val old = mutex.withLock {
                _scripts.value.firstOrNull {
                    it.id == origin.id && it.rawScript == origin.rawScript
                }
            } ?: return
            val links = ScriptUpdateLinks.candidates(updateUrl, log)
            if (links.isEmpty()) {
                _updateStatus.value = "${old.name}：更新提示中没有 HTTPS 下载地址"
                return
            }
            _updateStatus.value = "正在更新音源：${old.name}…"
            var alreadyCurrent = false
            for (link in links) {
                // A notice may contain a web page and a direct .js link. Try each one;
                // only a script declaring the same @name is eligible for replacement.
                val raw = try {
                    fetch(link)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    continue
                }
                if (raw == old.rawScript) {
                    alreadyCurrent = true
                    continue
                }
                val meta = parseHeader(raw)
                if (meta["name"] != old.name) continue
                val applied = applyReplacement(old, raw, meta)
                if (applied != null) {
                    _updateStatus.value = "${old.name}：音源已自动更新至 v${applied.version}"
                    return
                }
            }
            _updateStatus.value = if (alreadyCurrent) "${old.name}：已是最新音源"
            else "${old.name}：自动更新失败，已保留原音源"
        } finally {
            updating.remove(origin.id)
        }
    }

    /**
     * Check every installed script for updates on app launch (or manual check).
     *
     * - Scripts imported from a URL (`sourceUrl`) are re-fetched and updated in place when changed.
     * - Disabled scripts without `sourceUrl` (and enabled ones on manual re-check) are probed in
     *   an isolated runtime so their own `lx.send('updateAlert', ...)` checks also run.
     */
    suspend fun checkAllUpdates(
        fetch: suspend (String) -> String,
        probeAllWithoutUrl: Boolean = false,
    ) {
        val snapshot = mutex.withLock { _scripts.value }
        if (snapshot.isEmpty()) return

        if (snapshot.size > 1) {
            _updateStatus.value = "正在检测全部 ${snapshot.size} 个音源更新…"
        }

        val updatedNames = Collections.synchronizedList(mutableListOf<String>())
        coroutineScope {
            snapshot.map { script ->
                async {
                    if (script.sourceUrl.isNotBlank()) {
                        if (!updating.add(script.id)) return@async
                        try {
                            val raw = try {
                                fetch(script.sourceUrl)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                return@async
                            }
                            if (raw == script.rawScript || raw.isBlank()) return@async
                            val meta = parseHeader(raw)
                            if (meta.isEmpty()) return@async
                            val applied = applyReplacement(script, raw, meta)
                            if (applied != null) {
                                updatedNames.add(
                                    applied.name + applied.version.takeIf { it.isNotBlank() }?.let { " v$it" }.orEmpty(),
                                )
                            }
                        } finally {
                            updating.remove(script.id)
                        }
                    } else if (!script.enabled || probeAllWithoutUrl) {
                        runCatching { sourceManager.probeUpdateAlert(script) }
                    }
                }
            }.awaitAll()
        }

        if (updatedNames.isNotEmpty()) {
            _updateStatus.value = "已自动更新音源：${updatedNames.joinToString("、")}"
        } else if (snapshot.size > 1 && _updateStatus.value == "正在检测全部 ${snapshot.size} 个音源更新…") {
            _updateStatus.value = "已检测全部 ${snapshot.size} 个音源，均为最新"
        }
    }

    private suspend fun applyReplacement(
        origin: UserScript,
        raw: String,
        meta: Map<String, String>,
    ): UserScript? = mutex.withLock {
        val current = _scripts.value.firstOrNull {
            it.id == origin.id && it.rawScript == origin.rawScript
        } ?: return@withLock null
        val replacement = current.copy(
            name = meta["name"]?.takeIf { it.isNotBlank() } ?: current.name,
            description = meta["description"] ?: current.description,
            version = meta["version"] ?: current.version,
            author = meta["author"] ?: current.author,
            homepage = meta["homepage"] ?: current.homepage,
            rawScript = raw,
        )
        if (current.enabled) {
            if (sourceManager.load(replacement).isFailure) return@withLock null
        }
        _scripts.value = _scripts.value.map { if (it.id == origin.id) replacement else it }
        if (current.enabled) {
            sourceManager.reorder(_scripts.value.map { it.id })
        }
        persist()
        replacement
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = mutex.withLock {
        val script = _scripts.value.firstOrNull { it.id == id } ?: return@withLock
        _scripts.value = _scripts.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        if (enabled) {
            sourceManager.load(script.copy(enabled = true))
            sourceManager.reorder(_scripts.value.map { it.id })
        } else {
            sourceManager.unload(id)
        }
        persist()
    }

    suspend fun remove(id: String) = mutex.withLock {
        sourceManager.unload(id)
        _scripts.value = _scripts.value.filter { it.id != id }
        persist()
    }

    private suspend fun persist() = withContext(Dispatchers.IO) { store.save(_scripts.value) }

    companion object {
        private val headerBlock = Regex("""/\*[\s\S]*?\*/""")
        private val tagLine = Regex("""@(\w+)\s+(.+)""")

        /** Move the item at [fromIndex] to [toIndex], returning a new list. */
        fun <T> reorderList(list: List<T>, fromIndex: Int, toIndex: Int): List<T> {
            if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return list
            val mutable = list.toMutableList()
            val item = mutable.removeAt(fromIndex)
            mutable.add(toIndex, item)
            return mutable
        }

        /** Parse the leading KDoc-style header of an lx v4 script (@name / @version / etc). */
        fun parseHeader(raw: String): Map<String, String> {
            val block = headerBlock.find(raw)?.value ?: return emptyMap()
            val out = mutableMapOf<String, String>()
            tagLine.findAll(block).forEach { m ->
                out[m.groupValues[1].lowercase()] = m.groupValues[2].trim().removeSuffix("*").trim()
            }
            return out
        }
    }
}
