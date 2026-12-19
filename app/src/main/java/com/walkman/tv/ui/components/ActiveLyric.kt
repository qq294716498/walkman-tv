package com.walkman.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.walkman.tv.playback.LyricLine
import com.walkman.tv.playback.LyricParser
import com.walkman.tv.playback.PlaybackController
import kotlinx.coroutines.delay

/** Poll the playhead independently of the one-second progress updates. */
@Composable
fun rememberActiveLyricIndex(
    controller: PlaybackController,
    lyrics: List<LyricLine>,
    offsetMs: Int,
): Int {
    fun activeIndex(): Int {
        val positionMs = LyricParser.displayPositionMs(controller.livePositionMs, offsetMs)
        return LyricParser.activeIndex(positionMs / 1000.0, lyrics)
    }

    var active by remember(controller, lyrics, offsetMs) { mutableIntStateOf(activeIndex()) }
    LaunchedEffect(controller, lyrics, offsetMs) {
        while (lyrics.isNotEmpty()) {
            active = activeIndex()
            delay(100L)
        }
    }
    return active
}
