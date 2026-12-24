package io.exempale.provider

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** One downloadable rendition of a track as reported by download-info. */
data class AudioVariant(
    val codec: String,
    val kbps: Int,
    val url: String,
    val preview: Boolean,
    /** Код сервиса-источника: "ya" — Яндекс Музыка, "sc" — SoundCloud, "yt" — YouTube Music. */
    val source: String = "ya",
)

/**
 * Best-first ordering for sequential attempts. cap = null means best available: lossless renditions
 * go first, then mp3 by bitrate. With a cap only mp3 renditions within the cap are used, the
 * smallest rendition above the cap serves as fallback.
 */
fun pickVariants(list: List<AudioVariant>, cap: Int?): List<AudioVariant> {
    val full = list.filter { !it.preview && it.kbps > 0 }
    val mp3 = full.filter { it.codec == "mp3" }.sortedByDescending { it.kbps }
    val lossless = full.filter { it.codec != "mp3" }.sortedByDescending { it.kbps }
    if (cap == null) return lossless + mp3
    return mp3.filter { it.kbps <= cap } + mp3.filter { it.kbps > cap }.sortedBy { it.kbps }
}

/**
 * Подпись запроса get-file-info. Проверяется вместе с заголовком X-Yandex-Music-Client,
 * соответствующим ключу: для десктопного клиента YandexMusicDesktopAppWindows.
 */
internal const val DESKTOP_SIGN_KEY = "kzqU4XhfCaY6B6JTHODeq5"

internal fun fileInfoSign(
    trackId: String,
    quality: String,
    codecs: List<String>,
    transport: String,
    ts: Long,
    key: String = DESKTOP_SIGN_KEY,
): String {
    val message = "$ts$trackId$quality${codecs.joinToString("")}$transport"
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
    // Сервер ожидает подпись без завершающего символа padding'а.
    return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray())).dropLast(1)
}

/**
 * Turns a download-info variant into a short-lived direct link the same way public Yandex Music
 * clients do: fetch the signed XML, then sign it with the known public salt. Encrypted transports
 * are not supported.
 */
object Storage {
    private const val SALT = "XGRlBW9FXlekgbPrRHuSiA"
    private val client = OkHttpClient.Builder().followRedirects(false).build()

    private fun trusted(host: String) = host.endsWith(".yandex.net") || host.endsWith(".yandex.ru")

    suspend fun direct(variant: AudioVariant): String =
        withContext(Dispatchers.IO) {
            val url = variant.url.toHttpUrlOrNull()
            require(url != null && url.isHttps && trusted(url.host))
            val xml =
                client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    require(r.isSuccessful)
                    requireNotNull(r.body).bytes()
                }
            link(xml)
        }

    /** Pure XML to link conversion, kept public for tests. */
    fun link(xml: ByteArray): String {
        val factory = DocumentBuilderFactory.newInstance()
        try {
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        } catch (_: javax.xml.parsers.ParserConfigurationException) {
            // Some Android XML implementations do not support this feature.
            require(!xml.decodeToString().contains("<!DOCTYPE", ignoreCase = true))
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        fun text(name: String) =
            doc.getElementsByTagName(name).item(0)?.textContent?.trim().orEmpty()
        val host = text("host")
        val path = text("path")
        val ts = text("ts")
        val s = text("s")
        require(trusted(host))
        require(
            path.startsWith("/") &&
                !path.contains("..") &&
                path.matches(Regex("/[A-Za-z0-9_./:-]+"))
        )
        require(ts.matches(Regex("[0-9]+")))
        require(s.matches(Regex("[A-Za-z0-9]+")))
        val sign =
            MessageDigest.getInstance("MD5")
                .digest((SALT + path.substring(1) + s).toByteArray())
                .joinToString("") { "%02x".format(it) }
        return "https://$host/get-mp3/$sign/$ts$path"
    }

    /**
     * Готовые к скачиванию аудиофайлы разных сервисов. Разрешает прямой адрес по коду источника:
     * SoundCloud — запрос на transcoding, YouTube Music — ссылка googlevideo уже прямая.
     */
    private val resolverClient = OkHttpClient.Builder().followRedirects(false).build()

    suspend fun resolve(variant: AudioVariant): String = when (variant.source) {
        "sc" -> withContext(Dispatchers.IO) {
            val url = variant.url.toHttpUrlOrNull()
            require(url != null && url.isHttps && url.host == "api-v2.soundcloud.com")
            resolverClient.newCall(Request.Builder().url(url).build()).execute().use { r ->
                require(r.isSuccessful)
                val body = requireNotNull(r.body).string()
                val link =
                    Json.parseToJsonElement(body).jsonObject["url"]?.jsonPrimitive?.contentOrNull
                requireNotNull(link) { "SoundCloud не отдал ссылку на поток" }
                require(link.startsWith("https://"))
                link
            }
        }
        "yt" -> withContext(Dispatchers.IO) {
            val url = variant.url.toHttpUrlOrNull()
            require(url != null && url.isHttps && url.host.endsWith(".googlevideo.com"))
            require(url.queryParameter("signature") != null)
            url.toString()
        }
        // Spotify: адрес уже выдан librespot-мостом (локальный файл или расшифрованный поток).
        "sp" -> variant.url
        else -> direct(variant)
    }
}
