package io.exempale.xmp

import androidx.core.net.toUri
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

internal fun firstLyrics(vararg lookups: () -> List<Verse>): List<Verse> {
    for (lookup in lookups) {
        try {
            val result = lookup().filter { it.words.isNotBlank() }
            if (result.isNotEmpty()) return result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Network, rate limit or malformed response from one catalog.
        }
    }
    return emptyList()
}

internal fun lyricResponse(url: String): String? {
    val connection = URL(url).openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 3000
        connection.readTimeout = 4000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("User-Agent", "XMP/" + BuildConfig.VERSION_NAME + " Android")
        if (connection.responseCode == 404) return null
        if (connection.responseCode != 200) throw java.io.IOException("HTTP " + connection.responseCode)
        connection.inputStream.use(::readLyricFile)
    } finally {
        connection.disconnect()
    }
}

internal fun parsePlus(body: String, ms: Long): List<Verse> {
    val obj = Json.parseToJsonElement(body).jsonObject
    val entries = obj["lyrics"] as? JsonArray ?: return emptyList()
    val rows = entries.mapNotNull { item ->
        val row = item as? JsonObject ?: return@mapNotNull null
        val text = row["text"]?.jsonPrimitive?.contentOrNull?.trim()
        if (text.isNullOrBlank()) return@mapNotNull null
        val at = row["time"]?.jsonPrimitive?.longOrNull?.takeIf { it >= 0 }
        Verse(at, text, "LyricsPlus")
    }
    if (ms > 0 && rows.any { (it.time ?: 0) > ms + 5000 }) return emptyList()
    return if (rows.any { it.time == null } || rows.all { it.time == 0L })
        rows.map { it.copy(time = null) }
    else rows.sortedBy { it.time }
}

internal fun parseOvh(body: String): List<Verse> {
    val text = Json.parseToJsonElement(body).jsonObject["lyrics"]?.jsonPrimitive?.contentOrNull
        ?: return emptyList()
    return parseLyrics(text).map { it.copy(provider = "lyrics.ovh") }
}

internal fun lookupLyrics(track: Track, primary: () -> List<Verse>): List<Verse> {
    val artist = lyricArtist(track.artist)
    val title = lyricTitle(track.title)
    if (artist.isBlank() || title.isBlank() || artist.damagedText() || title.damagedText())
        return firstLyrics(primary)
    return firstLyrics(primary, {
        val url = "https://lyricsplus.binimum.org/v2/lyrics/get".toUri().buildUpon()
            .appendQueryParameter("title", title)
            .appendQueryParameter("artist", artist)
            .apply {
                if (track.ms > 0) appendQueryParameter("duration", (track.ms / 1000).toString())
                if (track.album.isNotBlank()) appendQueryParameter("album", track.album)
            }.build()
        lyricResponse(url.toString())?.let { parsePlus(it, track.ms) }.orEmpty()
    }, {
        val url = "https://api.lyrics.ovh/v1".toUri().buildUpon()
            .appendPath(artist).appendPath(title).build()
        lyricResponse(url.toString())?.let(::parseOvh).orEmpty()
    })
}
