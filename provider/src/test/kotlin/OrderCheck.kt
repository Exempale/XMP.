package io.exempale.provider

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class OrderCheck {
    @Test
    fun timestamp() = runBlocking {
        val api =
            Yandex(
                "fixture",
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                """{"result":{"library":{"tracks":[{"id":"19","timestamp":"2022-01-02T03:04:05+03:00"},{"id":7,"timestamp":"2019-10-10T00:00:00Z"},{"id":3}]}}}"""
                                    .toResponseBody()
                            )
                            .build()
                    }
                    .build(),
            )
        val dates = api.entries("1")
        assertTrue(dates["19"]!! > dates["7"]!!)
        assertNull(dates["3"])
    }
}
