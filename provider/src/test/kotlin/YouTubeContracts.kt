package io.exempale.provider

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class YouTubeContracts {
    private fun playerClient(body: String, code: Int = 200) = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        assertEquals("/youtubei/v1/player", req.url.encodedPath)
        assertEquals("67", req.header("X-Youtube-Client-Name"))
        assertEquals("https://music.youtube.com", req.header("Origin"))
        assertEquals("SAPISID=fixture", req.header("Cookie"))
        assertTrue(req.header("Authorization").orEmpty().startsWith("SAPISIDHASH "))
        val data = okio.Buffer().also { req.body!!.writeTo(it) }.readUtf8()
        assertTrue(data.contains("WEB_REMIX"))
        assertTrue(data.contains("signatureTimestamp"))
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
            .code(code).message("response").body(body.toResponseBody()).build()
    }.build()

    @Test
    fun signedPlayerUsesWebSessionAndRespectsQuality() = runBlocking {
        val client = playerClient("""{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[
            {"mimeType":"audio/mp4","bitrate":128000,"url":"https://a.googlevideo.com/low"},
            {"mimeType":"audio/webm","bitrate":159000,"url":"https://a.googlevideo.com/high"},
            {"mimeType":"audio/mp4","bitrate":128000,"url":"https://a.googlevideo.com.invalid/wrong"},
            {"mimeType":"video/mp4","bitrate":128000,"url":"https://a.googlevideo.com/video"}
        ]}}""")
        val api = YouTubeMusic("SAPISID=fixture", client) { error("Unexpected fallback") }
        assertEquals(listOf("https://a.googlevideo.com/low"), api.files("abc123xyz00", "low", listOf("m4a","opus")))
        assertEquals(listOf("opus", "m4a"), api.downloadInfo("abc123xyz00").map { it.codec })
    }

    @Test
    fun playerWithoutDirectUrlUsesPublicAudioForSameId() = runBlocking {
        val client = playerClient("""{"playabilityStatus":{"status":"OK"}}""")
        val api = YouTubeMusic("SAPISID=fixture", client) { id ->
            assertEquals("abc123xyz00", id)
            listOf(AudioVariant("opus", 160, "https://a.googlevideo.com/audio", false, "yt"))
        }
        assertEquals("https://a.googlevideo.com/audio", api.files("abc123xyz00","hq",listOf("opus")).single())
    }

    @Test
    fun deniedPlayerDoesNotRetryAnonymously() = runBlocking {
        val client = playerClient("""{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Please sign in"}}""")
        val api = YouTubeMusic("SAPISID=fixture", client) { throw AssertionError("Unexpected fallback") }
        val error = runCatching { api.downloadInfo("abc123xyz00") }.exceptionOrNull() as ProviderException
        assertEquals(401, error.statusCode)
        assertTrue(error.message!!.contains("вход"))
    }

    @Test
    fun cookieOrderDoesNotChangeSigningPreference() {
        assertEquals("first", YouTubeMusic.sapisid("__Secure-3PAPISID=other; SAPISID=first"))
        assertEquals("other", YouTubeMusic.sapisid("SAPISID=; __Secure-3PAPISID=other"))
        assertNull(YouTubeMusic.sapisid("NOTSAPISID=bad"))
    }

    @Test
    fun reorderingWebCookiesPreservesLibraryBinding() = runBlocking {
        val old = YouTubeMusic("__Secure-3PAPISID=other; SAPISID=first").account()
        assertTrue(YouTubeMusic("SAPISID=first; __Secure-3PAPISID=other").containsSessionKey(old))
        assertFalse(YouTubeMusic("SAPISID=unrelated").containsSessionKey(old))
    }

    private fun playlistClient(last: String): OkHttpClient {
        var requests = 0
        val first = """{"recommendations":{"nextContinuationData":{"continuation":"wrong"}},
            "musicPlaylistShelfRenderer":{"contents":[
              {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"abc123xyz00"},
               "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"First"}]}}}]}},
              {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"right"}}}}
            ]}}"""
        return OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val data = okio.Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            if (++requests == 1) assertTrue(data.contains("VLLM"))
            else assertTrue(data.contains("right"))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body((if (requests == 1) first else last).toResponseBody()).build()
        }.build()
    }

    @Test
    fun likesUsePlaylistContinuationOnly() = runBlocking {
        val client = playlistClient("""{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[
            {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"xyz123abc00"},
             "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Second"}]}}}]}}
        ]}}]}""")
        assertEquals(listOf("abc123xyz00", "xyz123abc00"), YouTubeMusic("", client).entries("").keys.toList())
    }

    @Test
    fun invalidSecondPageCannotRemoveRemainingLikes() = runBlocking {
        val api = YouTubeMusic("", playlistClient("""{"responseContext":{}}"""))
        assertTrue(runCatching { api.entries("") }.exceptionOrNull() is ProviderException)
    }

    @Test
    fun youtubePromotesSmallCoversAndPreservesAspectRatio() {
        assertEquals("https://lh3.googleusercontent.com/art=w1080-h607-p",
            youtubeCoverUrl("https://lh3.googleusercontent.com/art=w160-h90-p"))
        val large = "https://lh3.googleusercontent.com/art=w1200-h1200-p"
        assertEquals(large, youtubeCoverUrl(large))
        val foreign = "https://example.org/art=w60-h60-p"
        assertEquals(foreign, youtubeCoverUrl(foreign))
    }

    @Test
    fun artistCatalogOpensTheSongsPlaylistUsingItsBrowseParams() = runBlocking {
        val track = """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"abc123xyz00"},
            "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Track"}]}}}]}}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val json = if (body.contains("UCartist")) {
                """{"musicShelfRenderer":{"contents":[$track],"bottomEndpoint":{
                    "browseEndpoint":{"browseId":"VLsongs","params":"listParams"}}}}"""
            } else {
                assertTrue(body.contains("VLsongs") && body.contains("listParams"))
                """{"musicPlaylistShelfRenderer":{"contents":[$track,${track.replace("abc123xyz00", "next1234567")}]}}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(json.toResponseBody()).build()
        }.build()
        assertEquals(listOf("abc123xyz00", "next1234567"), YouTubeMusic("", client).artistCatalog("UCartist").map { it.id })
    }

    @Test
    fun immersiveHeaderAndSeparateAlbumColumn() = runBlocking {
        val body = """{"header":{"musicImmersiveHeaderRenderer":{"title":{"runs":[{"text":"METAN"}]}}},
          "musicShelfRenderer":{"contents":[{"musicResponsiveListItemRenderer":{
          "playlistItemData":{"videoId":"abc123xyz00"},"flexColumns":[
          {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Шнурки"}]}}},
          {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"METAN","navigationEndpoint":{"browseEndpoint":{"browseId":"UCmetan"}}}]}}},
          {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"56M plays"}]}}},
          {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Release","navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_release"}}}]}}}
          ]}}]}}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val page = YouTubeMusic("", http).artist("UCmetan")
        assertEquals("METAN", page.artist.name)
        assertEquals("Шнурки", page.tracks.single().title)
        assertEquals("Release", page.tracks.single().album)
        assertEquals("UCmetan", page.tracks.single().performers.single().id)
    }

    private val response = """
        {"contents":{"musicCardShelfRenderer":{"title":{"runs":[{"text":"Artist","navigationEndpoint":{"browseEndpoint":{"browseId":"UCartist"}}}]},"subtitle":{"runs":[{"text":"Artist"}]},"contents":[
          {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"abc123xyz00"},
            "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Track"}]}}},
              {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song"},{"text":" • "},{"text":"3:45"}]}}}]}},
          {"musicResponsiveListItemRenderer":{"navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_album"}},
            "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Album title"}]}}},
              {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Album • Artist • 2026"}]}}}]}},
          {"musicResponsiveListItemRenderer":{"overlay":{"musicItemThumbnailOverlayRenderer":{"content":{"musicPlayButtonRenderer":{"playNavigationEndpoint":{"watchEndpoint":{"videoId":"other123456"}}}}}},
            "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Another track"}]}}},
              {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Other artist","navigationEndpoint":{"browseEndpoint":{"browseId":"UCother"}}},{"text":" • "},{"text":"Album","navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_other"}}},{"text":" • "},{"text":"4:12"}]}}}]}}
        ]}}}
    """.trimIndent()

    @Test
    fun modernSearchReturnsSongsArtistsAlbumsAndDurations() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("/youtubei/v1/search", chain.request().url.encodedPath)
            assertEquals("json", chain.request().url.queryParameter("alt"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(response.toResponseBody()).build()
        }.build()
        val results = YouTubeMusic("", client).search("test")
        assertEquals(listOf("abc123xyz00", "other123456"), results.songs.map { it.id })
        assertEquals(listOf(225000L, 252000L), results.songs.map { it.ms })
        assertEquals(listOf("Artist", "Other artist"), results.songs.map { it.artist })
        assertEquals("MPREb_other", results.songs.last().albumId)
        assertEquals("UCartist", results.artists.first().id)
        assertEquals("MPREb_album", results.albums.single().id)
    }

    @Test
    fun expiredSessionStillAllowsPublicSearch() = runBlocking {
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            val req = chain.request()
            if (requests == 1) assertNotNull(req.header("Cookie"))
            else assertNull(req.header("Cookie"))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(if (requests == 1) 403 else 200).message("response")
                .body((if (requests == 1) "{}" else response).toResponseBody()).build()
        }.build()
        assertTrue(YouTubeMusic("SAPISID=fixture", client).search("test").songs.isNotEmpty())
        assertEquals(2, requests)
    }
}
