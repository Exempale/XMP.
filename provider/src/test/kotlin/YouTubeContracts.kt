package io.exempale.provider

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class YouTubeContracts {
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
