package io.exempale.xmp

import org.junit.Assert.*
import org.junit.Test

class Update73Test {
    @Test fun fallbackStopsOnHit() {
        val result = firstLyrics({ throw java.io.IOException() }, { emptyList() },
            { parseOvh("""{"lyrics":"test\nsecond"}""") })
        assertEquals(2, result.size)
        assertEquals("lyrics.ovh", result.first().provider)
        assertEquals(result, firstLyrics({ result }, { fail(); emptyList() }))
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun cancellationStopsLookup() {
        firstLyrics({ throw kotlinx.coroutines.CancellationException() }, { fail(); emptyList() })
    }

    @Test fun timestampsAndDuration() {
        val data = """{"lyrics":[{"time":9000,"text":"b"},{"time":100,"text":"a"}]}"""
        assertEquals(Verse(100L, "a", "LyricsPlus"), parsePlus(data, 10000).first())
        assertTrue(parsePlus(data, 1000).isEmpty())
        assertTrue(firstLyrics({ parsePlus("{", 0) }, { parseOvh("{}") }).isEmpty())
    }

    @Test fun oldCache() {
        assertEquals("LRCLIB", kotlinx.serialization.json.Json.decodeFromString(
            Verse.serializer(), """{"time":null,"words":"test"}""").provider)
    }

    @Test fun resumeNeedsSameStrongValidatorAndExactTail() {
        val tag = "\"v1\""
        assertNull(strongTag("W/$tag"))
        assertEquals(30L, checkedTail(tag, tag, "bytes 10-29/30", 10, 20))
        assertNull(checkedTail(tag, "\"v2\"", "bytes 10-29/30", 10, 20))
        assertNull(checkedTail(tag, tag, "bytes 10-28/30", 10, 19))
        assertNull(checkedTail(tag, tag, "bytes 11-29/30", 10, 19))
    }
}
