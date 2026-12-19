package com.walkman.tv.playback

import com.walkman.tv.data.store.Settings
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class LyricTimingTest {
    @Test
    fun olderSettingsDefaultToSynchronizedLyrics() {
        val legacy = Json.decodeFromString(Settings.serializer(), """{"showLyricTranslation":false}""")
        assertEquals(0, legacy.lyricOffsetMs)
        assertEquals(false, legacy.showLyricTranslation)

        val updated = legacy.copy(lyricOffsetMs = -500)
        val encoded = Json.encodeToString(Settings.serializer(), updated)
        assertEquals(updated, Json.decodeFromString(Settings.serializer(), encoded))
    }

    @Test
    fun offsetsMoveLineChangesInBothDirections() {
        val lines = LyricParser.parse("[00:00.00]first\n[00:01.50]second")

        assertEquals(0, LyricParser.activeIndex(LyricParser.displayPositionMs(999, 500) / 1000.0, lines))
        assertEquals(1, LyricParser.activeIndex(LyricParser.displayPositionMs(1000, 500) / 1000.0, lines))
        assertEquals(0, LyricParser.activeIndex(LyricParser.displayPositionMs(1999, -500) / 1000.0, lines))
        assertEquals(1, LyricParser.activeIndex(LyricParser.displayPositionMs(2000, -500) / 1000.0, lines))
    }

    @Test
    fun delayingAtTheStartKeepsUntimedLyricsVisible() {
        val time = LyricParser.displayPositionMs(0, -3000) / 1000.0
        assertEquals(-1, LyricParser.activeIndex(time, LyricParser.parse("[00:00.00]first")))
        assertEquals(0, LyricParser.activeIndex(time, LyricParser.parse("untimed lyrics")))
    }
}
