package io.exempale.provider

import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Клиент YouTube Music по мотивам ytmusicapi: внутренний InnerTube API
 * music.youtube.com/youtubei/v1 в контексте WEB_REMIX. Авторизация — cookie веб-сессии
 * (SAPISID и __Secure-…PAPISID), в заголовке SAPISIDHASH. Аудио — эндпоинт /player в
 * контексте ANDROID_MUSIC, как это делают NewPipeExtractor и yt-dlp.
 */
class YouTubeMusic internal constructor(cookie: String, testing: OkHttpClient?) : MusicProvider {
    constructor(cookie: String) : this(cookie, null)

    companion object {
        const val SOURCE = "yt"
        private const val API = "https://music.youtube.com/youtubei/v1/"
        private const val ORIGIN = "https://music.youtube.com"
        private const val WEB_REMIX = "WEB_REMIX"
        private val WEB_REMIX_VERSION: String
            get() = "1." + java.time.LocalDate.now(java.time.ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE) + ".01.00"
        private const val ANDROID_MUSIC = "ANDROID_MUSIC"
        private const val ANDROID_MUSIC_VERSION = "6.42.52"
        private const val ANDROID_SDK = 33

        /** SAPISID из строки cookie: предпочтение защищённым вариантам. */
        internal fun sapisid(cookie: String): String? =
            cookie.split(";").map { it.trim() }.firstOrNull {
                it.startsWith("__Secure-3PAPISID=") ||
                    it.startsWith("__Secure-1PAPISID=") ||
                    it.startsWith("SAPISID=")
            }?.substringAfter("=")?.takeIf { it.isNotBlank() }
    }

    private val cookie = cookie.trim()

    private fun sapisid(): String? = sapisid(this.cookie)

    private val client =
        testing
            ?: OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .build()
                )
            }.build()

    /** Подпись SAPISIDHASH: <время>_<sha1(время + " " + SAPISID + " " + origin)>. */
    private fun sapisidHash(): String? {
        val sid = sapisid() ?: return null
        val ts = System.currentTimeMillis() / 1000
        val hash =
            MessageDigest.getInstance("SHA-1")
                .digest("$ts $sid $ORIGIN".toByteArray())
                .joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${ts}_$hash"
    }

    private fun context(client: String, version: String) = buildJsonObject {
        putJsonObject("client") {
            put("clientName", client)
            put("clientVersion", version)
            put("hl", "en")
            put("gl", Locale.getDefault().country.takeIf { it.length == 2 } ?: "US")
        }
        putJsonObject("user") {}
    }

    private suspend fun post(endpoint: String, body: String, innerTube: Boolean = true, authenticated: Boolean = true): JsonElement =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url((API + endpoint).toHttpUrl().newBuilder()
                .addQueryParameter("alt", "json").build())
            val requestBuilder =
                if (innerTube)
                    builder
                        .header("X-Goog-Api-Format-Version", "2")
                        .header("X-Youtube-Client-Name", "67")
                        .header("X-Youtube-Client-Version", WEB_REMIX_VERSION)
                        .header("X-Goog-AuthUser", "0")
                        .header("X-Origin", ORIGIN)
                        .header("Origin", ORIGIN)
                        .header("Referer", ORIGIN + "/")
                else builder
            if (authenticated && cookie.isNotEmpty()) {
                requestBuilder.header("Cookie", cookie)
                sapisidHash()?.let { requestBuilder.header("Authorization", it) }
            }
            val request =
                requestBuilder
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
            client.newCall(request).execute().use { r ->
                val text = requireNotNull(r.body).string()
                when {
                    r.code == 401 || r.code == 403 ->
                        throw ProviderException("Сессия YouTube Music недействительна. Войдите снова.", r.code)
                    !r.isSuccessful ->
                        throw ProviderException("YouTube Music · HTTP ${r.code}", r.code)
                    else -> json.parseToJsonElement(text.ifBlank { "{}" })
                }
            }
        }

    private suspend fun browse(browseId: String) =
        post("browse", json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("browseId", browseId)
            put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
        }))

    private suspend fun collectionRows(id: String): List<Remote> {
        var data = browse(id)
        if (listItems(data).isEmpty() && findAll(data, "musicPlaylistShelfRenderer").isEmpty() &&
            findAll(data, "musicShelfRenderer").isEmpty())
            throw ProviderException("YouTube Music: коллекция недоступна")
        val rows = mutableListOf<Remote>()
        val seen = mutableSetOf<String>()
        while (true) {
            rows += listItems(data).mapNotNull(::parseItem)
            val token = findAll(data, "nextContinuationData").firstOrNull()
                ?.obj("nextContinuationData")?.str("continuation")
                ?: findAll(data, "continuationCommand").firstOrNull()
                    ?.obj("continuationCommand")?.str("token")
                ?: break
            if (!seen.add(token)) throw ProviderException("YouTube Music: повтор страницы")
            data = post("browse", buildJsonObject {
                put("continuation", token)
                put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
            }.toString())
            if (data !is JsonObject || data.isEmpty())
                throw ProviderException("YouTube Music: неполный ответ коллекции")
        }
        return rows.distinctBy { it.id }
    }

    private suspend fun player(videoId: String): JsonElement = withContext(Dispatchers.IO) {
        val body = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", ANDROID_MUSIC)
                    put("clientVersion", ANDROID_MUSIC_VERSION)
                    put("androidSdkVersion", ANDROID_SDK)
                    put("osName", "Android")
                    put("osVersion", "13")
                    put("hl", "en")
                    put("gl", "US")
                }
            }
        })
        val request =
            Request.Builder().url((API + "player").toHttpUrl())
                .header("User-Agent", "com.google.android.apps.youtube.music/$ANDROID_MUSIC_VERSION (Linux; U; Android 13) gzip")
                .header("X-Youtube-Client-Name", "21")
                .header("X-Youtube-Client-Version", ANDROID_MUSIC_VERSION)
                .apply {
                    if (cookie.isNotEmpty()) header("Cookie", cookie)
                }
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
        client.newCall(request).execute().use { r ->
            val text = requireNotNull(r.body).string()
            if (!r.isSuccessful) throw ProviderException("YouTube Music · HTTP ${r.code}", r.code)
            json.parseToJsonElement(text.ifBlank { "{}" })
        }
    }

    // ——— Обход дерева InnerTube: точные пути меняются, ищем по именам ключей. ———

    private fun walk(node: JsonElement, visit: (JsonElement) -> Unit) {
        visit(node)
        when (node) {
            is JsonObject -> node.values.forEach { walk(it, visit) }
            is JsonArray -> node.forEach { walk(it, visit) }
            else -> {}
        }
    }

    private fun findAll(node: JsonElement, key: String): List<JsonElement> {
        val out = mutableListOf<JsonElement>()
        walk(node) { if (it is JsonObject && it.containsKey(key)) out += it }
        return out
    }

    /** Returns the values of renderer and endpoint keys, rather than their enclosing objects. */
    private fun objects(node: JsonElement, key: String): List<JsonObject> =
        findAll(node, key).mapNotNull { it.obj(key) }

    private fun videoId(item: JsonObject): String? =
        item.obj("playlistItemData")?.str("videoId")
            ?: item.obj("navigationEndpoint")?.obj("watchEndpoint")?.str("videoId")
            ?: objects(item, "watchEndpoint").firstNotNullOfOrNull { it.str("videoId") }
            ?: item.str("videoId")

    private fun browseIds(item: JsonElement): List<String> =
        objects(item, "browseEndpoint").mapNotNull { it.str("browseId") }

    private fun firstObject(node: JsonElement, vararg path: String): JsonObject? {
        var cur: JsonElement = node
        for (key in path) {
            cur = (cur as? JsonObject)?.obj(key) ?: return null
        }
        return cur as? JsonObject
    }

    private fun runs(node: JsonElement?): String {
        if (node == null) return ""
        val all = findAll(node, "runs")
        val texts = mutableListOf<String>()
        for (r in all) {
            for (run in r.array("runs")) texts += run.str("text").orEmpty()
        }
        val simple = (node as? JsonObject)?.str("simpleText")
        return texts.joinToString("").ifBlank { simple.orEmpty() }
    }

    private fun runsFirst(node: JsonElement?): String {
        if (node == null) return ""
        val r = findAll(node, "runs").firstOrNull()?.array("runs")?.firstOrNull()
        return r?.str("text") ?: (node as? JsonObject)?.str("simpleText").orEmpty()
    }

    private fun thumb(node: JsonElement): String? {
        val thumbs = findAll(node, "musicThumbnailRenderer").firstOrNull()
            ?.obj("thumbnail")?.array("thumbnails")?.lastOrNull()
            ?: findAll(node, "thumbnails").firstOrNull()?.array("thumbnails")?.lastOrNull()
        return thumbs?.str("url")
    }

    private fun shelfTitle(shelf: JsonObject): String {
        val runs = shelf.obj("title")
        return runsFirst(runs)
    }

    /** Строка musicResponsiveListItemRenderer или playlistPanelVideoRenderer → Remote. */
    private fun parseItem(item: JsonObject): Remote? {
        val videoId = videoId(item) ?: return null
        // Панель очереди: playlistPanelVideoRenderer с прямыми полями.
        if (item.containsKey("longBylineText")) {
            val byline = runs(item.obj("longBylineText"))
            val parts = byline.split(" • ")
            val length = runs(item.obj("lengthText"))
            return Remote(
                videoId,
                runsFirst(item.obj("title")),
                parts.firstOrNull().orEmpty(),
                "",
                thumb(item),
                clockMs(length),
                null, null, null, emptyList(),
                SOURCE,
            )
        }
        // Универсальная строка списка.
        val columns = item.array("flexColumns")
        if (columns.isEmpty()) return null
        val title = runsFirst(columns.firstOrNull()?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text"))
        if (title.isBlank()) return null
        val meta = runs(columns.getOrNull(1)?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text"))
        // Формат: "Исполнитель • Альбом • N просмотров" или "Исполнитель • Альбом".
        val parts = meta.split(" • ").map { it.trim() }.filter { it.isNotBlank() }
        val length = item.array("fixedColumns").firstOrNull()
            ?.obj("musicResponsiveListItemFixedColumnRenderer")?.obj("text")?.let { runs(it) }
            ?: parts.lastOrNull { ':' in it && clockMs(it) > 0L }
            ?: item.str("lengthText")
        val albumId = browseIds(columns.getOrNull(1) ?: item).firstOrNull { it.startsWith("MPREb_") }
        val artistEntry = objects(columns.getOrNull(1) ?: item, "browseEndpoint")
            .firstOrNull { it.str("browseId")?.startsWith("UC") == true }
        val year = parts.firstOrNull { p -> p.toIntOrNull() != null && p.length == 4 }?.toIntOrNull()
        val artistName = parts.firstOrNull { it !in listOf("Song", "Video", "Песня", "Трек", "Видео") && (':' !in it || clockMs(it) == 0L) }.orEmpty()
        val album = if (albumId != null) parts.dropWhile { it != artistName }.getOrNull(1) else null
        return Remote(
            videoId,
            title,
            artistName,
            album.orEmpty(),
            thumb(item),
            clockMs(length),
            null,
            year,
            albumId,
            listOfNotNull(
                artistEntry?.let {
                    Performer(it.str("browseId"), artistName, null, SOURCE)
                }
            ),
            SOURCE,
        )
    }

    /** All music rows, including playlist entries with playlistItemData.videoId. */
    private fun listItems(node: JsonElement): List<JsonObject> =
        (objects(node, "musicResponsiveListItemRenderer") + objects(node, "playlistPanelVideoRenderer"))
            .mapNotNull { row -> videoId(row)?.let { it to row } }
            .distinctBy { it.first }
            .map { it.second }

    /** Карточка musicTwoRowItemRenderer → альбом или исполнитель. */
    private sealed class Card {
        data class AsAlbum(val id: String, val title: String, val artist: String, val cover: String?, val year: Int?) : Card()
        data class AsArtist(val id: String, val name: String, val photo: String?) : Card()
    }

    private fun parseCard(item: JsonObject): Card? {
        val browseId = item.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
            ?: return null
        val title = runsFirst(item.obj("title"))
        val subtitle = runs(item.obj("subtitle")).split(" • ").map { it.trim() }
        val cover = thumb(item)
        return when {
            browseId.startsWith("MPREb_") -> Card.AsAlbum(
                browseId,
                title,
                subtitle.firstOrNull().orEmpty(),
                cover,
                subtitle.firstOrNull { it.toIntOrNull() != null && it.length == 4 }?.toIntOrNull(),
            )
            browseId.startsWith("UC") -> Card.AsArtist(browseId, title, cover)
            browseId.startsWith("VL") || browseId.startsWith("PL") -> null
            else -> null
        }
    }

    private val detailCache = ConcurrentHashMap<String, Remote>()

    // ——— Реализация MusicProvider ———

    suspend fun verifyConnection() {
        val data = post("account/account_menu", buildJsonObject {
            put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
        }.toString())
        if (objects(data, "activeAccountHeaderRenderer").isEmpty())
            throw ProviderException("Войдите в аккаунт YouTube Music")
    }

    override suspend fun account(): String {
        // Внутренний API аккаунт не отдаёт по id; устойчивый ключ сессии — подпись SAPISIDHASH.
        val sid = sapisid() ?: throw ProviderException("Нет сессии YouTube Music")
        return MessageDigest.getInstance("SHA-256").digest(sid.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    override suspend fun downloadInfo(id: String): List<AudioVariant> {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        val data = try { player(id) } catch (e: ProviderException) {
            if (e.statusCode != 400) throw e
            post("player", buildJsonObject {
                put("videoId", id)
                put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
            }.toString())
        }
        val status = data.obj("playabilityStatus")?.str("status")
        if (status != null && status != "OK") {
            val reason = data.obj("playabilityStatus")?.str("reason").orEmpty()
            throw ProviderException("YouTube Music: " + reason.ifBlank { "Аудио недоступно" })
        }
        val formats = data.obj("streamingData")?.array("adaptiveFormats").orEmpty()
        val direct = formats.mapNotNull { f ->
            val mime = f.str("mimeType") ?: return@mapNotNull null
            if (!mime.startsWith("audio/")) return@mapNotNull null
            val url = f.str("url") ?: return@mapNotNull null
            val codec =
                when {
                    mime.contains("mp4") -> "m4a"
                    mime.contains("webm") -> "opus"
                    mime.contains("mp3") -> "mp3"
                    else -> mime.substringAfter("audio/").substringBefore(';')
                }
            val kbps = (f.long("bitrate") ?: 0L).toInt() / 1000
            if (kbps == 0) return@mapNotNull null
            AudioVariant(codec, kbps, url, false, SOURCE)
        }.sortedByDescending { it.kbps }
        if (direct.isNotEmpty()) return direct
        return try { PublicYouTubeAudio.formats(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { throw ProviderException("YouTube Music: публичный аудиопоток недоступен") }
    }

    override suspend fun files(id: String, quality: String, codecs: List<String>): List<String> {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        val variants = downloadInfo(id)
        val matching = variants.filter { it.codec in codecs }
        val candidates = matching.ifEmpty { variants }
        val cap = when (quality) {
            "lossless" -> Int.MAX_VALUE
            "hq" -> 320
            else -> 192
        }
        val picked =
            candidates.filter { it.kbps <= cap }.ifEmpty { candidates.lastOrNull()?.let { listOf(it) } }
                .orEmpty().ifEmpty { candidates }
        return picked.sortedByDescending { it.kbps }.map { it.url }.distinct()
    }

    override suspend fun entries(uid: String): Map<String, Long?> =
        likedRows().associate { it.id to null }

    /** Разобранные строки плейлиста «Понравившиеся» (VLLM): кэшируются для details(). */
    private suspend fun likedRows(): List<Remote> {
        val rows = collectionRows("VLLM")
        rows.forEach { detailCache[it.id] = it }
        return rows
    }

    override suspend fun change(uid: String, id: String, value: Boolean) {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        val endpoint = if (value) "like/like" else "like/removelike"
        val body = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            putJsonObject("context") { putJsonObject("client") {
                put("clientName", WEB_REMIX)
                put("clientVersion", WEB_REMIX_VERSION)
            } }
            putJsonObject("target") { put("videoId", id) }
        })
        post(endpoint, body)
    }

    override suspend fun details(ids: List<String>): List<Remote> {
        val cached = ids.mapNotNull { detailCache[it] }
        val missing = ids.filter { !detailCache.containsKey(it) }
        val fetched = missing.mapNotNull { single(it) }
        fetched.forEach { detailCache[it.id] = it }
        return (cached + fetched).distinctBy { it.id }
    }

    /** Метаданные одного трека: /player содержит videoDetails, этого достаточно. */
    private suspend fun single(id: String): Remote? {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        val data = player(id)
        val details = data.obj("videoDetails") ?: return null
        val title = details.str("title") ?: return null
        val thumbs =
            details.array("thumbnails").lastOrNull()?.str("url")
        val length = details.long("lengthSeconds")?.let { it * 1000 } ?: 0
        val author = details.str("author").orEmpty()
        return Remote(
            details.str("videoId") ?: id,
            title,
            author,
            "",
            thumbs,
            length,
            null, null, null,
            emptyList(),
            SOURCE,
        )
    }

    override suspend fun playlists(uid: String): List<CollectionRef> {
        val data = browse("FEmusic_liked_playlists")
        val out = mutableListOf<CollectionRef>()
        for (row in objects(data, "musicResponsiveListItemRenderer") + objects(data, "musicTwoRowItemRenderer")) {
                run {
                val browseId = browseIds(row).firstOrNull() ?: return@run
                if (!browseId.startsWith("VL") && !browseId.startsWith("PL")) return@run
                val title =
                    runsFirst(row.array("flexColumns").firstOrNull()?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text"))
                out += CollectionRef(browseId.removePrefix("VL"), title.ifBlank { runsFirst(row.obj("title")).ifBlank { browseId } })
            }
        }
        return out.distinctBy { it.kind }
    }

    override suspend fun playlist(uid: String, kind: String): List<Remote> {
        require(kind.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        val rows = collectionRows("VL" + kind)
        rows.forEach { detailCache[it.id] = it }
        return rows
    }

    override suspend fun search(text: String, page: Int): Results {
        if (page > 0 || text.isBlank()) return Results(emptyList(), emptyList(), emptyList())
        val body = buildJsonObject {
            put("query", text)
            put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
        }.toString()
        val data = try {
            post("search", body)
        } catch (e: ProviderException) {
            if (e.statusCode !in setOf(401, 403) || cookie.isEmpty()) throw e
            post("search", body, authenticated = false)
        }
        val songs = mutableListOf<Remote>()
        val artists = mutableListOf<Performer>()
        val albums = mutableListOf<Album>()
        for (row in objects(data, "musicResponsiveListItemRenderer")) {
            val textColumns = row.array("flexColumns")
            val title = runsFirst(textColumns.firstOrNull()?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text"))
            if (title.isBlank()) continue
            val endpoint = row.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
                ?: browseIds(textColumns.firstOrNull() ?: row).firstOrNull()
            when {
                endpoint?.startsWith("UC") == true ->
                    artists += Performer(endpoint, title, thumb(row), SOURCE)
                endpoint?.startsWith("MPREb_") == true ->
                    albums += Album(endpoint, title, runs(textColumns.getOrNull(1)).split(" • ")
                        .firstOrNull { it !in listOf("Album", "Single", "Альбом", "Сингл") && it.toIntOrNull() == null }.orEmpty(), thumb(row), SOURCE)
                else -> parseItem(row)?.let(songs::add)
            }
        }
        for (card in objects(data, "musicCardShelfRenderer")) {
            val title = runsFirst(card.obj("title"))
            if (title.isBlank()) continue
            val endpoint = card.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
                ?: browseIds(card.obj("title") ?: card).firstOrNull()
            val subtitle = runs(card.obj("subtitle")).split(" • ").filter { it.isNotBlank() }
            when {
                endpoint?.startsWith("UC") == true -> {
                    artists.add(0, Performer(endpoint, title, thumb(card), SOURCE))
                    val cardIds = listItems(card).mapNotNull { videoId(it) }.toSet()
                    for (i in songs.indices) if (songs[i].id in cardIds && songs[i].artist.isBlank())
                        songs[i] = songs[i].copy(artist = title, performers = listOf(Performer(endpoint, title, thumb(card), SOURCE)))
                }
                endpoint?.startsWith("MPREb_") == true ->
                    albums.add(0, Album(endpoint, title, subtitle.lastOrNull().orEmpty(), thumb(card), SOURCE))
                else -> {
                    val id = videoId(card)
                    if (id != null)
                        songs.add(0, Remote(id, title, subtitle.firstOrNull { it !in listOf("Song", "Video", "Песня", "Видео") }.orEmpty(),
                            "", thumb(card), subtitle.filter { ':' in it }.maxOfOrNull { clockMs(it) } ?: 0L, null, null, source = SOURCE))
                }
            }
        }
        for (card in objects(data, "musicTwoRowItemRenderer").mapNotNull(::parseCard)) {
            when (card) {
                is Card.AsArtist -> artists += Performer(card.id, card.name, card.photo, SOURCE)
                is Card.AsAlbum -> albums += Album(card.id, card.title, card.artist, card.cover, SOURCE)
            }
        }
        if (songs.isEmpty()) songs += listItems(data).mapNotNull(::parseItem)
        songs.forEach { detailCache[it.id] = it }
        return Results(songs.distinctBy { it.id }.take(50), artists.distinctBy { it.id }.take(20), albums.distinctBy { it.id }.take(20))
    }

    override suspend fun artist(id: String): ArtistPage {
        require(id.startsWith("UC") || id.matches(Regex("[A-Za-z0-9_-]{6,40}")))
        val data = browse(id)
        val header =
            firstObject(data, "header", "musicImmersiveBaseHeaderRenderer")
                ?: firstObject(data, "header", "musicDetailHeaderRenderer")
        val name =
            header?.let { runsFirst(it.obj("title")) }.orEmpty()
        val photo = header?.let { thumb(it) }
        val tracks = mutableListOf<Remote>()
        val albums = mutableListOf<Album>()
        val similar = mutableListOf<Performer>()
        for (shelf in objects(data, "musicShelfRenderer")) {
            val rows = shelf.array("contents").mapNotNull { it as? JsonObject }
            if (name.isNotBlank() && tracks.isEmpty())
                tracks += rows.mapNotNull { parseItem(it.obj("musicResponsiveListItemRenderer") ?: it) }.map { it.copy(artist = name) }
        }
        for (carousel in objects(data, "musicCarouselShelfRenderer")) {
            val title = shelfTitle(carousel)
            val cards = objects(carousel, "musicTwoRowItemRenderer").mapNotNull { parseCard(it) }
            when {
                title.contains("Album") || title.contains("альбом") || title.contains("Single") || title.contains("сингл") ->
                    cards.forEach { if (it is Card.AsAlbum) albums += Album(it.id, it.title, name, it.cover, SOURCE) }
                title.contains("Fans") || title.contains("fanat") || title.contains("похож") || title.contains("similar") ->
                    cards.forEach { if (it is Card.AsArtist && it.id != id) similar += Performer(it.id, it.name, it.photo, SOURCE) }
            }
        }
        if (albums.isEmpty()) {
            objects(data, "musicTwoRowItemRenderer").mapNotNull { parseCard(it) }
                .forEach { if (it is Card.AsAlbum) albums += Album(it.id, it.title, name, it.cover, SOURCE) }
        }
        return ArtistPage(Performer(id, name.ifBlank { id }, photo, SOURCE), tracks, albums.distinctBy { it.id }, similar)
    }

    override suspend fun artistTracks(id: String, page: Int): List<Remote> {
        if (page > 0) return emptyList()
        return artist(id).tracks
    }

    override suspend fun album(id: String): List<Remote> {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        val browseId = if (id.startsWith("MPREb_") || id.startsWith("VL") || id.startsWith("OLAK")) id else "MPREb_$id"
        val data = browse(browseId)
        val header = firstObject(data, "header", "musicDetailHeaderRenderer")
        val title = header?.let { runsFirst(it.obj("title")) }.orEmpty()
        val cover = header?.let { thumb(it) }
        val subtitle = header?.let { runs(it.obj("subtitle")) }.orEmpty()
        val parts = subtitle.split(" • ").map { it.trim() }
        val artistName = parts.firstOrNull().orEmpty()
        val year = parts.firstOrNull { it.toIntOrNull() != null && it.length == 4 }?.toIntOrNull()
        return listItems(data).mapNotNull { parseItem(it) }.map {
            it.copy(album = it.album.ifBlank { title }, artist = it.artist.ifBlank { artistName }, year = it.year ?: year, cover = it.cover ?: cover)
        }.also { rows -> rows.forEach { detailCache[it.id] = it } }
    }

    /** Чарты: раздел FEmusic_charts, первая полка. */
    override suspend fun chart(): List<Remote> {
        val data = runCatching { browse("FEmusic_charts") }.getOrNull() ?: return emptyList()
        return listItems(data).mapNotNull { parseItem(it) }.distinctBy { it.id }.take(50)
    }

    override suspend fun releases(): List<String> {
        val data = runCatching { browse("FEmusic_new_releases") }.getOrNull() ?: return emptyList()
        return objects(data, "musicTwoRowItemRenderer")
            .mapNotNull { card -> parseCard(card) }
            .filterIsInstance<Card.AsAlbum>()
            .map { it.id }
            .distinct()
            .take(30)
    }

    override suspend fun stations() = listOf(Station("chart", "Популярное"), Station("personal", "Для вас"))

    override suspend fun station(id: String) = when (id) {
        "chart" -> chart()
        "personal" -> wave()
        else -> emptyList()
    }

    /** Персональная волна: радиостанция по последним понравившимся трекам (/next RDAMVM). */
    override suspend fun wave(after: String?): List<Remote> {
        val seed = detailCache.keys.firstOrNull { !it.startsWith("name:") }
            ?: likedRows().firstOrNull()?.id
            ?: return emptyList()
        return radio(seed)
    }

    override suspend fun similar(id: String): List<Remote> {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        return runCatching { radio(id) }.getOrDefault(emptyList())
    }

    private suspend fun radio(videoId: String): List<Remote> {
        val body = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("videoId", videoId)
            put("playlistId", "RDAMVM$videoId")
            put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
        })
        val data = post("next", body)
        val rows = listItems(data).mapNotNull { parseItem(it) }.filter { it.id != videoId }
        rows.forEach { detailCache[it.id] = it }
        return rows.distinctBy { it.id }.take(50)
    }
}
