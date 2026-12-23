package io.exempale.provider

/** Коды музыкальных сервисов XMP и их отображение в интерфейсе. */
object Sources {
    const val YANDEX = "ya"
    const val SOUNDCLOUD = "sc"
    const val SPOTIFY = "sp"
    const val YOUTUBE = "yt"
    const val TELEGRAM = "tg"

    /** Префикс удалённого идентификатора: "sp-abc", "sc-123", "yt-dQw4". */
    fun prefix(source: String) = "$source-"

    fun of(remoteId: String): String = remoteId.substringBefore('-', "")

    fun title(source: String) =
        when (source) {
            YANDEX -> "Яндекс Музыка"
            SOUNDCLOUD -> "SoundCloud"
            SPOTIFY -> "Spotify"
            YOUTUBE -> "YouTube Music"
            TELEGRAM -> "Telegram"
            else -> source
        }
}

/**
 * Реестр подключённых сервисов. Каждый провайдер создаётся по своему токену сессии:
 * Яндекс — OAuth-токен, SoundCloud — client_id + OAuth, Spotify — cookie sp_dc,
 * YouTube Music — cookie веб-сессии.
 */
class Providers(
    val yandexToken: String? = null,
    val soundcloudSession: Pair<String, String?>? = null,
    val spotifyCookie: String? = null,
    val youtubeCookie: String? = null,
) {
    private val yandex by lazy { yandexToken?.let { Yandex(it) } }
    private val sc by lazy { soundcloudSession?.let { Soundcloud(it.first, it.second) } }
    private val sp by lazy { spotifyCookie?.let { Spotify(it) } }
    private val yt by lazy { youtubeCookie?.let { YouTubeMusic(it) } }

    /** Провайдер по коду источника, null — сервис не подключён. */
    fun bySource(source: String): MusicProvider? =
        when (source) {
            Sources.YANDEX -> yandex
            Sources.SOUNDCLOUD -> sc
            Sources.SPOTIFY -> sp
            Sources.YOUTUBE -> yt
            else -> null
        }
}
