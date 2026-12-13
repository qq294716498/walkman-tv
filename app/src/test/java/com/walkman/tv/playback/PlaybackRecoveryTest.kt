package com.walkman.tv.playback

import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.source.ResolveOrigin
import com.walkman.tv.source.ResolvedTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRecoveryTest {
    private val recovery = PlaybackRecovery()
    private val script = ResolveOrigin.OtherSource(SourceID.KW, "a")

    private fun fail(origin: ResolveOrigin, quality: Quality, url: String) =
        recovery.afterFailure(SourceID.QS, ResolvedTrack(url, origin, quality), false) { true }

    @Test fun qishuiDirectAndCrossPlatformFailuresStayExcluded() {
        fail(ResolveOrigin.DirectFallback, Quality.K320, "qs")
        fail(ResolveOrigin.OtherSource(SourceID.KG), Quality.FLAC, "kg")
        val backup = fail(script, Quality.FLAC, "script")!!
        assertEquals(setOf(SourceID.QS, SourceID.KG), recovery.excludedDirectSources)
        assertEquals(setOf("qs", "kg", "script"), recovery.rejectedUrls)
        assertEquals(setOf("a"), backup.excludedScripts)
        assertEquals(Quality.K320, backup.quality)
        assertEquals(Quality.K128, recovery.lowerTier()?.quality)
        assertNull(recovery.lowerTier())
        assertTrue(SourceID.QS in recovery.excludedDirectSources)
        assertTrue(PlaybackRecovery().excludedDirectSources.isEmpty())
    }

    @Test fun repeatedPlayableLookingUrlsCannotResetNetworkBudget() {
        val delays = List(4) {
            recovery.afterFailure(SourceID.QS, ResolvedTrack("retry", script, Quality.K320), true) { false }!!.delayMs
        }
        assertEquals(listOf(500L, 1000L, 2000L, 0L), delays)
        assertEquals(setOf("retry"), recovery.rejectedUrls)
        val last = recovery.afterFailure(SourceID.QS, ResolvedTrack("retry", script, Quality.K128), true) { false }!!
        assertEquals(setOf("a"), last.excludedScripts)
        assertEquals(0L, last.delayMs)
    }

    @Test fun rotatingScriptsCannotLoopForever() {
        val attempts = (1..20).map {
            fail(ResolveOrigin.Script("s", "s$it"), Quality.MASTER, "url$it")
        }
        assertEquals(8, attempts.takeWhile { it != null }.size)
        assertTrue(attempts.drop(8).all { it == null })
    }

    @Test fun corruptLocalFileDoesNotTriggerOnlineLookupForLocalOnlyTrack() {
        val local = ResolvedTrack("bad", ResolveOrigin.LocalFile, Quality.FLAC)
        assertNull(recovery.afterFailure(SourceID.LOCAL, local, false) { false })
    }
}
