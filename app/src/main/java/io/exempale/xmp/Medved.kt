package io.exempale.xmp

import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal const val LIVE_ID = "stream-medved"
internal const val LIVE_URL = "https://air.radiomedved.ru/rm320_main"
internal enum class Broadcast(val channel: String, val mediaId: String, val title: String, val url: String) {
    MEDVED("medved", LIVE_ID, "MEDVED RADIO", LIVE_URL),
    ZOOMER("zoomer", "stream-zoomer", "Zoomer Radio", "https://air.radiomedved.ru/mzr320_main");

    val nowPath get() = "now-playing?channel=$channel"
    val historyPath get() = "history?channel=$channel"
}

internal fun String?.broadcast() = Broadcast.entries.firstOrNull { it.mediaId == this }
internal fun String?.isLiveRadio() = broadcast() != null

private const val SITE = "https://www.radiomedved.ru"

internal data class AirSong(
    val title: String,
    val artist: String,
    val art: String?,
    val at: Instant?,
    val stationId: Long? = null,
) {
    val query
        get() = artist.replace('/', ' ') + " " + title

    val isShow: Boolean
        get() = artist.trim().lowercase() in setOf("radio medved", "medved radio", "радио медведь")

    fun episodesIn(episodes: List<Episode>): List<Episode> {
        if (!isShow) return emptyList()
        fun key(s: String) = s.trim().lowercase().removePrefix("medved ").filter { it.isLetterOrDigit() }
        return episodes.filter { key(it.show).isNotEmpty() && key(it.show) == key(title) }
    }

    fun episodeOnAirDate(episodes: List<Episode>): Episode? {
        val date = at?.atZone(MSK)?.format(java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy"))
            ?: return null
        return episodesIn(episodes).singleOrNull { it.date == date }
    }

    fun matches(name: String, by: String): Boolean {
        fun key(s: String) = s.lowercase().replace('ё', 'е').filter { it.isLetterOrDigit() }
        return key(title).isNotEmpty() &&
            key(title) == key(name) &&
            key(artist).isNotEmpty() &&
            (key(artist) == key(by) || credits(artist) == credits(by))
    }

    private fun credits(raw: String): List<String> {
        return raw.split('/', ',', '&', ';').map { part ->
            part.lowercase().replace('ё', 'е').filter { it.isLetterOrDigit() }
        }.filter { it.isNotBlank() }.sorted()
    }
}

internal data class Episode(
    val id: String,
    val name: String,
    val show: String,
    val date: String,
    val length: String,
    val url: String,
    val art: String?,
    val description: String,
) {
    val ms: Long
        get() {
            val parts = length.split(':')
            if (parts.size !in 2..3 || parts.any { it.toLongOrNull() !in 0L..999L }) return 0L
            return parts.fold(0L) { sum, n -> sum * 60 + n.toLong() } * 1000
        }
}

private fun JsonObject.field(k: String) = get(k)?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

private fun JsonObject.rows(k: String) =
    get(k)?.let { it as? JsonArray }?.mapNotNull { it as? JsonObject }.orEmpty()

private fun String.web(): String? =
    when {
        startsWith("/uploads/") -> SITE + this
        startsWith("https://") -> this
        else -> null
    }

internal fun JsonObject.airSong(): AirSong? {
    if (field("hidden") == "true" || field("title").isBlank()) return null
    val time = field("played_at").ifEmpty { field("startedAt") }
    return AirSong(
        field("title"),
        field("artist"),
        field("cover").ifEmpty { field("cover_url") }.web(),
        runCatching { Instant.parse(time) }.getOrNull(),
        field("trackId").ifEmpty { field("track_id") }.ifEmpty { field("id") }.toLongOrNull()?.takeIf { it > 0 },
    )
}

private val expiry = Regex("""(?:^|[?&~=])(?:exp|expires)=(\d{10,13})(?:[~&]|$)""", RegexOption.IGNORE_CASE)

internal fun JsonObject.stationAudio(now: Long = Instant.now().epochSecond): String? {
    val track = get("track") as? JsonObject ?: this
    return listOf("custom_clip_url", "preview_url").firstNotNullOfOrNull { field ->
        val url = track.field(field).web() ?: return@firstNotNullOfOrNull null
        val uri = runCatching { URI(url) }.getOrNull() ?: return@firstNotNullOfOrNull null
        if (uri.host == null || uri.userInfo != null) return@firstNotNullOfOrNull null
        val deadline = expiry.find(uri.query.orEmpty())?.groupValues?.get(1)?.toLongOrNull()
        val seconds = deadline?.let { if (it >= 1000000000000L) it / 1000 else it }
        url.takeIf { seconds == null || seconds > now + 15 }
    }
}

internal fun JsonObject.airHistory(now: AirSong?) =
    rows("items")
        .mapNotNull { it.airSong() }
        .dropWhile {
            now != null &&
                it.title == now.title &&
                it.artist == now.artist &&
                (it.at == null ||
                    now.at == null ||
                    kotlin.math.abs(it.at.epochSecond - now.at.epochSecond) < 10)
        }

internal fun JsonObject.airRows() = rows("items").mapNotNull { it.airSong() }

/** Заполнение часа эфира: часы сервер отсчитывает по московскому времени. */
internal fun JsonObject.hourBuckets() =
    rows("items").mapNotNull { b ->
        val hour = b.get("hour")?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
        hour to (b.get("count")?.jsonPrimitive?.intOrNull ?: 0)
    }

internal val MSK: ZoneId = ZoneId.of("+03:00")

/** Суточная история за дату YYYY-MM-DD; при hour != null сервер отдаёт один московский час. */
internal suspend fun medvedDay(station: Broadcast, date: String, hour: Int? = null) =
    medved(
        "${station.historyPath}&date=$date" +
            (hour?.let { "&hour=$it" } ?: "") +
            "&limit=200"
    )
        .airRows()

internal suspend fun medvedHours(station: Broadcast, date: String) =
    medved("history/hours?channel=${station.channel}&date=$date").hourBuckets()

internal fun JsonObject.shows() =
    rows("items")
        .filter { it.field("is_hidden") != "true" && it.field("is_coming_soon") != "true" }
        .flatMap { show ->
            show.rows("episodes").mapNotNull { e ->
                val url = e.field("preview_url").web() ?: return@mapNotNull null
                if (
                    !url.startsWith(SITE + "/uploads/podcasts/") ||
                        !url.endsWith(".mp3", true) ||
                        ".." in url ||
                        e.field("is_hidden") == "true"
                )
                    return@mapNotNull null
                val title = show.field("title")
                Episode(
                    "stream-podcast-" + show.field("id") + "-" + e.field("id"),
                    title + " · №" + e.field("num"),
                    title,
                    e.field("date"),
                    e.field("duration"),
                    url,
                    show.field("image_url").web(),
                    e.field("description"),
                )
            }
        }
        .distinctBy { it.id }

internal suspend fun medved(path: String) =
    withContext(Dispatchers.IO) {
        val c = URI("$SITE/api/$path").toURL().openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 6000
            c.readTimeout = 8000
            c.useCaches = false
            c.inputStream.bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
        } finally {
            c.disconnect()
        }
    }
