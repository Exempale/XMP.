package io.exempale.provider

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class CollectionRegressionTest {
    private val paths = mutableListOf<String>()

    private fun mock(vararg replies: String): OkHttpClient {
        val bodies = replies.iterator()
        return OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            paths.add(request.url.encodedPath)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bodies.next().toResponseBody()).build()
        }.build()
    }

    private fun spotify(vararg replies: String) = Spotify("", mock(*replies)) { "fixture" }
    private fun soundcloud(vararg replies: String) = Soundcloud("", null, mock(*replies)) { "fixture" }

    private suspend fun expectIncomplete(block: suspend () -> Unit) {
        try {
            block()
            fail("Incomplete snapshot was accepted")
        } catch (_: ProviderException) {}
    }

    @Test fun urnsKeepExistingAccountAndTrackKeys() = runBlocking {
        val api = soundcloud(
            """{"urn":"soundcloud:users:4294967297"}""",
            """{"collection":[{"urn":"soundcloud:tracks:5000000000"}],"next_href":"/me/likes/tracks?cursor=2"}""",
            """{"collection":[{"track":{"id":12},"created_at":"2020-01-01T00:00:00Z"}]}""",
            """[{"urn":"soundcloud:playlists:42","title":"Test"}]"""
        )
        assertEquals("4294967297", api.account())
        assertEquals(mapOf("5000000000" to null, "12" to 1577836800000L), api.entries("me"))
        assertEquals("42", api.playlists("me").single().kind)
    }

    @Test fun soundcloudPlaylistReadsAllPagesAndOrdersDetails() = runBlocking {
        val api = soundcloud(
            """{"collection":[{"urn":"soundcloud:tracks:32"}],"next_href":"https://api.soundcloud.com/playlists/8/tracks?page=2"}""",
            """{"collection":[{"urn":"soundcloud:tracks:42","title":"B","user":{"urn":"soundcloud:users:6","username":"Artist"}}]}""",
            """[{"urn":"soundcloud:tracks:32","title":"A"}]"""
        )
        val list = api.playlist("me", "8")
        assertEquals(listOf("A", "B"), list.map { it.title })
        assertEquals("6", list.last().performers.single().id)
        assertEquals(listOf("/playlists/8/tracks", "/playlists/8/tracks", "/tracks"), paths)
    }

    @Test fun directHistoryAndArrayOfRelatedTracksWork() = runBlocking {
        val api = soundcloud(
            """[{"urn":"soundcloud:tracks:1","title":"One"}]""",
            """[{"urn":"soundcloud:tracks:2","title":"Two"}]"""
        )
        assertEquals("2", api.wave().single().id)
        assertEquals(listOf("/me/recently-played/tracks", "/tracks/1/related"), paths)
    }

    @Test fun soundcloudRejectsIncompleteSnapshotsBeforeRemovingLikes() = runBlocking {
        for (page in listOf(
            """{"collection":[{"kind":"track","urn":"soundcloud:users:1"}]}""",
            """{"collection":[null]}""", """{"collection":[],"next_href":"/more"}""",
            """{"collection":[],"total":42}""", """{}"""
        )) expectIncomplete { soundcloud(page).entries("me") }
        assertTrue(soundcloud("""{"collection":[]}""").entries("me").isEmpty())
    }

    @Test fun spotifyBrokenPagesCannotClearTheLibrary() = runBlocking {
        val repeat = """{"items":[{"track":{"id":"a"}}],"next":"same"}"""
        expectIncomplete { spotify(repeat, repeat).entries("me") }
        for (page in listOf(
            """{"items":[],"next":"page2"}""", """{"items":[],"total":3}""",
            """{"items":[{}]}""", """{"items":[null,{"track":null}]}""", """{"items":[],"offset":2}""",
            """{"items":[{"track":{"name":"bad"}}]}"""
        )) expectIncomplete { spotify(page).entries("me") }
        assertTrue(spotify("""{"items":[],"total":0}""").entries("me").isEmpty())
    }

    @Test fun spotifyUnknownPlanDoesNotTriggerFreeOffer() = runBlocking {
        assertNull(spotify("""{"product":"unknown"}""", "{}").premium())
        assertEquals(true, spotify("""{"product":"premium"}""").premium())
        assertEquals(false, spotify("""{"product":"free"}""").premium())
    }
}
