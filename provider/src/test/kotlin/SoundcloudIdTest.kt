package io.exempale.provider

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundcloudIdTest {
    private fun client(routes: (String) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val (code, body) = routes(chain.request().url.toString())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Denied")
                    .body(body.toResponseBody())
                    .build()
            }
            .build()

    @Test
    fun extractFindsUniqueIds() {
        val js =
            "var a={client_id:\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"},b={client_id:\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"},c={client_id:\"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\"}"
        assertEquals(
            listOf("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),
            SoundcloudId.extract(js),
        )
        assertEquals(emptyList<String>(), SoundcloudId.extract(null))
        assertEquals(emptyList<String>(), SoundcloudId.extract("client_id:\"short\""))
    }

    @Test
    fun assetUrlsAreAbsoluteAndUnique() {
        val html =
            "<script src=\"https://a-v2.sndcdn.com/assets/51-main.abc.js\">" +
                "<script src=\"//a-v2.sndcdn.com/assets/0.x.js\">" +
                "<script src=\"https://example.com/plain.js\">" +
                "<script src=\"https://a-v2.sndcdn.com/assets/51-main.abc.js\">"
        assertEquals(
            listOf(
                "https://a-v2.sndcdn.com/assets/51-main.abc.js",
                "https://a-v2.sndcdn.com/assets/0.x.js",
            ),
            SoundcloudId.assetUrls(html),
        )
    }

    @Test
    fun fetchPicksWorkingClientId() = runBlocking {
        val html =
            "<script src=\"https://a-v2.sndcdn.com/assets/1.js\"><script src=\"https://a-v2.sndcdn.com/assets/2.js\">"
        val c = client { url ->
            when {
                url == "https://soundcloud.com/" -> 200 to html
                url.startsWith("https://a-v2.sndcdn.com/assets/1.js") ->
                    200 to "{\"client_id\":\"cccccccccccccccccccccccccccccccc\"}"
                url.startsWith("https://a-v2.sndcdn.com/assets/2.js") ->
                    200 to "client_id = \"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\""
                url.contains("client_id=cccccccccccccccccccccccccccccccc") ->
                    200 to "{\"collection\":[]}"
                else -> 401 to ""
            }
        }
        assertEquals("cccccccccccccccccccccccccccccccc", SoundcloudId.fetch(c))
    }

    @Test
    fun fetchRejectsUnverifiedCandidates() = runBlocking {
        val html = "<script src=\"https://a-v2.sndcdn.com/assets/1.js\">"
        val c = client { url ->
            when {
                url == "https://soundcloud.com/" -> 200 to html
                url.startsWith("https://a-v2.sndcdn.com/assets/1.js") ->
                    200 to "{\"client_id\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"}"
                else -> 401 to ""
            }
        }
        val e = runCatching { SoundcloudId.fetch(c) }.exceptionOrNull()
        assertTrue(e is ProviderException && (e.message ?: "").contains("client_id"))
    }

    @Test
    fun fetchExplainsUnreachableSite() = runBlocking {
        val c = client { _ -> 500 to "" }
        val e = runCatching { SoundcloudId.fetch(c) }.exceptionOrNull()
        assertTrue(e is ProviderException && (e.message ?: "").contains("soundcloud.com"))
    }
}
