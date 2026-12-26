package io.exempale.xmp

import org.junit.Assert.*
import org.junit.Test

class LabelsTest {
    @Test fun preserveUnicode() {
        for (text in listOf("ハスキー", "Хаски", "مرحبا", "한글", "𝄞 ♫", "👩‍🎤", "е́", "Why???"))
            assertEquals(text, text.recoverText("other"))
    }
    @Test fun restoreOnlyDamagedFields() {
        val track = Track("1", "???? (???? …)", "????", "Авторское", liked = true)
        assertEquals(track.copy(title = "夢", artist = "歌手"),
            track.repairLabels("夢", "歌手", "other"))
    }
    @Test fun invalidReplacementIsIgnored() {
        assertEquals("????", "????".recoverText("���"))
        assertEquals("Тест", "Т�ст".recoverText("Тест"))
    }
    @Test fun paleBlueBeatsSmallGoldDetail() {
        val sampler = CoverSampler()
        repeat(70) { sampler.add(218f, .14f, .88f) }
        repeat(5) { sampler.add(42f, .66f, .72f) }
        val colors = requireNotNull(sampler.colors())
        assertTrue(colors.first.blue > colors.first.red)
        assertTrue(colors.first.red > .55f)
        assertTrue(colors.second.red > colors.second.blue)
    }
    @Test fun grayDoesNotInventHue() {
        val sampler = CoverSampler()
        sampler.add(0f, .01f, .9f)
        assertNull(sampler.colors())
    }

    @Test fun lyricsHandleAnnotationsAndMultipleArtists() {
        val t = Track("id", "Полёт (feat. A)", "Б, A", ms = 100000)
        assertTrue(t.lyricMatch("Полет", "Б", 101000))
        assertFalse(t.lyricMatch("Полёт", "В", 101000))
        assertFalse(t.lyricMatch("Полёт", "Б", 151000))
        assertFalse(t.lyricMatch("Полёт (Live)", "Б", 101000))
    }
    @Test fun multipleTimestampsAndOffset() {
        val lines = parseLyrics("[offset:-250]\n[00:02.30][00:01.2]例")
        assertEquals(listOf(950L, 2050L), lines.map { it.time })
    }
    @Test fun unicodeFiles() {
        val text = "ᚠ 漢字 🎧"
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val result = readLyricFile(("\uFEFF" + text).byteInputStream(charset))
            assertEquals(Verse(null, text), parseLyrics(result).single())
        }
    }

    @Test fun resampleStereoWithoutChangingPlaybackBuffer() {
        val chunks = mutableListOf<FloatArray>()
        val samples = VoiceSamples { chunks.add(it) }
        val data = java.nio.ByteBuffer.allocate(44100 * 4).order(java.nio.ByteOrder.nativeOrder())
        repeat(44100) { data.putShort(16384); data.putShort(0) }
        data.flip()
        repeat(12) { samples.accept(data, 44100, 2) }
        assertEquals(0, data.position())
        assertEquals(192000, chunks.single().size)
        assertTrue(chunks.single().all { it == .25f })
    }

    @Test fun retainShortFinalPhrase() {
        val chunks = mutableListOf<FloatArray>()
        val samples = VoiceSamples { chunks.add(it) }
        samples.accept(java.nio.ByteBuffer.allocate(48000 * 2 * 3), 48000, 1)
        samples.finish()
        assertEquals(48000, chunks.single().size)
    }
}
