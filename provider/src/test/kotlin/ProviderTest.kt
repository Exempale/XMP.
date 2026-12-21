package io.exempale.provider

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ProviderTest {
    @Test
    fun numericIds() {
        val t =
            parse(
                Json.parseToJsonElement(
                    """{"id":123,"title":"Track","artists":[{"name":"A"}],"albums":[{"title":"B"}]}"""
                )
            )
        assertEquals("123", t?.id)
        assertEquals("A", t?.artist)
        assertNull(t?.year)
    }

    @Test
    fun malformed() {
        assertNull(parse(Json.parseToJsonElement("{}")))
    }
}
