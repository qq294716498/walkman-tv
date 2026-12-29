package com.walkman.tv.playback

import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.data.model.Track
import com.walkman.tv.source.MusicSearcher
import com.walkman.tv.source.OtherSourceFinder
import com.walkman.tv.source.ResolveOrigin
import com.walkman.tv.source.SourceManager
import com.walkman.tv.source.builtin.BuiltInResolver
import com.walkman.tv.source.js.JsScriptRuntime
import com.walkman.tv.source.js.ScriptHttpClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackUpgradePolicyTest {

    private fun newSourceManager(): SourceManager {
        val ok = OkHttpClient()
        val dummySearcher = object : MusicSearcher {
            override suspend fun search(source: SourceID, keyword: String, page: Int): List<Track> = emptyList()
        }
        return SourceManager(
            preload = "",
            http = ScriptHttpClient(ok),
            otherSourceFinder = OtherSourceFinder(dummySearcher),
            builtIn = BuiltInResolver(ok, null),
        )
    }

    private fun track(source: SourceID, id: String, name: String = "晴天", singer: String = "周杰伦", duration: Int = 269) =
        Track(
            id = Track.makeID(source, id),
            name = name,
            singer = singer,
            source = source,
            songmid = id,
            duration = duration,
        )

    @Test
    fun qishuiDefaultsToFlac24FastStartWhenPreferredIsHigher() {
        assertEquals(Quality.FLAC24, PlaybackUpgradePolicy.initialPlayQuality(SourceID.QS, Quality.MASTER))
        assertEquals(Quality.FLAC24, PlaybackUpgradePolicy.initialPlayQuality(SourceID.QS, Quality.ATMOS_PLUS))
        assertEquals(Quality.FLAC24, PlaybackUpgradePolicy.initialPlayQuality(SourceID.QS, Quality.ATMOS))
        assertEquals(Quality.FLAC24, PlaybackUpgradePolicy.initialPlayQuality(SourceID.QS, Quality.HIRES))
        assertEquals(Quality.FLAC24, PlaybackUpgradePolicy.initialPlayQuality(SourceID.QS, Quality.FLAC24))

        // Lower user preferences are honoured directly without promoting to FLAC24.
        assertEquals(Quality.FLAC, PlaybackUpgradePolicy.initialPlayQuality(SourceID.QS, Quality.FLAC))
        assertEquals(Quality.K320, PlaybackUpgradePolicy.initialPlayQuality(SourceID.QS, Quality.K320))
        assertEquals(Quality.K128, PlaybackUpgradePolicy.initialPlayQuality(SourceID.QS, Quality.K128))

        // Manual quality switch on Qishui respects the explicit selection directly.
        assertEquals(
            Quality.MASTER,
            PlaybackUpgradePolicy.initialPlayQuality(SourceID.QS, Quality.MASTER, isManualQualitySwitch = true),
        )

        // Non-Qishui platforms start from preferred directly.
        assertEquals(Quality.MASTER, PlaybackUpgradePolicy.initialPlayQuality(SourceID.TX, Quality.MASTER))
        assertEquals(Quality.MASTER, PlaybackUpgradePolicy.initialPlayQuality(SourceID.WY, Quality.MASTER))
        assertEquals(Quality.HIRES, PlaybackUpgradePolicy.initialPlayQuality(SourceID.KW, Quality.HIRES))
    }

    @Test
    fun qishuiSamePlatformUpgradeProbesHighestDownToFlac24BeforeOtherPlatforms() = runBlocking {
        val sm = newSourceManager()
        val qsTrack = track(SourceID.QS, "100")
        val wyTrack = track(SourceID.WY, "200")
        val probed = mutableListOf<String>()
        var otherPlatformSearched = false

        val qsScript = SourceManager.UpgradeScriptEndpoint(
            id = "s1",
            name = "主音源",
            qualities = Quality.orderedHighToLow.toSet(),
            resolveUrl = { _, tier ->
                probed += "qs:${tier.key}"
                if (tier == Quality.HIRES) "https://qs.cdn/hires.flac" else throw IllegalStateException("unavailable")
            },
        )

        val result = sm.findHigherQualityUpgradeInternal(
            track = qsTrack,
            preferred = Quality.MASTER,
            currentQuality = Quality.FLAC24,
            currentScriptId = "s1",
            startedFastOnQishui = true,
            endpointsForSource = { src -> if (src == SourceID.QS) listOf(qsScript) else emptyList() },
            findOtherMatches = {
                otherPlatformSearched = true
                listOf(wyTrack)
            },
        )

        assertNotNull(result)
        assertEquals(Quality.HIRES, result!!.effectiveQuality)
        assertEquals("https://qs.cdn/hires.flac", result.track.url)
        assertTrue(result.track.origin is ResolveOrigin.Script)
        // Must try strictly MASTER -> ATMOS_PLUS -> ATMOS -> HIRES on Qishui, stop before FLAC24,
        // and never search other platforms once Qishui succeeds above FLAC24.
        assertEquals(listOf("qs:master", "qs:atmos_plus", "qs:atmos", "qs:hires"), probed)
        assertFalse("Should not search other platforms when Qishui itself upgraded above FLAC24", otherPlatformSearched)
    }

    @Test
    fun qishuiFallsBackToOtherPlatformsOnlyAfterAllTiersAboveFlac24Fail() = runBlocking {
        val sm = newSourceManager()
        val qsTrack = track(SourceID.QS, "100")
        val wyTrack = track(SourceID.WY, "200")
        val txTrack = track(SourceID.TX, "300")
        val probed = mutableListOf<String>()

        val qsScript = SourceManager.UpgradeScriptEndpoint(
            id = "s1",
            name = "主音源",
            qualities = Quality.orderedHighToLow.toSet(),
            resolveUrl = { _, tier ->
                probed += "qs:${tier.key}"
                throw IllegalStateException("no high tier on qs")
            },
        )
        val wyScript = SourceManager.UpgradeScriptEndpoint(
            id = "s1",
            name = "主音源",
            qualities = Quality.orderedHighToLow.toSet(),
            resolveUrl = { _, tier ->
                probed += "wy:${tier.key}"
                if (tier == Quality.ATMOS) "https://wy.cdn/atmos.m4a" else throw IllegalStateException("nope")
            },
        )
        val txScript = SourceManager.UpgradeScriptEndpoint(
            id = "s1",
            name = "主音源",
            qualities = Quality.orderedHighToLow.toSet(),
            resolveUrl = { _, tier ->
                probed += "tx:${tier.key}"
                if (tier == Quality.MASTER) "https://tx.cdn/master.flac" else throw IllegalStateException("nope")
            },
        )

        val result = sm.findHigherQualityUpgradeInternal(
            track = qsTrack,
            preferred = Quality.MASTER,
            currentQuality = Quality.FLAC24,
            currentScriptId = "s1",
            startedFastOnQishui = true,
            endpointsForSource = { src ->
                when (src) {
                    SourceID.QS -> listOf(qsScript)
                    SourceID.WY -> listOf(wyScript)
                    SourceID.TX -> listOf(txScript)
                    else -> emptyList()
                }
            },
            findOtherMatches = { listOf(wyTrack, txTrack) },
        )

        assertNotNull(result)
        assertEquals(Quality.MASTER, result!!.effectiveQuality)
        assertEquals(ResolveOrigin.OtherSource(SourceID.TX, "s1"), result.track.origin)
        // First exhausts Qishui MASTER -> ATMOS_PLUS -> ATMOS -> HIRES (never re-probing FLAC24),
        // then probes other platforms tier-by-tier starting at MASTER (WY fails -> TX hits MASTER and stops).
        assertEquals(
            listOf("qs:master", "qs:atmos_plus", "qs:atmos", "qs:hires", "wy:master", "tx:master"),
            probed,
        )
    }

    @Test
    fun fakeDowngradedCandidateIsRejectedAndSearchContinuesToNextPlatform() = runBlocking {
        val sm = newSourceManager()
        val qsTrack = track(SourceID.QS, "100")
        val wyTrack = track(SourceID.WY, "200")
        val probed = mutableListOf<String>()

        val qsScript = SourceManager.UpgradeScriptEndpoint(
            id = "s1",
            name = "主音源",
            qualities = setOf(Quality.MASTER, Quality.HIRES, Quality.FLAC24),
            resolveUrl = { _, tier ->
                probed += "qs:${tier.key}"
                // Script falsely returns the same downgraded URL for both master and hires.
                "https://qs.cdn/fake_16bit.flac"
            },
        )
        val wyScript = SourceManager.UpgradeScriptEndpoint(
            id = "s1",
            name = "主音源",
            qualities = setOf(Quality.MASTER, Quality.HIRES),
            resolveUrl = { _, tier ->
                probed += "wy:${tier.key}"
                if (tier == Quality.HIRES) "https://wy.cdn/real_hires.flac" else throw IllegalStateException("none")
            },
        )

        val result = sm.findHigherQualityUpgradeInternal(
            track = qsTrack,
            preferred = Quality.MASTER,
            currentQuality = Quality.FLAC24,
            currentScriptId = "s1",
            startedFastOnQishui = true,
            endpointsForSource = { src ->
                when (src) {
                    SourceID.QS -> listOf(qsScript)
                    SourceID.WY -> listOf(wyScript)
                    else -> emptyList()
                }
            },
            findOtherMatches = { listOf(wyTrack) },
            verifyCandidate = { cand ->
                // Simulate header probe clamping qs fake_16bit.flac down to FLAC (worse than FLAC24).
                if (cand.url.contains("fake_16bit")) {
                    null
                } else {
                    SourceManager.VerifiedUpgrade(cand, cand.quality, AudioSpec("FLAC", 96_000, 24))
                }
            },
        )

        assertNotNull(result)
        assertEquals(Quality.HIRES, result!!.effectiveQuality)
        assertEquals("https://wy.cdn/real_hires.flac", result.track.url)
        assertEquals(listOf("qs:master", "qs:hires", "wy:master", "wy:hires"), probed)
    }

    @Test
    fun timedOutQishuiScriptSkipsRemainingTiersAndFallsBackToOtherPlatform() = runBlocking {
        val sm = newSourceManager()
        val qsTrack = track(SourceID.QS, "100")
        val wyTrack = track(SourceID.WY, "200")
        val probed = mutableListOf<String>()

        val qsScript = SourceManager.UpgradeScriptEndpoint(
            id = "s1",
            name = "慢音源",
            qualities = Quality.orderedHighToLow.toSet(),
            resolveUrl = { _, tier ->
                probed += "qs:${tier.key}"
                throw JsScriptRuntime.ScriptTimeoutException("timeout")
            },
        )
        val wyScript = SourceManager.UpgradeScriptEndpoint(
            id = "s1",
            name = "慢音源",
            qualities = setOf(Quality.MASTER),
            resolveUrl = { _, tier ->
                probed += "wy:${tier.key}"
                "https://wy.cdn/master.flac"
            },
        )

        val result = sm.findHigherQualityUpgradeInternal(
            track = qsTrack,
            preferred = Quality.MASTER,
            currentQuality = Quality.FLAC24,
            currentScriptId = "s1",
            startedFastOnQishui = true,
            endpointsForSource = { src ->
                when (src) {
                    SourceID.QS -> listOf(qsScript)
                    SourceID.WY -> listOf(wyScript)
                    else -> emptyList()
                }
            },
            findOtherMatches = { listOf(wyTrack) },
        )

        assertNotNull(result)
        assertEquals(ResolveOrigin.OtherSource(SourceID.WY, "s1"), result!!.track.origin)
        // Only timed out ONCE on qs:master instead of burning 4 × 15s timeouts!
        assertEquals(listOf("qs:master", "wy:master"), probed)
    }

    @Test
    fun preloadStartStartsFromCurrentPlaybackPositionWithLeadAndSkipsNearEnd() {
        // Playing at 20s of a 4-minute song -> starts loading from 23s (skips 0..23s completely!).
        assertEquals(
            23_000L,
            PlaybackUpgradePolicy.computePreloadStartMs(
                currentPositionMs = 20_000L,
                durationMs = 240_000L,
                isPlaying = true,
            ),
        )
        // Paused at 45s -> starts right at 45s with no lead.
        assertEquals(
            45_000L,
            PlaybackUpgradePolicy.computePreloadStartMs(
                currentPositionMs = 45_000L,
                durationMs = 240_000L,
                isPlaying = false,
            ),
        )
        // Less than 12s remaining -> skips upgrade instead of interrupting the outro.
        assertNull(
            PlaybackUpgradePolicy.computePreloadStartMs(
                currentPositionMs = 230_000L,
                durationMs = 240_000L,
                isPlaying = true,
            ),
        )
    }

    @Test
    fun preloadReadinessAndHandoffModesCoverFastMediumAndSeekCases() {
        // Fast CDN: preloading from 23s, live at 21s, once 8s (23s..31s) is buffered -> ready!
        assertFalse(
            PlaybackUpgradePolicy.isPreloadReadyForSwitch(
                preloadStartMs = 23_000L,
                bufferedDurationMs = 5_000L,
                livePositionMs = 21_000L,
                loadedToEnd = false,
            ),
        )
        assertTrue(
            PlaybackUpgradePolicy.isPreloadReadyForSwitch(
                preloadStartMs = 23_000L,
                bufferedDurationMs = 8_000L,
                livePositionMs = 21_000L,
                loadedToEnd = false,
            ),
        )

        // Medium CDN: live playback passed preloadStartMs (25s > 23s) -> needs 8s ahead of 25s (i.e. 10s from 23s).
        assertFalse(
            PlaybackUpgradePolicy.isPreloadReadyForSwitch(
                preloadStartMs = 23_000L,
                bufferedDurationMs = 8_000L,
                livePositionMs = 25_000L,
                loadedToEnd = false,
            ),
        )
        assertTrue(
            PlaybackUpgradePolicy.isPreloadReadyForSwitch(
                preloadStartMs = 23_000L,
                bufferedDurationMs = 10_000L,
                livePositionMs = 25_000L,
                loadedToEnd = false,
            ),
        )

        // Handoff before preloadStartMs -> WaitForStart while within lead window.
        assertEquals(
            PlaybackUpgradePolicy.HandoffDecision.WaitForStart(1_500L),
            PlaybackUpgradePolicy.decideHandoffMode(
                preloadStartMs = 23_000L,
                bufferedEndMs = 31_000L,
                loadedToEnd = false,
                livePositionMs = 21_500L,
                isPlaying = true,
            ),
        )
        // Handoff right at preloadStartMs -> zero-copy DirectPreloadPeriod reuse.
        assertEquals(
            PlaybackUpgradePolicy.HandoffDecision.DirectPreloadPeriod(23_000L),
            PlaybackUpgradePolicy.decideHandoffMode(
                preloadStartMs = 23_000L,
                bufferedEndMs = 31_000L,
                loadedToEnd = false,
                livePositionMs = 23_050L,
                isPlaying = true,
            ),
        )
        // Handoff when playback advanced past preloadStartMs but well inside cached window -> SimpleCache switch.
        assertEquals(
            PlaybackUpgradePolicy.HandoffDecision.CachedMediaItem(25_000L),
            PlaybackUpgradePolicy.decideHandoffMode(
                preloadStartMs = 23_000L,
                bufferedEndMs = 33_000L,
                loadedToEnd = false,
                livePositionMs = 25_000L,
                isPlaying = true,
            ),
        )
        // User scrubbed backward far behind preloadStartMs -> RepreloadAtCurrent instead of stalling.
        assertEquals(
            PlaybackUpgradePolicy.HandoffDecision.RepreloadAtCurrent,
            PlaybackUpgradePolicy.decideHandoffMode(
                preloadStartMs = 23_000L,
                bufferedEndMs = 31_000L,
                loadedToEnd = false,
                livePositionMs = 5_000L,
                isPlaying = true,
            ),
        )
        // User scrubbed forward past buffered window -> RepreloadAtCurrent.
        assertEquals(
            PlaybackUpgradePolicy.HandoffDecision.RepreloadAtCurrent,
            PlaybackUpgradePolicy.decideHandoffMode(
                preloadStartMs = 23_000L,
                bufferedEndMs = 31_000L,
                loadedToEnd = false,
                livePositionMs = 100_000L,
                isPlaying = true,
            ),
        )
    }
}
