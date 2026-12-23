package io.exempale.provider

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SpotifyContracts {
    private val requests = mutableListOf<Request>()

    private fun api(vararg responses: String): Spotify {
        val fixtures = responses.iterator()
        return Spotify("fixture", OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val body = if (request.url.host == "open.spotify.com")
                """{"accessToken":"fixture-token","accessTokenExpirationTimestamp":9999999999999}"""
            else fixtures.next()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build())
    }

    @Test
    fun savedTracksAndPlaylistSkipNullEntriesAndKeepBothFormats() = runBlocking {
        val page = """{"next":null,"items":[null,{"item":{"id":"a","name":"First"}},{"track":{"id":"b","name":"Second"}}]}"""
        val client = api(page, page)
        assertEquals(listOf("a", "b"), client.entries("me").keys.toList())
        assertEquals(listOf("a", "b"), client.playlist("me", "abc").map { it.id })
    }

    @Test
    fun catalogUsesEndpointAndCompleteSavedTrackPagination() = runBlocking {
        val client = api(
            """{"id":"account"}""",
            """{"next":"next-page","items":[{"track":{"id":"a","name":"First","external_ids":{"isrc":"CODE1"}}}]}""",
            """{"next":null,"items":[{"track":{"id":"b","name":"Second"}}]}""",
            """{"tracks":{"items":[{"id":"abc","name":"Match"}]},"artists":{"items":[]},"albums":{"items":[]}}"""
        )
        assertEquals("account", client.account())
        assertEquals(listOf("a", "b"), client.entries("account").keys.toList())
        assertEquals("CODE1", client.details(listOf("a")).single().isrc)
        assertEquals("abc", client.search("Match", 2).songs.single().id)
        assertEquals(listOf("/v1/me", "/v1/me/tracks", "/v1/me/tracks", "/v1/search"),
            requests.filter { it.url.host == "api.spotify.com" }.map { it.url.encodedPath })
        assertEquals("1", requests[3].url.queryParameter("offset"))
        assertEquals("20", requests.last().url.queryParameter("offset"))
    }

    @Test
    fun spotifyConnectAndLibraryChangesUseCorrectEndpoints() = runBlocking {
        val client = api("{}", "{}", "{}")
        client.change("account", "abc", true)
        client.startPlayback(listOf("abc", "def"))
        client.addToQueue("ghi")
        val calls = requests.filter { it.url.host == "api.spotify.com" }
        assertEquals("/v1/me/library", calls[0].url.encodedPath)
        assertEquals("spotify:track:abc", calls[0].url.queryParameter("uris"))
        assertEquals("/v1/me/player/play", calls[1].url.encodedPath)
        val buffer = Buffer()
        calls[1].body!!.writeTo(buffer)
        assertEquals("""{"uris":["spotify:track:abc","spotify:track:def"]}""", buffer.readUtf8())
        assertEquals("/v1/me/player/queue", calls[2].url.encodedPath)
        assertEquals("spotify:track:ghi", calls[2].url.queryParameter("uri"))
    }

    @Test
    fun offlinePlaylistCreatesPrivatePlaylistAndAddsTrack() = runBlocking {
        val client = api(
            """{"id":"account"}""",
            """{"next":null,"items":[]}""",
            """{"id":"playlist123"}""",
            """{"next":null,"items":[]}""",
            """{"snapshot_id":"new"}"""
        )
        assertEquals("playlist123", client.offlinePlaylist("abc"))
        val calls = requests.filter { it.url.host == "api.spotify.com" }
        assertEquals(listOf("/v1/me", "/v1/me/playlists", "/v1/me/playlists",
            "/v1/playlists/playlist123/items", "/v1/playlists/playlist123/items"), calls.map { it.url.encodedPath })
        val buffer = Buffer()
        calls[2].body!!.writeTo(buffer)
        assertTrue(buffer.readUtf8().contains("\"public\":false"))
    }

    @Test
    fun premiumAudioUsesEmbeddedTransportAndRequestedQuality() = runBlocking {
        val previous = SpotifyBridge.audio
        var requested = ""
        SpotifyBridge.audio = object : SpotifyAudio {
            override suspend fun stream(id: String, quality: String): String {
                requested = "$id:$quality"
                return "xmp-spotify://track/$id?quality=$quality"
            }
            override suspend fun cache(id: String, quality: String, progress: suspend (Long) -> Unit): Long {
                progress(128)
                return 128
            }
            override suspend fun disconnect() {}
        }
        try {
            val client = api()
            assertEquals(listOf("xmp-spotify://track/abc?quality=nq"),
                client.files("abc", "nq", listOf("ogg_vorbis")))
            assertEquals("abc:nq", requested)
            assertTrue(client.files("abc", "hq", listOf("mp3")).isEmpty())
            assertTrue(requests.isEmpty())
        } finally {
            SpotifyBridge.audio = previous
        }
    }

    @Test
    fun isrcOverridesAmbiguousMetadata() {
        val one = Remote("a", "Name", "Artist", "", null, 1000, null, null, isrc = "code")
        val same = one.copy(id = "b", title = "Other title", isrc = "CODE")
        val different = one.copy(id = "c", isrc = "different")
        assertEquals(same, TrackMatch.best(one, listOf(different, same)))
        assertNull(TrackMatch.best(one, listOf(different)))
    }
}
