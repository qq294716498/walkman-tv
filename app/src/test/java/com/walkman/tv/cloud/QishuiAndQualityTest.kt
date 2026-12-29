package com.walkman.tv.cloud

import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.SourceID
import com.walkman.tv.source.SourceManager
import okio.ByteString.Companion.decodeBase64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec

class QishuiAndQualityTest {

    @Test
    fun sourceIdFromKeyMapsQishuiAliases() {
        assertEquals(SourceID.QS, SourceID.fromKey("qs"))
        assertEquals(SourceID.QS, SourceID.fromKey("QS"))
        assertEquals(SourceID.QS, SourceID.fromKey("qishui"))
        assertEquals(SourceID.QS, SourceID.fromKey("dy"))
        assertEquals(SourceID.QS, SourceID.fromKey("luna"))
        assertEquals(SourceID.WY, SourceID.fromKey("wy"))
        assertEquals(SourceID.TX, SourceID.fromKey("tx"))
    }

    @Test
    fun qualityCascadeStartsFromPreferredEvenWhenTrackQualitiesEmpty() {
        val fullScript = Quality.orderedHighToLow.toSet()

        // Preferred = MASTER, empty trackQs (e.g. Qishui radio / cloud playlist)
        val firstMaster = SourceManager.pickPlayQuality(Quality.MASTER, emptySet(), fullScript)
        assertEquals(Quality.MASTER, firstMaster)
        assertEquals(
            Quality.orderedHighToLow,
            SourceManager.qualityCascade(firstMaster, emptySet(), fullScript),
        )

        // Preferred = FLAC, empty trackQs — must NOT skip FLAC or K320!
        val firstFlac = SourceManager.pickPlayQuality(Quality.FLAC, emptySet(), fullScript)
        assertEquals(Quality.FLAC, firstFlac)
        assertEquals(
            listOf(Quality.FLAC, Quality.K320, Quality.K128),
            SourceManager.qualityCascade(firstFlac, emptySet(), fullScript),
        )
    }

    @Test
    fun qualityCascadeStepsDownToHighestScriptTierAtOrBelowPreferred() {
        val limitedScript = setOf(Quality.FLAC, Quality.K320, Quality.K128)
        val first = SourceManager.pickPlayQuality(Quality.MASTER, setOf(Quality.K128), limitedScript)
        assertEquals(Quality.FLAC, first)
        assertEquals(
            listOf(Quality.FLAC, Quality.K320, Quality.K128),
            SourceManager.qualityCascade(first, setOf(Quality.K128), limitedScript),
        )
    }

    @Test
    fun qualityCascadeIncludesFloor128kEvenIfScriptOmitsIt() {
        val flacOnly = setOf(Quality.FLAC)
        val first = SourceManager.pickPlayQuality(Quality.FLAC24, emptySet(), flacOnly)
        assertEquals(Quality.FLAC, first)
        assertEquals(
            listOf(Quality.FLAC, Quality.K128),
            SourceManager.qualityCascade(first, emptySet(), flacOnly),
        )
    }

    @Test
    fun qishuiDeviceIdIs19Digits() {
        repeat(10) {
            val id = QishuiProtocol.createDeviceId()
            assertTrue("Expected 19 digits, got $id", id.matches(Regex("^\\d{19}$")))
        }
    }

    @Test
    fun qishuiGuardGeneratesValidEcKeyCsrAndSignedHeaders() {
        val guard = QishuiProtocol.createGuard()
        val keyBytes = guard.privateKeyPkcs8B64.decodeBase64()?.toByteArray()
        assertNotNull(keyBytes)
        val privateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
        assertEquals("EC", privateKey.algorithm)

        val csrPem = guard.csrB64.decodeBase64()?.utf8().orEmpty()
        assertTrue(csrPem.startsWith("-----BEGIN CERTIFICATE REQUEST-----\n"))
        assertTrue(csrPem.trimEnd().endsWith("-----END CERTIFICATE REQUEST-----"))

        val headers = QishuiProtocol.buildGuardHeaders(
            ticket = "test-ticket",
            guardKeyB64 = guard.privateKeyPkcs8B64,
            guardCert = "test-cert",
            guardTsSign = "test-ts-sign",
            path = "/me/info/",
            timestampSec = 1_700_000_000L,
        )
        assertEquals("test-ticket", headers["access-token"])
        assertEquals("1", headers["bd-ticket-guard-version"])
        assertEquals("test-cert", headers["bd-ticket-guard-client-cert"])
        val clientData = headers["bd-ticket-guard-client-data"]?.decodeBase64()?.utf8().orEmpty()
        assertTrue(clientData.contains("\"ts_sign\":\"test-ts-sign\""))
        assertTrue(clientData.contains("\"req_content\":\"ticket,path,timestamp\""))
        assertTrue(clientData.contains("\"timestamp\":1700000000"))
        assertTrue(clientData.contains("\"req_sign\":\""))
    }

    @Test
    fun qishuiKrcToLrcStripsWordTimingsAndFormatsTimestamps() {
        val krc = """
            [12500,3200]<0,400,0>你<400,500,0>好<900,800,0>世界
            [65040,2100]<0,500,0>汽水<500,600,0>音乐
        """.trimIndent()
        val lrc = QishuiProtocol.krcToLrc(krc)
        assertEquals(
            "[00:12.50]你好世界\n[01:05.04]汽水音乐\n",
            lrc,
        )
    }

    @Test
    fun qishuiParseExpiryMsHandlesAllFormats() {
        val now = 1_700_000_000_000L
        assertEquals(1_700_050_000_000L, QishuiProtocol.parseExpiryMs(1_700_050_000_000L, now))
        assertEquals(1_700_050_000_000L, QishuiProtocol.parseExpiryMs(1_700_050_000L, now))
        assertEquals(now + 3600_000L, QishuiProtocol.parseExpiryMs(3600, now))
        assertEquals(now + 6L * 3600_000L, QishuiProtocol.parseExpiryMs(null, now))
    }

    @Test
    fun displayQualityPreservesMasterFor24BitFlacAndStillClampsLowerFormats() {
        val flac24_96 = com.walkman.tv.playback.AudioSpec("FLAC", 96_000, 24, null)
        val flac24_48 = com.walkman.tv.playback.AudioSpec("FLAC", 48_000, 24, null)
        val flac24_192 = com.walkman.tv.playback.AudioSpec("FLAC", 192_000, 24, null)
        val flac16_44 = com.walkman.tv.playback.AudioSpec("FLAC", 44_100, 16, null)
        val mp3_320 = com.walkman.tv.playback.AudioSpec("MP3", 44_100, null, 320)

        assertEquals(Quality.MASTER, com.walkman.tv.playback.displayQuality(Quality.MASTER, flac24_96))
        assertEquals(Quality.MASTER, com.walkman.tv.playback.displayQuality(Quality.MASTER, flac24_48))
        assertEquals(Quality.MASTER, com.walkman.tv.playback.displayQuality(Quality.MASTER, flac24_192))
        assertEquals(Quality.FLAC, com.walkman.tv.playback.displayQuality(Quality.MASTER, flac16_44))
        assertEquals(Quality.K320, com.walkman.tv.playback.displayQuality(Quality.MASTER, mp3_320))
        // Never promote a lower claimed tier.
        assertEquals(Quality.HIRES, com.walkman.tv.playback.displayQuality(Quality.HIRES, flac24_192))
        assertEquals(Quality.FLAC, com.walkman.tv.playback.displayQuality(Quality.FLAC, flac24_96))
    }

    @Test
    fun qishuiDecodeMediaUrlHandlesPlainAndBase64Urls() {
        val plain = "https://v3-luna.douyinvod.com/audio.m4a"
        val b64 = java.util.Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))
        assertEquals(plain, QishuiProtocol.decodeMediaUrl("", b64))
        assertEquals(plain, QishuiProtocol.decodeMediaUrl(plain))
        assertEquals("https://cdn.example.com/a.mp3", QishuiProtocol.decodeMediaUrl("//cdn.example.com/a.mp3"))
        assertEquals(null, QishuiProtocol.decodeMediaUrl("", "not-a-url"))
    }

    @Test
    fun qishuiAuthRetryCodesMatchUpstreamList() {
        listOf(28001003, 28001007, 28001008, 10007).forEach { code ->
            assertTrue("Expected $code to trigger auth refresh", QishuiProtocol.isAuthErrorCode(code))
        }
        listOf(0, 404, 500, 28001001).forEach { code ->
            assertTrue("Expected $code NOT to trigger auth refresh", !QishuiProtocol.isAuthErrorCode(code))
        }
    }

    @Test
    fun qishuiEncryptedAudioDetectsAllUpstreamFieldVariants() {
        assertTrue(QishuiProtocol.isEncryptedAudio(org.json.JSONObject("""{"encrypt_info":{"encrypt":true}}""")))
        assertTrue(QishuiProtocol.isEncryptedAudio(org.json.JSONObject("""{"encrypt_info":{"spade_a":"abc"}}""")))
        assertTrue(QishuiProtocol.isEncryptedAudio(org.json.JSONObject("""{"encrypt_info":{"SpadeA":"abc"}}""")))
        assertTrue(QishuiProtocol.isEncryptedAudio(org.json.JSONObject("""{"spade_a":"abc"}""")))
        assertTrue(QishuiProtocol.isEncryptedAudio(org.json.JSONObject("""{"SpadeA":"abc"}""")))
        assertTrue(QishuiProtocol.isEncryptedAudio(org.json.JSONObject("""{"PlayAuth":"xyz"}""")))
        assertTrue(QishuiProtocol.isEncryptedAudio(org.json.JSONObject("""{"play_auth":"xyz"}""")))
        assertTrue(QishuiProtocol.isEncryptedAudio(org.json.JSONObject("""{"Encrypt":1}""")))
        assertTrue(
            !QishuiProtocol.isEncryptedAudio(
                org.json.JSONObject("""{"main_url":"https://cdn.example/a.m4a","encrypt_info":{"encrypt":false}}"""),
            ),
        )
    }

    @Test
    fun qishuiQualityRankMapsKnownTiers() {
        assertEquals(3, QishuiProtocol.qualityRank("hi_res"))
        assertEquals(3, QishuiProtocol.qualityRank("HIRES"))
        assertEquals(2, QishuiProtocol.qualityRank("lossless"))
        assertEquals(1, QishuiProtocol.qualityRank("higher"))
        assertEquals(1, QishuiProtocol.qualityRank("highest"))
        assertEquals(0, QishuiProtocol.qualityRank("medium"))
        assertEquals(0, QishuiProtocol.qualityRank(null))
    }
}
