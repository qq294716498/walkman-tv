package com.walkman.tv.source

import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.data.model.UserScript
import com.walkman.tv.data.store.ScriptStore
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiSourceBehaviorTest {

    @Test
    fun reorderListMovesItemsUpAndDownAndClampsBounds() {
        val list = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), ScriptStore.reorderList(list, 1, 0))
        assertEquals(listOf("a", "c", "b"), ScriptStore.reorderList(list, 1, 2))
        assertEquals(listOf("c", "a", "b"), ScriptStore.reorderList(list, 2, 0))
        // No-op on same index or out-of-bounds
        assertEquals(list, ScriptStore.reorderList(list, 0, 0))
        assertEquals(list, ScriptStore.reorderList(list, -1, 1))
        assertEquals(list, ScriptStore.reorderList(list, 1, 5))
    }

    @Test
    fun isBelowSqIdentifiesQualitiesBelowFlac() {
        assertTrue(SourceManager.isBelowSq(Quality.K128))
        assertTrue(SourceManager.isBelowSq(Quality.K320))
        assertFalse(SourceManager.isBelowSq(Quality.FLAC))
        assertFalse(SourceManager.isBelowSq(Quality.FLAC24))
        assertFalse(SourceManager.isBelowSq(Quality.HIRES))
        assertFalse(SourceManager.isBelowSq(Quality.ATMOS))
        assertFalse(SourceManager.isBelowSq(Quality.ATMOS_PLUS))
        assertFalse(SourceManager.isBelowSq(Quality.MASTER))
    }

    @Test
    fun prioritizeSecondaryMovesOtherScriptsAheadInOrder() {
        val scripts = listOf("s1", "s2", "s3")
        assertEquals(
            listOf("s2", "s3", "s1"),
            SourceManager.prioritizeSecondary(scripts, "s1") { it },
        )
        assertEquals(
            listOf("s1", "s3", "s2"),
            SourceManager.prioritizeSecondary(scripts, "s2") { it },
        )
        assertEquals(
            scripts,
            SourceManager.prioritizeSecondary(scripts, null) { it },
        )
        assertEquals(
            listOf("only"),
            SourceManager.prioritizeSecondary(listOf("only"), "only") { it },
        )
    }

    @Test
    fun resolveOriginExposesScriptId() {
        assertEquals("id-1", ResolveOrigin.Script("A", "id-1").scriptIdOrNull)
        assertNull(ResolveOrigin.Script("A").scriptIdOrNull)
        assertEquals("id-2", ResolveOrigin.OtherSource(SourceID.WY, "id-2").scriptIdOrNull)
        assertNull(ResolveOrigin.OtherSource(SourceID.WY).scriptIdOrNull)
        assertNull(ResolveOrigin.DirectFallback.scriptIdOrNull)
        assertNull(ResolveOrigin.LocalFile.scriptIdOrNull)
    }

    @Test
    fun userScriptSourceUrlIsBackwardCompatible() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacyJson = """{"id":"1","name":"Legacy","rawScript":"// js","importedAt":100,"enabled":true}"""
        val decoded = json.decodeFromString(UserScript.serializer(), legacyJson)
        assertEquals("", decoded.sourceUrl)

        val withUrl = decoded.copy(sourceUrl = "https://example.com/source.js")
        val encoded = json.encodeToString(UserScript.serializer(), withUrl)
        val roundTripped = json.decodeFromString(UserScript.serializer(), encoded)
        assertEquals("https://example.com/source.js", roundTripped.sourceUrl)
    }
}
