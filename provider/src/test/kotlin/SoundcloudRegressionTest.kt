package io.exempale.provider

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

class SoundcloudRegressionTest {
    private fun api(vararg replies: String): Soundcloud {
        val bodies = replies.iterator()
        return Soundcloud("test", null, OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bodies.next().toResponseBody()).build()
        }.build())
    }

    @Test
    fun resolvePartialPlaylistInOriginalOrder() = runBlocking {
        val service = api(
            """{"tracks":[{"id":2},{"id":1,"kind":"track","title":"One"}]}""",
            """[{"id":2,"kind":"track","title":"Two"}]"""
        )
        assertEquals(listOf("Two", "One"), service.playlist("user", "3").map { it.title })
    }

    @Test
    fun progressiveAacCanBeSelectedAndPreviewIsSkipped() = runBlocking {
        val service = api(
            """{"media":{"transcodings":[
                {"preset":"aac_160k","format":{"protocol":"progressive"},"snipped":true,"url":"https://api-v2.soundcloud.com/demo"},
                {"preset":"aac_160k","format":{"protocol":"progressive"},"url":"https://api-v2.soundcloud.com/full"}]}}""",
            """{"url":"https://cdn.example.org/song.aac"}"""
        )
        assertEquals(listOf("https://cdn.example.org/song.aac"), service.files("1", "nq", listOf("aac")))
    }
}
