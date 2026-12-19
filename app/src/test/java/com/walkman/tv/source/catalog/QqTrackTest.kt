package com.walkman.tv.source.catalog

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class QqTrackTest {
    @Test
    fun playlistTrackWithEmptyMvObjectHasNoMv() {
        val track = requireNotNull(buildQqTrack(JSONObject("""{"mid":"song","mv":{"id":0,"vid":""}}""")))
        assertFalse(track.hasMv)
    }

    @Test
    fun acceptsBothQqMvIdFormats() {
        val playlistTrack = buildQqTrack(JSONObject("""{"mid":"song","mv":{"vid":"video"}}"""))
        val toplistTrack = buildQqTrack(JSONObject("""{"mid":"song","mv":"video"}"""))
        assertEquals("video", playlistTrack?.extras?.get("mvId"))
        assertEquals("video", toplistTrack?.extras?.get("mvId"))
    }
}
