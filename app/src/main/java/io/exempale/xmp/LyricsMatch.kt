package io.exempale.xmp

import java.text.Normalizer
import kotlin.math.abs

private val annotations = Regex("""(?i)\s*[(\[]\s*(?:feat\.?|ft\.?|featuring|official video|official audio|lyrics?|remaster(?:ed)?|текст песни)(?:\s+[^)\]]*)?[)\]]""")
private val guests = Regex("""(?i)\s+(?:feat\.?|ft\.?|featuring)\s+.*$""")
private val punctuation = Regex("""[\p{P}\s]+""")

internal fun lyricTitle(text: String) = text.replace(annotations, "").replace(guests, "").trim()
internal fun lyricArtist(text: String) = text.replace(guests, "").substringBefore(", ").trim()
private fun keyOf(text: String): String {
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).recordingText()
    return normalized.replace(punctuation, "").ifBlank { normalized }
}

internal fun Track.lyricMatch(name: String, by: String, duration: Long): Boolean {
    if (name.isBlank() || by.isBlank() || title.damagedText() || artist.damagedText()) return false
    val exactArtist = keyOf(artist) == keyOf(by)
    val exactTitle = keyOf(title) == keyOf(name)
    if (exactArtist && exactTitle) return true
    if (ms <= 0 || duration <= 0 || abs(ms - duration) > 5000) return false
    return keyOf(lyricTitle(title)) == keyOf(lyricTitle(name)) &&
        keyOf(lyricArtist(artist)) == keyOf(lyricArtist(by))
}

@kotlinx.serialization.Serializable internal data class Verse(val time: Long?, val words: String, val provider: String = "LRCLIB")
private val stamp = Regex("""\[(\d{1,5}):([0-5]\d)(?:[.:](\d{1,3}))?]""")
private val offset = Regex("""(?i)\[offset:([+-]?\d{1,8})]""")

internal fun parseLyrics(raw: String): List<Verse> {
    val lines = raw.removePrefix("\uFEFF").lines()
    val shift = offset.find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    val timed = lines.flatMap { line ->
        val text = stamp.replace(line, "").trim()
        stamp.findAll(line).map { m ->
            val (_, minutes, seconds, fraction) = m.groupValues
            Verse((minutes.toLong() * 60000 + seconds.toLong() * 1000 +
                fraction.padEnd(3, '0').toLong() + shift).coerceAtLeast(0), text)
        }.toList()
    }.filter { it.words.isNotBlank() }.sortedBy { it.time }
    return timed.ifEmpty { lines.filter { it.isNotBlank() }.map { Verse(null, it) } }
}

internal fun readLyricFile(input: java.io.InputStream): String {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        require(output.size() + n <= 1024 * 1024)
        output.write(buffer, 0, n)
    }
    val bytes = output.toByteArray()
    val encoding = when {
        bytes.size >= 2 && bytes[0] == (-1).toByte() && bytes[1] == (-2).toByte() -> Charsets.UTF_16LE
        bytes.size >= 2 && bytes[0] == (-2).toByte() && bytes[1] == (-1).toByte() -> Charsets.UTF_16BE
        else -> Charsets.UTF_8
    }
    return String(bytes, encoding).removePrefix("\uFEFF").also {
        require(it.isNotBlank() && '\u0000' !in it && '\uFFFD' !in it)
    }
}
