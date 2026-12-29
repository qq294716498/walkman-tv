package com.walkman.tv.source.catalog

import com.walkman.tv.cloud.NeteaseWeApi
import com.walkman.tv.data.model.Quality
import com.walkman.tv.data.model.SonglistInfo
import com.walkman.tv.data.model.SourceID
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class CatalogUpgradeTest {

    @Test
    fun neteaseEapiMatchesReferenceVectorAndDecryptsCleanly() {
        val path = "/api/cloudsearch/pc"
        val payload = """{"s":"周杰伦","type":1,"limit":30,"offset":0,"total":true}"""
        val expected =
            "2B5D64177AA6460FBAA3DCB1285E28954BBB4F7556E09B0FB25750F12398BB50" +
                "61D31369B8FFA4BFF59E3B4A9103C9EFC4A9F27F2EB9646649834AF9158B1E0F" +
                "71DBD3CC997DFEF79355B5E4F135EA41F6C9325330D2B6D9F1BF1996DF85F3B5" +
                "707896F3ED0FF45B56C9EA35C709735AC899E8170CE9A9515925EE1ED1194199" +
                "3B7348FD914B6C1D661B7662F9C52BF5"
        val actual = NeteaseWeApi.encodeEapi(path, payload)
        assertEquals(expected, actual)

        // Round-trip AES-128-ECB decrypt check
        val cipherBytes = ByteArray(actual.length / 2) { i ->
            actual.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec("e82ckenh8dichen8".toByteArray(Charsets.UTF_8), "AES"))
        val plain = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        assertTrue(plain.startsWith("$path-36cd479b6b5-$payload-36cd479b6b5-"))
    }

    @Test
    fun qqZzcSignMatchesNodeReferenceVectorsAndSearchIdFormat() {
        assertEquals(
            "zzcf0e03e5gx4qeiq5cfgdyqwu7sdqfsb5fro3aa45053",
            qqZzcSign(""),
        )
        assertEquals(
            "zzc3b690388jne9dre6zljfottyqohqz5d00b978607",
            qqZzcSign("""{"comm":{"ct":"19"},"req":{"method":"DoSearchForQQMusicDesktop"}}"""),
        )
        repeat(10) {
            val id = generateQqSearchId()
            assertTrue("Unexpected QQ searchid format: $id", id.matches(Regex("^[0-9A-F]{32}\\d{5}$")))
        }
    }

    @Test
    fun kugouShortLinkParserExtractsCollectionChainAndSpecialId() {
        val withChain = parseKugouShortLinkTarget(
            "https://m3ws.kugou.com/share/index.php?chain=abc123&global_collection_id=collection_3_2122406585_2_0",
        )
        assertEquals("collection_3_2122406585_2_0", withChain.collectionId)
        assertEquals("abc123", withChain.chain)
        assertNull(withChain.specialId)

        val special = parseKugouShortLinkTarget("https://www.kugou.com/yy/special/single/1067062.html?from=share")
        assertNull(special.collectionId)
        assertEquals("1067062", special.specialId)
    }

    @Test
    fun kugouSearchUsesAndroidFilterAndExtractsAlbumAudioId() = runBlocking {
        val seenUrls = mutableListOf<String>()
        val http = mockHttp { req ->
            seenUrls += req.url.toString()
            jsonResponse(
                req,
                """
                {
                  "data": {
                    "lists": [
                      {
                        "FileHash": "HASH1",
                        "Audioid": 1001,
                        "MixSongID": 998877,
                        "AlbumID": "555",
                        "SongName": "<em>晴天</em>",
                        "SingerName": "周杰伦",
                        "AlbumName": "叶惠美",
                        "Duration": 269,
                        "FileSize": 4300000,
                        "HQFileSize": 10700000,
                        "SQFileSize": 31000000,
                        "ResFileSize": 62000000,
                        "MvHash": "MV1",
                        "Image": "http://img.kugou.com/{size}/cover.jpg"
                      }
                    ]
                  }
                }
                """.trimIndent(),
            )
        }
        val tracks = Catalogs(http).search(SourceID.KG, "晴天", 1)
        assertEquals(1, tracks.size)
        assertTrue(seenUrls.single().contains("platform=AndroidFilter"))
        assertEquals("998877", tracks[0].extras["albumAudioId"])
        assertEquals("HASH1", tracks[0].extras["hash"])
        assertEquals("晴天", tracks[0].name)
        assertEquals(listOf(Quality.K128, Quality.K320, Quality.FLAC, Quality.FLAC24), tracks[0].qualities)
    }

    @Test
    fun neteaseSearchPrefersSingleRequestEapiAndFallsBackToLegacy() = runBlocking {
        val eapiCalls = mutableListOf<String>()
        val eapiHttp = mockHttp { req ->
            eapiCalls += req.url.toString()
            assertTrue(req.url.toString().contains("interface3.music.163.com/eapi/cloudsearch/pc"))
            assertTrue(requestBodyText(req).startsWith("params="))
            jsonResponse(
                req,
                """
                {
                  "code": 200,
                  "result": {
                    "songs": [
                      {
                        "id": 186016,
                        "name": "晴天",
                        "ar": [{"id": 6452, "name": "周杰伦"}],
                        "al": {"id": 18905, "name": "叶惠美", "picUrl": "https://p1.music.126.net/cover.jpg"},
                        "dt": 269000,
                        "h": {"br": 320000},
                        "sq": {"br": 999000},
                        "hr": {"br": 1999000},
                        "mv": 5302271
                      }
                    ]
                  }
                }
                """.trimIndent(),
            )
        }
        val eapiTracks = Catalogs(eapiHttp).search(SourceID.WY, "晴天", 1)
        assertEquals(1, eapiCalls.size) // Single request: no /api/song/detail needed
        assertEquals(1, eapiTracks.size)
        assertEquals("186016", eapiTracks[0].songmid)
        assertEquals("https://p1.music.126.net/cover.jpg", eapiTracks[0].picURL)
        assertEquals(269, eapiTracks[0].duration)
        assertEquals("5302271", eapiTracks[0].extras["mvId"])
        assertEquals(listOf(Quality.K128, Quality.K320, Quality.FLAC, Quality.HIRES), eapiTracks[0].qualities)

        // Fallback test when EAPI returns HTTP 500
        val fallbackCalls = mutableListOf<String>()
        val fallbackHttp = mockHttp { req ->
            val u = req.url.toString()
            fallbackCalls += u
            when {
                u.contains("/eapi/cloudsearch/pc") -> errorResponse(req, 500)
                u.contains("/api/search/get") -> jsonResponse(
                    req,
                    """{"result":{"songs":[{"id":186016,"name":"晴天","artists":[{"name":"周杰伦"}],"album":{"id":18905,"name":"叶惠美"},"duration":269000}]}}""",
                )
                u.contains("/api/song/detail") -> jsonResponse(
                    req,
                    """{"songs":[{"id":186016,"album":{"picUrl":"https://fallback/cover.jpg"},"hMusic":{},"sqMusic":{},"mvid":99}]}""",
                )
                else -> errorResponse(req, 404)
            }
        }
        val fallbackTracks = Catalogs(fallbackHttp).search(SourceID.WY, "晴天", 1)
        assertEquals(3, fallbackCalls.size)
        assertEquals("https://fallback/cover.jpg", fallbackTracks[0].picURL)
        assertEquals("99", fallbackTracks[0].extras["mvId"])
    }

    @Test
    fun qqSearchUsesSignedDesktopApiAndFallsBackToLite() = runBlocking {
        var verifiedSign = false
        val desktopHttp = mockHttp { req ->
            val url = req.url.toString()
            val body = requestBodyText(req)
            val sign = req.url.queryParameter("sign")
            assertEquals(qqZzcSign(body), sign)
            assertTrue(url.contains("u.y.qq.com/cgi-bin/musics.fcg"))
            assertTrue(body.contains("DoSearchForQQMusicDesktop"))
            verifiedSign = true
            jsonResponse(
                req,
                """
                {
                  "code": 0,
                  "music.search.SearchCgiService": {
                    "code": 0,
                    "data": {
                      "body": {
                        "song": {
                          "list": [
                            {
                              "id": 97773,
                              "mid": "0039MnYb0qxYhV",
                              "title": "晴天",
                              "interval": 269,
                              "singer": [{"name": "周杰伦", "mid": "0025NhlN2yWrP4"}],
                              "album": {"id": 8220, "name": "叶惠美", "mid": ""},
                              "file": {
                                "media_mid": "0039MnYb0qxYhV",
                                "size_128mp3": 4300000,
                                "size_320mp3": 10700000,
                                "size_flac": 31000000,
                                "size_hires": 60000000
                              },
                              "mv": {"vid": "u0015abc"}
                            }
                          ]
                        }
                      }
                    }
                  }
                }
                """.trimIndent(),
            )
        }
        val tracks = Catalogs(desktopHttp).search(SourceID.TX, "晴天", 1)
        assertTrue(verifiedSign)
        assertEquals(1, tracks.size)
        assertEquals("晴天", tracks[0].name)
        assertEquals(
            "https://y.gtimg.cn/music/photo_new/T001R300x300M0000025NhlN2yWrP4.jpg",
            tracks[0].picURL,
        )
        assertEquals(listOf(Quality.K128, Quality.K320, Quality.FLAC, Quality.FLAC24), tracks[0].qualities)

        // Fallback to DoSearchForQQMusicLite
        val fallbackHttp = mockHttp { req ->
            if (req.url.toString().contains("musics.fcg")) {
                errorResponse(req, 502)
            } else {
                assertTrue(requestBodyText(req).contains("DoSearchForQQMusicLite"))
                jsonResponse(
                    req,
                    """{"req":{"data":{"body":{"item_song":[{"id":1,"mid":"MID1","name":"稻香","singer":[{"name":"周杰伦"}],"album":{"mid":"ALB1"},"file":{"size_128mp3":100}}]}}}}""",
                )
            }
        }
        val fallbackTracks = Catalogs(fallbackHttp).search(SourceID.TX, "稻香", 1)
        assertEquals(1, fallbackTracks.size)
        assertEquals("稻香", fallbackTracks[0].name)
    }

    @Test
    fun kugouBoardExtractsAlbumAudioId() = runBlocking {
        val http = mockHttp { req ->
            jsonResponse(
                req,
                """
                {
                  "data": {
                    "info": [
                      {
                        "hash": "RANKHASH1",
                        "audio_id": 222,
                        "album_audio_id": 777666,
                        "album_id": "333",
                        "songname": "七里香",
                        "duration": 299,
                        "filesize": 1000,
                        "authors": [{"author_name": "周杰伦", "sizable_avatar": "http://img/{size}.jpg"}]
                      }
                    ]
                  }
                }
                """.trimIndent(),
            )
        }
        val board = requireNotNull(Boards(http).serviceFor(SourceID.KG))
        val tracks = board.fetchTracks("8888", 1)
        assertEquals(1, tracks.size)
        assertEquals("777666", tracks[0].extras["albumAudioId"])
    }

    @Test
    fun kugouSonglistUsesZlistGlobalSpecialAndSpecialSongFallbacks() = runBlocking {
        val audioResolvePayload =
            """{"data":[[{"songname":"夜曲","author_name":"周杰伦","base":{"album_audio_id":888111},"album_info":{"album_id":"42","album_name":"十一月的萧邦"},"audio_info":{"hash":"AABBCC","audio_id":5001,"timelength":226000,"filesize":1000,"filesize_flac":20000}}]]}"""

        // 1. collection_ fallback to Android-signed pubsongscdn.tx.kugou.com when getFileInfo fails
        val txHits = mutableListOf<String>()
        val collectionHttp = mockHttp { req ->
            val u = req.url.toString()
            when {
                u.contains("getFileInfo") -> errorResponse(req, 500)
                u.contains("pubsongscdn.tx.kugou.com/v2/get_other_list_file") -> {
                    txHits += u
                    jsonResponse(req, """{"data":{"count":1,"info":[{"hash":"aabbcc"}]}}""")
                }
                u.contains("gateway.kugou.com/v2/album_audio/audio") -> jsonResponse(req, audioResolvePayload)
                else -> errorResponse(req, 404)
            }
        }
        val songlistSvc = requireNotNull(Songlists(collectionHttp).serviceFor(SourceID.KG))
        val collectionDetail = songlistSvc.fetchDetail(
            SonglistInfo(id = "collection_3_2122406585_2_0", source = SourceID.KG, name = "概念歌单", author = ""),
        )
        assertEquals(1, txHits.size)
        assertTrue(txHits.single().contains("signature="))
        assertEquals(1, collectionDetail.tracks.size)
        assertEquals("888111", collectionDetail.tracks[0].extras["albumAudioId"])

        // 2. Numeric special ID fallback to mobilecdnbj v3/special/song when HTML scrape has no global.data
        val apiHits = mutableListOf<String>()
        val specialHttp = mockHttp { req ->
            val u = req.url.toString()
            when {
                u.contains("/special/single/1067062-5-9999.html") -> jsonResponse(req, "<html>no data</html>")
                u.contains("mobilecdnbj.kugou.com/api/v3/special/song") -> {
                    apiHits += u
                    jsonResponse(req, """{"data":{"total":1,"info":[{"hash":"AABBCC"}]}}""")
                }
                u.contains("gateway.kugou.com/v2/album_audio/audio") -> jsonResponse(req, audioResolvePayload)
                else -> errorResponse(req, 404)
            }
        }
        val specialDetail = requireNotNull(Songlists(specialHttp).serviceFor(SourceID.KG)).fetchDetail(
            SonglistInfo(id = "1067062", source = SourceID.KG, name = "热门歌单", author = ""),
        )
        assertEquals(1, apiHits.size)
        assertEquals(1, specialDetail.tracks.size)
        assertEquals("夜曲", specialDetail.tracks[0].name)

        // 3. Short link with collection_ + chain uses m3ws zlist endpoint
        val zlistHits = mutableListOf<String>()
        val zlistHttp = mockHttp { req ->
            val u = req.url.toString()
            when {
                u.startsWith("https://t1.kugou.com/") -> Response.Builder()
                    .request(
                        req.newBuilder()
                            .url("https://m3ws.kugou.com/share/index.php?chain=c999&global_collection_id=collection_3_1_2_0")
                            .build(),
                    )
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("".toResponseBody("text/html".toMediaType()))
                    .build()
                u.contains("m3ws.kugou.com/v2/zlist/list") -> {
                    zlistHits += u
                    jsonResponse(
                        req,
                        """{"error_code":0,"data":{"info":[{"count":1,"name":"分享歌单","list_create_username":"Tester","pic":"http://p/{size}.jpg"}],"list":{"info":[{"hash":"AABBCC"}]}}}""",
                    )
                }
                u.contains("gateway.kugou.com/v2/album_audio/audio") -> jsonResponse(req, audioResolvePayload)
                else -> errorResponse(req, 404)
            }
        }
        val zlistDetail = requireNotNull(Songlists(zlistHttp).serviceFor(SourceID.KG)).fetchDetail(
            SonglistInfo(id = "https://t1.kugou.com/test123", source = SourceID.KG, name = "", author = ""),
        )
        assertEquals(1, zlistHits.size)
        assertEquals("分享歌单", zlistDetail.info.name)
        assertEquals("Tester", zlistDetail.info.author)
        assertEquals(1, zlistDetail.tracks.size)
    }

    private fun mockHttp(handler: (Request) -> Response): CatalogHttp {
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
        return CatalogHttp(client)
    }

    private fun jsonResponse(req: Request, body: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        .build()

    private fun errorResponse(req: Request, code: Int): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("ERR")
        .body("".toResponseBody("text/plain".toMediaType()))
        .build()

    private fun requestBodyText(req: Request): String {
        val body = req.body ?: return ""
        val buf = Buffer()
        body.writeTo(buf)
        return buf.readUtf8()
    }
}
