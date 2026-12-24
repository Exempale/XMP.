package io.exempale.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class PersonalRadioTest {
    private val calls = mutableListOf<Pair<String, JsonObject>>()

    private fun radio(vararg replies: Pair<Int, String>): PersonalRadio {
        val bodies = replies.iterator()
        val client =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val buffer = okio.Buffer()
                    request.body?.writeTo(buffer)
                    val payload = buffer.readUtf8().ifEmpty { "{}" }
                    calls.add(
                        request.url.encodedPath to Json.parseToJsonElement(payload).jsonObject
                    )
                    val (code, response) = bodies.next()
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("fixture")
                        .body(response.toResponseBody())
                        .build()
                }
                .build()
        return PersonalRadio(Yandex("fixture", client))
    }

    private fun page(batch: String, vararg ids: Int): Pair<Int, String> {
        val rows = ids.joinToString { """{"track":{"id":$it,"title":"Track $it"}}""" }
        return 200 to
            """{"result":{"radioSessionId":"test-1","batchId":"$batch","sequence":[$rows]}}"""
    }

    @Test
    fun preservesUnconsumedSequenceAndContinuesWithFullQueue() = runBlocking {
        val wave = radio(page("first", 9, 3, 5, 2), page("next", 2, 4, 8))
        assertEquals(listOf("9", "3"), wave.next(2, emptySet()).map { it.track.id })
        assertEquals("/rotor/session/new", calls.single().first)
        assertEquals(
            "user:onyourwave",
            calls.single().second["seeds"]!!.jsonArray.single().jsonPrimitive.content,
        )
        assertEquals(listOf("5", "2"), wave.next(3, emptySet()).map { it.track.id })
        assertEquals(1, calls.size)
        val more = wave.next(3, emptySet())
        assertEquals(listOf("4", "8"), more.map { it.track.id })
        assertEquals("next", more.first().batch)
        assertEquals("/rotor/session/test-1/tracks", calls.last().first)
        assertEquals(
            listOf("9", "3", "5", "2"),
            calls.last().second["queue"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun feedbackUsesOriginalBatchAndSeconds() = runBlocking {
        val wave = radio(page("old", 3), page("new", 5), 200 to "{}")
        val item = wave.next(1, emptySet()).single()
        wave.next(1, emptySet())
        wave.report(RadioEvent("skip", item.batch, item.track.id, 12500))
        val (path, body) = calls.last()
        assertEquals("/rotor/session/test-1/feedback", path)
        assertEquals("old", body.str("batchId"))
        val event = body.getValue("event")
        assertEquals("skip", event.str("type"))
        assertEquals("3", event.str("trackId"))
        assertEquals("12.5", event.str("totalPlayedSeconds"))
    }

    @Test
    fun neverFallsBackOnRateLimitOrAccountErrors() = runBlocking {
        for (code in listOf(401, 403, 429, 503)) {
            val wave = radio(code to "{}")
            try {
                wave.next(3, emptySet())
                fail("HTTP $code")
            } catch (e: retrofit2.HttpException) {
                assertEquals(code, e.code())
            }
        }
        assertEquals(4, calls.size)
    }

    @Test
    fun oldServerKeepsYandexStationOnly() = runBlocking {
        val wave = radio(404 to "{}", page("old", 7, 4))
        assertEquals("4", wave.next(2, setOf("7")).single().track.id)
        assertEquals("/rotor/station/user:onyourwave/tracks", calls.last().first)
    }
}
