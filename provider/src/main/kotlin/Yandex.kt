package io.exempale.provider

import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Retrofit
import retrofit2.http.*

data class Remote(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val cover: String?,
    val ms: Long,
    val genre: String?,
    val year: Int?,
    val albumId: String? = null,
    val performers: List<Performer> = emptyList(),
    /** Код сервиса-источника: ya, sc, sp, yt. */
    val source: String = Sources.YANDEX,
    val isrc: String? = null,
)

data class Album(
    val id: String?,
    val title: String,
    val artist: String,
    val cover: String?,
    val source: String = Sources.YANDEX,
)

data class Station(val id: String, val name: String)

data class Performer(
    val id: String?,
    val name: String,
    val photo: String? = null,
    val source: String = Sources.YANDEX,
)

data class ArtistPage(
    val artist: Performer,
    val tracks: List<Remote>,
    val albums: List<Album>,
    val similar: List<Performer>,
)

data class Results(val songs: List<Remote>, val artists: List<Performer>, val albums: List<Album>)

data class CollectionRef(val kind: String, val title: String)

interface MusicProvider {
    suspend fun account(): String

    /** Downloadable renditions of a track, in the order the service reports them. */
    suspend fun downloadInfo(id: String): List<AudioVariant>

    /**
     * Прямые ссылки на файл трека в запрошенном качестве (lossless, hq или nq). Возвращаются только
     * незашифрованные варианты transport=raw и только https. Пустой список — качества нет.
     */
    suspend fun files(id: String, quality: String, codecs: List<String>): List<String>

    suspend fun entries(uid: String): Map<String, Long?>

    suspend fun likes(uid: String): Set<String> = entries(uid).keys

    suspend fun change(uid: String, id: String, value: Boolean)

    suspend fun details(ids: List<String>): List<Remote>

    suspend fun playlists(uid: String): List<CollectionRef>

    suspend fun playlist(uid: String, kind: String): List<Remote>

    suspend fun search(text: String, page: Int = 0): Results

    suspend fun artist(id: String): ArtistPage

    suspend fun artistTracks(id: String, page: Int = 0): List<Remote> =
        if (page == 0) artist(id).tracks else emptyList()

    suspend fun artistCatalog(id: String): List<Remote> {
        val tracks = linkedMapOf<String, Remote>()
        var page = 0
        while (true) {
            val size = tracks.size
            artistTracks(id, page++).forEach { tracks.putIfAbsent(it.id, it) }
            if (size == tracks.size) return tracks.values.toList()
        }
    }

    suspend fun album(id: String): List<Remote>

    suspend fun chart(): List<Remote>

    suspend fun releases(): List<String>

    suspend fun stations(): List<Station>

    suspend fun station(id: String): List<Remote>

    suspend fun wave(after: String? = null): List<Remote>

    suspend fun similar(id: String): List<Remote>
}

internal interface Wire {
    @POST suspend fun sendJson(@Url path: String, @Body body: RequestBody): ResponseBody

    @GET suspend fun get(@Url path: String, @QueryMap params: Map<String, String>): ResponseBody

    @GET
    @retrofit2.http.Headers("X-Yandex-Music-Client: YandexMusicDesktopAppWindows/5.95.0")
    suspend fun fileInfo(@Url path: String, @QueryMap params: Map<String, String>): ResponseBody

    @POST
    @FormUrlEncoded
    suspend fun post(@Url path: String, @Field("track-ids") ids: List<String>): ResponseBody
}

private fun parseAlbum(entry: JsonElement): Album? {
    val id = entry.str("id") ?: return null
    val title = entry.str("title") ?: return null
    val artist = entry.array("artists").mapNotNull { it.str("name") }.joinToString()
    val cover =
        entry.str("coverUri")?.replace("%%", "400x400")?.takeIf {
            it.substringBefore('/').endsWith(".yandex.net")
        }
    return Album(id, title, artist, cover?.let { "https://$it" })
}

private fun parsePerformer(row: JsonElement): Performer? {
    if (row !is JsonObject) return null
    val name = row.str("name") ?: return null
    val cover = row["cover"] as? JsonObject
    val uri =
        (cover?.str("uri") ?: row.str("coverUri"))
            ?.replace("%%", "400x400")
            ?.removePrefix("https://")
            ?.takeIf { it.substringBefore('/').endsWith(".yandex.net") }
    return Performer(row.str("id"), name, uri?.let { "https://$it" })
}

internal fun parse(t: JsonElement): Remote? {
    if (t !is JsonObject) return null
    val a = t.array("albums").firstOrNull()
    // Аватары живут на разных поддоменах *.yandex.net (avatars.yandex.net,
    // avatars.mds.yandex.net, music-avatars.music.yandex.net и новые могут появиться).
    val cover =
        (t.str("coverUri") ?: a?.str("coverUri"))?.replace("%%", "400x400")?.takeIf {
            val host = it.substringBefore('/')
            host.endsWith(".yandex.net") && host.contains("avatars")
        }
    return Remote(
        t.str("id") ?: return null,
        t.str("title") ?: return null,
        t.array("artists").mapNotNull { it.str("name") }.joinToString(),
        a?.str("title").orEmpty(),
        cover?.let { "https://$it" },
        t.str("durationMs")?.toLongOrNull() ?: 0,
        a?.str("genre"),
        a?.str("year")?.toIntOrNull(),
        a?.str("id"),
        t.array("artists").mapNotNull(::parsePerformer),
    )
}

class Yandex internal constructor(token: String, testing: OkHttpClient?) : MusicProvider {
    constructor(token: String) : this(token, null)

    private val client =
        testing
            ?: OkHttpClient.Builder()
                .followRedirects(false)
                .addInterceptor { chain ->
                    val request = chain.request()
                    require(request.url.host == "api.music.yandex.net" && request.isHttps)
                    // Без заголовка клиента API отвечает 403 на токены сторонних OAuth-приложений.
                    // Для get-file-info эндпоинт уже несёт заголовок десктопного клиента — не
                    // меняем его.
                    val builder =
                        request
                            .newBuilder()
                            .header("Authorization", "OAuth $token")
                            .header("Accept", "application/json")
                    if (request.header("X-Yandex-Music-Client") == null)
                        builder.header("X-Yandex-Music-Client", "YandexMusicAndroid/24023621")
                    chain.proceed(builder.build())
                }
                .build()
    private val api =
        Retrofit.Builder()
            .baseUrl("https://api.music.yandex.net/")
            .client(client)
            .build()
            .create(Wire::class.java)

    private fun ResponseBody.result() = use {
        Json.parseToJsonElement(it.string()).jsonObject.getValue("result")
    }

    private suspend fun read(path: String, args: Map<String, String> = emptyMap()) =
        api.get(path, args).result()

    override suspend fun downloadInfo(id: String): List<AudioVariant> {
        require(id.matches(Regex("[0-9]+")))
        return read("tracks/$id/download-info").jsonArray.mapNotNull { row ->
            val o = row.jsonObject
            val codec = o.str("codec") ?: return@mapNotNull null
            val kbps = o.str("bitrate_in_kbps")?.toIntOrNull() ?: return@mapNotNull null
            val url = o.str("download_info_url") ?: return@mapNotNull null
            val parsed = url.toHttpUrlOrNull() ?: return@mapNotNull null
            AudioVariant(codec, kbps, url, o["preview"]?.jsonPrimitive?.booleanOrNull ?: false)
                .takeIf {
                    parsed.isHttps &&
                        (parsed.host.endsWith(".yandex.net") || parsed.host.endsWith(".yandex.ru"))
                }
        }
    }

    override suspend fun files(id: String, quality: String, codecs: List<String>): List<String> {
        require(id.matches(Regex("[0-9]+")))
        require(quality.matches(Regex("[a-z0-9-]{1,16}")))
        require(codecs.isNotEmpty() && codecs.all { it.matches(Regex("[a-z0-9-]{1,16}")) })
        val ts = System.currentTimeMillis() / 1000
        val transport = "raw"
        val body =
            api.fileInfo(
                    "get-file-info",
                    mapOf(
                        "ts" to ts.toString(),
                        "trackId" to id,
                        "quality" to quality,
                        "codecs" to codecs.joinToString(","),
                        "transports" to transport,
                        "sign" to fileInfoSign(id, quality, codecs, transport, ts),
                    ),
                )
                .result()
        // API отдаёт ключи в camelCase (downloadInfo); snake_case оставлен на случай смены.
        val info =
            (body.jsonObject["downloadInfo"] ?: body.jsonObject["download_info"])?.jsonObject
                ?: return emptyList()
        if (info.str("transport") != "raw") return emptyList()
        return info
            .array("urls")
            .mapNotNull { it.jsonPrimitive.contentOrNull }
            .filter { it.startsWith("https://") }
    }

    override suspend fun account() =
        requireNotNull(read("account/status").jsonObject.getValue("account").str("uid")).also {
            require(it.toLong() > 0)
        }

    override suspend fun entries(uid: String) =
        read("users/$uid/likes/tracks")
            .jsonObject
            .getValue("library")
            .jsonObject
            .getValue("tracks")
            .jsonArray
            .associate { item ->
                val at =
                    item.str("timestamp")?.let { value ->
                        runCatching {
                                java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli()
                            }
                            .getOrNull()
                    }
                requireNotNull(item.str("id")) to at
            }

    override suspend fun change(uid: String, id: String, value: Boolean) {
        val action = if (value) "add-multiple" else "remove"
        check(
            "revision" in
                api.post("users/$uid/likes/tracks/$action", listOf(id)).result().jsonObject
        )
    }

    override suspend fun details(ids: List<String>) =
        api.post("tracks", ids).result().jsonArray.mapNotNull(::parse)

    override suspend fun playlists(uid: String) =
        read("users/$uid/playlists/list").jsonArray.mapNotNull { row ->
            row.str("kind")?.let { CollectionRef(it, row.str("title") ?: it) }
        }

    override suspend fun playlist(uid: String, kind: String): List<Remote> {
        require(kind.toLongOrNull() != null)
        val tracks = read("users/$uid/playlists/$kind").array("tracks")
        val known = tracks.mapNotNull { it.jsonObject["track"]?.let(::parse) }.associateBy { it.id }
        val ids = tracks.mapNotNull { it.str("id") ?: it.jsonObject["track"]?.str("id") }
        val extra =
            ids.filterNot { it in known }
                .distinct()
                .chunked(50)
                .flatMap { details(it) }
                .associateBy { it.id }
        return ids.mapNotNull { known[it] ?: extra[it] }
    }

    override suspend fun search(text: String, page: Int): Results {
        val r =
            read(
                "search",
                mapOf(
                    "text" to text,
                    "type" to "all",
                    "page" to page.toString(),
                    "nocorrect" to "False",
                ),
            )
        fun hits(k: String) = (r.jsonObject[k] as? JsonObject)?.array("results").orEmpty()
        return Results(
            hits("tracks").mapNotNull(::parse),
            hits("artists").mapNotNull(::parsePerformer),
            hits("albums").mapNotNull(::parseAlbum),
        )
    }

    override suspend fun artist(id: String): ArtistPage {
        require(id.isNotEmpty() && id.all(Char::isDigit))
        val data = read("artists/$id/brief-info").jsonObject
        val artist = data["artist"]?.let(::parsePerformer) ?: error("Missing artist")
        val tracks =
            data.array("popularTracks").mapNotNull(::parse).ifEmpty {
                read("artists/$id/tracks", mapOf("page" to "0", "page-size" to "20"))
                    .array("tracks")
                    .mapNotNull(::parse)
            }
        val albums =
            (data.array("albums") + data.array("lastReleases") + data.array("alsoAlbums"))
                .mapNotNull(::parseAlbum)
                .distinctBy { it.id }
        return ArtistPage(
            artist,
            tracks,
            albums,
            data.array("similarArtists").mapNotNull(::parsePerformer).filter { it.id != id },
        )
    }

    override suspend fun artistTracks(id: String, page: Int): List<Remote> {
        require(id.isNotEmpty() && id.all(Char::isDigit) && page >= 0)
        return read("artists/$id/tracks", mapOf("page" to page.toString(), "page-size" to "50"))
            .array("tracks")
            .mapNotNull(::parse)
    }

    override suspend fun album(id: String): List<Remote> {
        require(id.all(Char::isDigit) && id.isNotEmpty())
        val data = read("albums/$id/with-tracks")
        return data.array("volumes").flatMap { volume ->
            volume.jsonArray.mapNotNull { item ->
                parse(item)?.let {
                    it.copy(
                        albumId = id,
                        album = data.str("title") ?: it.album,
                        genre = it.genre ?: data.str("genre"),
                        year = it.year ?: data.str("year")?.toIntOrNull(),
                    )
                }
            }
        }
    }

    override suspend fun chart(): List<Remote> {
        val result = read("landing3/chart")
        val chart = result.jsonObject["chart"] as? JsonObject ?: result
        return chart.array("tracks").mapNotNull { parse(it.jsonObject["track"] ?: it) }
    }

    override suspend fun releases() =
        read("landing3/new-releases")
            .array("newReleases")
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull ?: (it as? JsonObject)?.str("id") }
            .distinct()

    override suspend fun stations() =
        read("rotor/stations/list", mapOf("language" to "ru")).jsonArray.mapNotNull { row ->
            val station = row.jsonObject["station"] as? JsonObject ?: return@mapNotNull null
            val id = station["id"] as? JsonObject ?: return@mapNotNull null
            val type = id.str("type") ?: return@mapNotNull null
            val tag = id.str("tag") ?: return@mapNotNull null
            Station("$type:$tag", station.str("name") ?: return@mapNotNull null)
        }

    override suspend fun station(id: String): List<Remote> {
        require(
            id.matches(Regex("""(artist|genre|mood|activity|moodenergyscore):[a-zA-Z0-9_-]+"""))
        )
        return read("rotor/station/$id/tracks").array("sequence").mapNotNull {
            it.jsonObject["track"]?.let(::parse)
        }
    }

    internal suspend fun rotor(path: String, data: JsonObject): ResponseBody =
        api.sendJson(
            "rotor/session/$path",
            data.toString().toRequestBody("application/json".toMediaType()),
        )

    internal suspend fun rotorPage(path: String, data: JsonObject) =
        rotor(path, data).result().jsonObject

    override suspend fun wave(after: String?) =
        read(
                "rotor/station/user:onyourwave/tracks",
                after?.let { mapOf("queue" to it) } ?: emptyMap(),
            )
            .array("sequence")
            .mapNotNull { it.jsonObject["track"]?.let(::parse) }

    override suspend fun similar(id: String) =
        read("tracks/$id/similar").array("similarTracks").mapNotNull(::parse)
}
