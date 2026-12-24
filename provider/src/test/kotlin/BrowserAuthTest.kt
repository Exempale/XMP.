package io.exempale.provider

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class BrowserAuthTest {
    private fun fixture(host: String, scheme: String, body: String): OkHttpClient {
        var count = 0
        return OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals(host, request.url.host)
            assertNull(request.header("Cookie"))
            assertNull(request.url.queryParameter("client_id"))
            val retry = count++ > 0
            assertEquals("$scheme $retry", request.header("Authorization"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (retry) 200 else 401).message("fixture").body(body.toResponseBody()).build()
        }.build()
    }

    @Test fun spotifyRefreshesAfterUnauthorized() = runBlocking {
        val client = fixture("api.spotify.com", "Bearer", """{"id":"test"}""")
        assertEquals("test", Spotify("", client) { it.toString() }.account())
    }

    @Test fun soundcloudAcceptsDirectLikesWithoutUsingReleaseDate() = runBlocking {
        val client = fixture("api.soundcloud.com", "OAuth",
            """{"collection":[{"kind":"track","id":13,"created_at":"2000-01-01T00:00:00Z"}]}""")
        val provider = Soundcloud("", null, client) { it.toString() }
        assertEquals(mapOf("13" to null), provider.entries("a"))
    }
}
