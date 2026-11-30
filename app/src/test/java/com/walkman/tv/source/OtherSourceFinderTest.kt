package com.walkman.tv.source

import com.walkman.tv.data.model.SourceID
import com.walkman.tv.data.model.Track
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OtherSourceFinderTest {

    private fun track(
        source: SourceID,
        id: String,
        name: String,
        singer: String,
        duration: Int? = null,
        album: String? = null,
    ) = Track(
        id = Track.makeID(source, id),
        name = name,
        singer = singer,
        albumName = album,
        source = source,
        songmid = id,
        duration = duration,
    )

    @Test
    fun matchesQishuiTrackWithRelaxedDurationAndParentheticalSuffix() = runBlocking {
        val qishuiTrack = track(
            source = SourceID.QS,
            id = "1001",
            name = "也许我们当时年纪真的太小 (抖音版)",
            singer = "小阿七 / 合唱歌手",
            duration = 195,
        )
        val wyCandidate = track(
            source = SourceID.WY,
            id = "2001",
            name = "也许我们当时年纪真的太小",
            singer = "小阿七",
            duration = 209, // 14s diff (> 5s strict limit)
        )
        val finder = OtherSourceFinder(object : MusicSearcher {
            override suspend fun search(source: SourceID, keyword: String, page: Int): List<Track> =
                if (source == SourceID.WY && keyword.contains("也许我们当时年纪真的太小")) listOf(wyCandidate) else emptyList()
        })

        val matches = finder.findMatches(qishuiTrack)
        assertTrue("Expected relaxed match for Qishui track", matches.isNotEmpty())
        assertEquals(wyCandidate.id, matches.first().id)
    }

    @Test
    fun fallsBackToTitleOnlyQueryWhenSingerIsUnknownOrMultiArtistFails() = runBlocking {
        val queriesSeen = mutableListOf<String>()
        val qishuiTrack = track(
            source = SourceID.QS,
            id = "1002",
            name = "快乐每一天",
            singer = "未知歌手",
            duration = 180,
        )
        val txCandidate = track(
            source = SourceID.TX,
            id = "3001",
            name = "快乐每一天",
            singer = "某歌手",
            duration = 215, // 35s diff
        )
        val finder = OtherSourceFinder(object : MusicSearcher {
            override suspend fun search(source: SourceID, keyword: String, page: Int): List<Track> {
                queriesSeen.add(keyword)
                return if (source == SourceID.TX && keyword == "快乐每一天") listOf(txCandidate) else emptyList()
            }
        })

        val matches = finder.findMatches(qishuiTrack)
        assertTrue("Must not search literal '未知歌手'", queriesSeen.none { it.contains("未知歌手") })
        assertEquals(listOf(txCandidate.id), matches.map { it.id })
    }

    @Test
    fun strictMatchRanksAheadOfRelaxedMatch() = runBlocking {
        val qishuiTrack = track(
            source = SourceID.QS,
            id = "1003",
            name = "晴天",
            singer = "周杰伦",
            duration = 269,
        )
        val relaxed = track(SourceID.KW, "4001", "晴天 (Live)", "周杰伦", duration = 285)
        val strict = track(SourceID.TX, "4002", "晴天", "周杰伦", duration = 270)
        val finder = OtherSourceFinder(object : MusicSearcher {
            override suspend fun search(source: SourceID, keyword: String, page: Int): List<Track> = when (source) {
                SourceID.KW -> listOf(relaxed)
                SourceID.TX -> listOf(strict)
                else -> emptyList()
            }
        })

        val matches = finder.findMatches(qishuiTrack)
        assertEquals(2, matches.size)
        assertEquals(strict.id, matches[0].id)
        assertEquals(relaxed.id, matches[1].id)
    }
}
