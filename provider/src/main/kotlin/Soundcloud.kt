package io.exempale.provider

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// Keep legacy library keys stable while accepting the public API's resource URNs.
private val numericKey = Regex("[0-9]+")
private fun JsonElement.resourceKey(resource: String): String? {
    if (this !is JsonObject) return null
    val urn = str("urn")
    if (urn != null) {
        val prefix = "soundcloud:$resource:"
        if (!urn.startsWith(prefix)) return null
        return urn.removePrefix(prefix).takeIf(numericKey::matches)
    }
    return str("id")?.takeIf(numericKey::matches)
}

private fun JsonElement.rows(): List<JsonElement> =
    if (this is JsonArray) this else (this as? JsonObject)?.array("collection").orEmpty()

private fun JsonElement.trackRow(): JsonObject? {
    if (this !is JsonObject) return null
    return obj("track") ?: takeIf { str("kind") == "track" || str("urn")?.startsWith("soundcloud:tracks:") == true }
}

class Soundcloud internal constructor(
    private val clientId: String,
    private val token: String?,
    testing: OkHttpClient?,
    private val oauth: (suspend (Boolean) -> String)? = null,
) : MusicProvider {
    constructor(tokens: suspend (Boolean) -> String) : this("", null, null, tokens)
    private val base = if (oauth != null) "https://api.soundcloud.com" else API

    constructor(clientId: String, token: String? = null) : this(clientId, token, null)

    companion object {
        const val SOURCE = "sc"
        private const val API = "https://api-v2.soundcloud.com"

        /** Обходной путь для -large обложек: подставляем больший размер из тех же наборов. */
        internal fun bigArt(url: String?): String? {
            if (url == null) return null
            val fixed = url.replace(Regex("-(large|badge|small|tiny|mini)\\."), "-t500x500.")
            return if (fixed.startsWith("https://") || fixed.startsWith("http://")) fixed else null
        }

        private fun presetKbps(preset: String) = when {
            preset.contains("aac_320k") -> 320
            preset.contains("aac_256k") -> 256
            preset.contains("aac_160k") -> 160
            preset.contains("mp3_1_0") -> 320
            preset.contains("mp3_0_0") -> 128
            else -> 0
        }

        private fun presetCodec(preset: String) =
            if (preset.contains("aac")) "aac" else "mp3"
    }

    private val client =
        testing
            ?: OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val builder = request.newBuilder().header("Accept", "application/json")
                    if (token != null && request.url.host == "api-v2.soundcloud.com")
                        builder.header("Authorization", "OAuth $token")
                    chain.proceed(builder.build())
                }
                .build()

    private fun url(path: String, params: Map<String, String> = emptyMap()): Request.Builder {
        val route = if (oauth == null) path else when (path) {
            "/search/albums" -> "/playlists"
            else -> path.removePrefix("/search").replace("/albums", "/playlists")
        }
        val b = Request.Builder().url((base + route).toHttpUrl().newBuilder()
            .apply {
                if (oauth == null && build().queryParameter("client_id") == null) addQueryParameter("client_id", clientId)
                params.forEach { (k, v) -> addQueryParameter(k, v) }
            }.build())
        return b
    }

    private suspend fun call(builder: Request.Builder): JsonElement = withContext(Dispatchers.IO) {
        suspend fun execute(refresh: Boolean): okhttp3.Response {
            oauth?.let { builder.header("Authorization", "OAuth ${it(refresh)}") }
            return client.newCall(builder.build()).execute()
        }
        val first = execute(false)
        val response = if (first.code == 401 && oauth != null) {
            first.close()
            execute(true)
        } else first
        response.use { r ->
            val body = requireNotNull(r.body).string()
            if (r.code == 401) throw ProviderException("Сессия SoundCloud истекла. Войдите снова.")
            if (!r.isSuccessful) throw ProviderException("SoundCloud · HTTP ${r.code}", r.code)
            json.parseToJsonElement(body.ifBlank { "{}" })
        }
    }

    private suspend fun get(path: String, params: Map<String, String> = emptyMap()) =
        call(url(path, params).get())

    private suspend fun send(method: String, path: String, body: String = "{}"): JsonElement {
        val builder = url(path)
        if (method == "POST") builder.post(body.toRequestBody("application/json".toMediaType()))
        else builder.delete()
        return call(builder)
    }

    private fun parseTrack(t: JsonElement): Remote? {
        if (t !is JsonObject) return null
        if (t.str("kind")?.let { it != "track" } == true) return null
        val id = t.resourceKey("tracks") ?: return null
        val publisher = t.obj("publisher_metadata")
        val album = publisher?.str("album_title").orEmpty()
        return Remote(
            id,
            t.str("title") ?: return null,
            publisher?.str("artist") ?: t.obj("user")?.str("username").orEmpty(),
            album,
            bigArt(t.str("artwork_url")),
            t.long("duration") ?: 0,
            t.str("genre"),
            t.int("release_year"),
            null,
            listOfNotNull(
                t.obj("user")?.let {
                    Performer(
                        it.resourceKey("users"),
                        it.str("username") ?: return@let null,
                        bigArt(it.str("avatar_url")),
                        SOURCE,
                    )
                }
            ),
            SOURCE,
            publisher?.str("isrc"),
        )
    }

    private fun parsePerformer(u: JsonElement): Performer? {
        if (u !is JsonObject) return null
        val id = u.resourceKey("users") ?: return null
        val name = u.str("username") ?: return null
        return Performer(id, name, bigArt(u.str("avatar_url")), SOURCE)
    }

    private fun parsePlaylist(p: JsonElement): Album? {
        if (p !is JsonObject) return null
        val id = p.resourceKey("playlists") ?: return null
        val title = p.str("title") ?: return null
        return Album(
            id,
            title,
            p.obj("user")?.str("username").orEmpty(),
            bigArt(p.str("artwork_url")),
            SOURCE,
        )
    }

    /** Коллекция с постраничной выдачей linked_partitioning=1. next_href не содержит client_id. */
    private suspend fun pages(path: String, params: Map<String, String>): JsonArray {
        val all = mutableListOf<JsonElement>()
        var href: String? = path
        var args = params
        val seen = mutableSetOf<String>()
        while (href != null) {
            if (!seen.add(href)) throw ProviderException("SoundCloud: повтор страницы")
            val page = if (href.startsWith("/")) get(href, args) else call(absolute(href))
            val collection = when (page) {
                is JsonArray -> page
                is JsonObject -> page["collection"] as? JsonArray
                else -> null
            } ?: throw ProviderException("SoundCloud: неполный ответ коллекции")
            all.addAll(collection)
            href = (page as? JsonObject)?.str("next_href")?.takeIf { it.isNotBlank() }
            if (collection.isEmpty() && href != null)
                throw ProviderException("SoundCloud: пустая промежуточная страница")
            if (href == null && ((page as? JsonObject)?.long("total") ?: 0) > all.size)
                throw ProviderException("SoundCloud: неполный ответ коллекции")
            args = emptyMap()
        }
        return JsonArray(all)
    }

    /** Абсолютный адрес следующей страницы с обязательным client_id. */
    private fun absolute(href: String): Request.Builder {
        val url = href.toHttpUrl()
        require(url.isHttps && url.host == base.toHttpUrl().host && url.port == 443)
        val b = url.newBuilder()
        if (oauth == null && b.build().queryParameter("client_id") == null) b.addQueryParameter("client_id", clientId)
        return Request.Builder().url(b.build())
    }

    override suspend fun account(): String {
        val me = get("/me")
        return me.resourceKey("users") ?: throw ProviderException("Нет профиля SoundCloud")
    }

    override suspend fun downloadInfo(id: String): List<AudioVariant> {
        val track = get("/tracks/$id")
        // Для скачивания годится только progressive: HLS-плейлист нельзя сохранить как файл.
        return track.obj("media")?.array("transcodings")?.mapNotNull { tr ->
            val url = tr.str("url") ?: return@mapNotNull null
            val preset = tr.str("preset") ?: return@mapNotNull null
            val protocol = tr.obj("format")?.str("protocol") ?: return@mapNotNull null
            if (tr.bool("snipped") == true || protocol != "progressive") return@mapNotNull null
            val kbps = presetKbps(preset)
            if (kbps == 0) return@mapNotNull null
            AudioVariant(presetCodec(preset), kbps, url, false, SOURCE)
        }.orEmpty()
    }

    /** Превращает ссылку transcoding'а в готовый адрес аудио (mp3-файл или плейлист HLS). */
    suspend fun resolveMedia(url: String): String {
        require(url.startsWith("https://api-v2.soundcloud.com/"))
        val r = get("/" + url.substringAfter("soundcloud.com/").trimStart('/'))
        return r.str("url") ?: throw ProviderException("SoundCloud не отдал ссылку на поток")
    }

    override suspend fun files(id: String, quality: String, codecs: List<String>): List<String> {
        require(id.matches(Regex("[0-9]+")))
        val variants = downloadInfo(id).sortedByDescending { it.kbps }
        val cap = when (quality) {
            "lossless" -> Int.MAX_VALUE
            "hq" -> 320
            else -> 192
        }
        val matching = variants.filter { it.codec in codecs && !it.preview }
        val picked = matching.filter { it.kbps <= cap }.ifEmpty { matching.sortedBy { it.kbps } }
        val out = mutableListOf<String>()
        for (v in picked) {
            try {
                out += resolveMedia(v.url)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (out.isEmpty() && v == picked.last()) throw e
            }
        }
        return out
    }

    override suspend fun entries(uid: String): Map<String, Long?> {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return pages("/me/likes/tracks", mapOf("limit" to "200", "linked_partitioning" to "1"))
            .map { item ->
                val id = item.trackRow()?.resourceKey("tracks")
                    ?: throw ProviderException("SoundCloud: не удалось прочитать список лайков")
                val at = item.takeIf { it.obj("track") != null }?.str("created_at")?.let { t ->
                    runCatching { format.parse(t)?.time }.getOrNull()
                }
                id to at
            }
            .toMap()
    }

    override suspend fun change(uid: String, id: String, value: Boolean) {
        require(id.matches(Regex("[0-9]+")))
        val path = if (oauth == null) "/me/likes/tracks/$id" else "/likes/tracks/$id"
        send(if (value) "POST" else "DELETE", path)
    }

    override suspend fun details(ids: List<String>): List<Remote> =
        ids.chunked(50).flatMap { chunk ->
            val r = get("/tracks", mapOf("ids" to chunk.joinToString(","), "limit" to "50"))
            val lookup = r.rows().mapNotNull(::parseTrack).associateBy { it.id }
            chunk.mapNotNull { lookup[it] }
        }

    override suspend fun playlists(uid: String): List<CollectionRef> {
        val rows = pages("/me/playlists", mapOf("limit" to "200", "linked_partitioning" to "1"))
        return rows.mapNotNull { p ->
            val id = p.resourceKey("playlists") ?: return@mapNotNull null
            CollectionRef(id, p.str("title") ?: id)
        }
    }

    override suspend fun playlist(uid: String, kind: String): List<Remote> {
        require(kind.matches(Regex("[0-9]+")))
        val tracks = if (oauth != null) {
            pages("/playlists/$kind/tracks", mapOf("linked_partitioning" to "true", "limit" to "200"))
        } else {
            (get("/playlists/$kind") as? JsonObject)?.get("tracks") as? JsonArray
                ?: throw ProviderException("SoundCloud: неполный ответ плейлиста")
        }
        val complete = tracks.mapNotNull(::parseTrack).associateBy { it.id }
        val ids = tracks.map {
            it.resourceKey("tracks") ?: throw ProviderException("SoundCloud: неполный ответ плейлиста")
        }
        val missing = ids.distinct().filterNot { it in complete }
        val byId = complete + details(missing).associateBy { it.id }
        return ids.map { byId[it] ?: throw ProviderException("SoundCloud: трек плейлиста недоступен") }
    }

    override suspend fun search(text: String, page: Int): Results {
        val offset = (page * 50).toString()
        val tracks = get("/search/tracks", mapOf("q" to text, "limit" to "50", "offset" to offset))
        val users = get("/search/users", mapOf("q" to text, "limit" to "20", "offset" to (page * 20).toString()))
        val albums = try {
            get("/search/albums", mapOf("q" to text, "limit" to "20", "offset" to (page * 20).toString()))
        } catch (e: ProviderException) {
            if (e.statusCode !in setOf(400, 403, 404)) throw e
            get("/search/playlists", mapOf("q" to text, "limit" to "20", "offset" to (page * 20).toString()))
        }
        val rows = albums.rows().filterIsInstance<JsonObject>().filter { it.str("kind") in listOf(null, "playlist") }
        return Results(
            (if (tracks is JsonArray) tracks else tracks.array("collection")).mapNotNull(::parseTrack),
            (if (users is JsonArray) users else users.array("collection")).mapNotNull(::parsePerformer),
            rows.mapNotNull(::parsePlaylist),
        )
    }

    override suspend fun artist(id: String): ArtistPage {
        require(id.matches(Regex("[0-9]+")))
        val user = get("/users/$id")
        val artist = parsePerformer(user) ?: throw ProviderException("Исполнитель не найден")
        val tracks = get("/users/$id/tracks", mapOf("limit" to "20", "linked_partitioning" to "1"))
            .let { if (it is JsonArray) it else it.array("collection") }.mapNotNull(::parseTrack)
        val albums = get("/users/$id/albums", mapOf("limit" to "20", "linked_partitioning" to "1"))
            .let { if (it is JsonArray) it else it.array("collection") }.mapNotNull(::parsePlaylist)
        return ArtistPage(artist, tracks, albums, emptyList())
    }

    override suspend fun artistTracks(id: String, page: Int): List<Remote> {
        require(id.matches(Regex("[0-9]+")) && page >= 0)
        val rows = get(
            "/users/$id/tracks",
            mapOf("limit" to "50", "offset" to (page * 50).toString(), "linked_partitioning" to "1"),
        ).let { if (it is JsonArray) it else it.array("collection") }
        return rows.mapNotNull(::parseTrack)
    }

    override suspend fun album(id: String) = playlist("", id)

    override suspend fun artistCatalog(id: String): List<Remote> {
        require(id.matches(Regex("[0-9]+")))
        return pages("/users/$id/tracks", mapOf("limit" to "50", "linked_partitioning" to "1"))
            .mapNotNull(::parseTrack).distinctBy { it.id }
    }

    override suspend fun chart(): List<Remote> {
        if (oauth != null) return get("/tracks", mapOf("limit" to "50")).rows().mapNotNull(::parseTrack)
        val r = get(
            "/charts",
            mapOf("genre" to "soundcloud:genres:all-music", "limit" to "50", "linked_partitioning" to "1"),
        )
        return r.array("collection").mapNotNull { it.obj("track")?.let(::parseTrack) }
    }

    override suspend fun releases() = emptyList<String>()

    override suspend fun stations() = listOf(Station("chart", if (oauth == null) "Популярное" else "Каталог"), Station("personal", "Для вас"))

    override suspend fun station(id: String) = when (id) {
        "chart" -> chart()
        "personal" -> wave()
        else -> emptyList()
    }

    /** Персональная подборка: родственные треки к свежей истории прослушивания. */
    override suspend fun wave(after: String?): List<Remote> {
        val params = mapOf("limit" to "10", "linked_partitioning" to "1")
        val history = if (oauth == null) "/me/play-history/tracks" else "/me/recently-played/tracks"
        val seeds = try {
            get(history, params).rows().mapNotNull { it.trackRow() }
        } catch (e: ProviderException) {
            if (e.statusCode !in setOf(400, 403, 404)) throw e
            emptyList()
        }
        val liked = seeds.ifEmpty {
            get("/me/likes/tracks", params).rows().mapNotNull { it.trackRow() }
        }
        val seen = mutableSetOf<String>()
        val out = mutableListOf<Remote>()
        for (seed in liked.take(5)) {
            val sid = seed.resourceKey("tracks") ?: continue
            if (sid in seen) continue
            seen += sid
            val related = try {
                get("/tracks/$sid/related", mapOf("limit" to "20", "linked_partitioning" to "1")).rows()
            } catch (e: ProviderException) {
                if (e.statusCode !in setOf(403, 404)) throw e
                emptyList()
            }
            for (t in related) parseTrack(t)?.let { if (it.id !in seen) { seen += it.id; out += it } }
            if (out.size >= 50) break
        }
        return out.distinctBy { it.id }.take(50).ifEmpty { chart() }
    }

    override suspend fun similar(id: String): List<Remote> {
        require(id.matches(Regex("[0-9]+")))
        return get("/tracks/$id/related", mapOf("limit" to "50", "linked_partitioning" to "1"))
            .rows().mapNotNull(::parseTrack)
    }
}

/** Базовая ошибка провайдера с готовым сообщением для интерфейса. */
class ProviderException(message: String, val statusCode: Int? = null) : Exception(message)
