package io.exempale.xmp

import android.media.audiofx.Equalizer
import android.net.Uri
import androidx.core.content.edit
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.media3.common.*
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.*
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.room.withTransaction
import dagger.hilt.android.AndroidEntryPoint
import io.exempale.provider.PersonalRadio
import io.exempale.provider.RadioEvent
import io.exempale.provider.Yandex
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

// MediaController may strip local tags. Keep short-lived fallback URLs inside the app process.
private val youtubeAlternates by lazy { android.util.LruCache<String, List<String>>(64) }

internal const val DURATION_KEY = "xmp.durationMs"

fun Player.displayDuration(fallback: Long = 0L): Long =
    if (currentMediaItem?.mediaId.isLiveRadio()) 0L
    else
        duration.takeIf { it > 0 }
            ?: currentMediaItem?.mediaMetadata?.extras?.getLong(DURATION_KEY)?.takeIf { it > 0 }
            ?: fallback.coerceAtLeast(0)

internal fun playbackFraction(position: Long, duration: Long): Float =
    if (duration > 0) (position.toDouble() / duration).coerceIn(0.0, 1.0).toFloat() else 0f

data class PlaybackTime(val position: Long, val duration: Long) {
    val fraction: Float
        get() = playbackFraction(position, duration)
}

fun Player.displayTime(fallback: Long = 0L): PlaybackTime {
    val total = displayDuration(fallback)
    val elapsed = currentPosition.coerceAtLeast(0)
    return PlaybackTime(if (total > 0) elapsed.coerceAtMost(total) else elapsed, total)
}

fun Player.displayProgress(fallback: Long = 0L): Float = displayTime(fallback).fraction

internal fun durationMetadata(ms: Long) =
    android.os.Bundle().apply { if (ms > 0) putLong(DURATION_KEY, ms) }

fun Song.item() =
    MediaItem.Builder()
        .setMediaId(track.id)
        .setUri(
            if (path?.startsWith("content://") == true) path.toUri()
            else Uri.fromFile(File(requireNotNull(path)))
        )
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setExtras(durationMetadata(track.ms))
                .setArtist(track.artist)
                .setTitle(track.title)
                .setAlbumTitle(track.album)
                .setArtworkUri(
                    track.art?.let {
                        if (it.startsWith("/")) Uri.fromFile(File(it)) else it.toUri()
                    }
                )
                .build()
        )
        .build()

/**
 * Прямая ссылка на стрим трека любого подключённого сервиса. У Яндекса уровни качества — как у
 * загрузок (настройка «Качество загрузки»), у остальных сервисов свой выбор кодеков. Не скачанные и
 * не лайкнутые треки волна играет этими ссылками.
 */
suspend fun Repository.streamUrl(remoteId: String, source: String = "ya"): String? =
    streamUrls(remoteId, source).firstOrNull()

private suspend fun Repository.streamUrls(remoteId: String, source: String): List<String> {
    val cap =
        context.settings.data
            .first()[androidx.datastore.preferences.core.intPreferencesKey("dlq")]
            .takeIf { it != 0 }
    val tiers =
        when (source) {
            "sc" ->
                if (cap == null || cap > 192)
                    listOf("hq" to listOf("mp3"), "nq" to listOf("aac", "mp3"))
                else listOf("nq" to listOf("aac", "mp3"))
            "yt" -> listOf(youtubeQuality(cap) to listOf("m4a", "opus", "mp3"))
            "sp" ->
                listOf(
                    (when (cap) {
                        128 -> "low"
                        192 -> "nq"
                        else -> "hq"
                    }) to listOf("ogg_vorbis")
                )
            else ->
                when (cap) {
                    128,
                    192 -> listOf("nq" to listOf("aac", "he-aac", "mp3"))
                    320 -> listOf("hq" to listOf("mp3"), "nq" to listOf("aac", "he-aac", "mp3"))
                    else ->
                        listOf(
                            "lossless" to listOf("flac"),
                            "hq" to listOf("mp3"),
                            "nq" to listOf("aac", "he-aac", "mp3"),
                        )
                }
        }
    try {
        val api = searchProvider(source)
        for ((quality, codecs) in tiers) {
            try {
                val urls = api.files(remoteId, quality, codecs).distinct()
                if (urls.isNotEmpty()) return urls
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return emptyList()
    }
    return emptyList()
}

/** Элемент очереди для стрима трека сервиса: mediaId вида <код источника>-<id трека>. */
internal const val HISTORY_UNAVAILABLE =
    "Демо недоступно. В медиатеке и подключённых сервисах такой записи нет."

internal suspend fun Repository.historyRecording(song: AirSong, library: List<Song>): MediaItem? {
    val local = library.firstOrNull {
        !it.path.isNullOrBlank() && song.matches(it.track.title, it.track.artist)
    }
    if (local != null) return local.item()
    val sources = playbackSources(context)
    for (source in sources) {
        try {
            val matches = provider(source).search(song.query).songs.filter {
                song.matches(it.title, it.artist)
            }
            for (match in matches.take(2)) {
                currentCoroutineContext().ensureActive()
                streamItem(this, match)?.let { return it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The other connected catalogs remain available.
        }
    }
    return null
}

suspend fun streamItem(
    repo: Repository,
    r: io.exempale.provider.Remote,
): androidx.media3.common.MediaItem? {
    val urls = repo.streamUrls(r.id, r.source)
    val url = urls.firstOrNull() ?: return null
    if (r.source == "yt" && urls.size > 1) youtubeAlternates.put(url, urls.drop(1))
    return r.streamMetadata().buildUpon().setUri(url)
        .apply { if (r.source == "sp") setMimeType(MimeTypes.AUDIO_OGG) }.build()
}

internal fun io.exempale.provider.Remote.streamMetadata(): MediaItem {
    val r = this
    val meta =
        MediaMetadata.Builder()
            .setExtras(
                durationMetadata(r.ms).apply {
                    putStringArray("artistNames", r.performers.map { it.name }.toTypedArray())
                    putStringArray("artistIds", r.performers.map { it.id }.toTypedArray())
                }
            )
            .setTitle(r.title)
            .setArtist(r.artist)
            .setGenre(r.genre)
            .setAlbumTitle(r.album)
            .setArtworkUri(
                r.cover?.let { if (it.startsWith("/")) Uri.fromFile(File(it)) else it.toUri() }
            )
            .build()
    return MediaItem.Builder()
        .setMediaId(requireNotNull(trackKey(r.source, r.id)))
        .setMediaMetadata(meta)
        .build()
}

fun waveQueue(
    local: List<MediaItem>,
    remote: List<MediaItem>,
    profile: Profile,
    known: Set<String>,
    previous: String? = null,
): List<MediaItem> {
    val downloaded = if (profile.onlyNew || !profile.downloaded) emptyList() else local
    val items =
        if (profile.mode == "ONLINE") remote + downloaded
        else
            buildList {
                for (i in 0 until maxOf(downloaded.size, remote.size)) {
                    downloaded.getOrNull(i)?.let { add(it) }
                    remote.getOrNull(i)?.let { add(it) }
                }
            }
    val recordings = RecordingSet()
    return mixByFreshness(
        items.distinctBy { it.mediaId }.filter { recordings.add(it.recording()) },
        profile,
        { it.mediaId !in known },
        { it.mediaMetadata.artist?.toString().orEmpty() },
        previous,
    )
}

fun knownWaveIds(
    library: List<Song>,
    rows: List<io.exempale.provider.Remote>,
    played: Set<String>,
): Set<String> {
    val byTitle = library.groupBy { it.track.title.lowercase() }
    return played +
        library.filterNot(::isNew).map { it.track.id } +
        rows
            .filterNot { remoteIsNew(it, byTitle[it.title.lowercase()].orEmpty(), played) }
            .mapNotNull { trackKey(it.source, it.id) }
}

fun artworkRequest(context: android.content.Context, url: String) =
    coil.request.ImageRequest.Builder(context)
        .data(io.exempale.provider.youtubeCoverUrl(url))
        .size(1080)
        .crossfade(false)
        .build()

suspend fun streamItems(
    repo: Repository,
    rows: List<io.exempale.provider.Remote>,
    library: List<Song>? = null,
    allowLocal: Boolean = true,
): List<MediaItem> = coroutineScope {
    val gate = kotlinx.coroutines.sync.Semaphore(4)
    val loader = coil.Coil.imageLoader(repo.context)
    rows.take(6).forEach { row ->
        row.cover?.let { loader.enqueue(artworkRequest(repo.context, it)) }
    }
    rows
        .map { row ->
            async {
                gate.acquire()
                try {
                    val resolved = if (library == null) streamItem(repo, row)
                        else repo.resolveRecording(row, library, allowLocal)
                    resolved?.also { item ->
                        item.mediaMetadata.artworkUri?.toString()?.let {
                            coil.Coil.imageLoader(repo.context)
                                .enqueue(artworkRequest(repo.context, it))
                        }
                    }
                } finally {
                    gate.release()
                }
            }
        }
        .awaitAll()
        .filterNotNull()
}

internal const val YANDEX_WAVE = -3

object Audio {
    var engine: Playback? = null
    val error = MutableStateFlow("")
    val webPlayback = MutableSharedFlow<String>(extraBufferCapacity = 1)
    @Volatile var saving = false
    val meter = MutableStateFlow(0f)
}

@AndroidEntryPoint
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class Playback : MediaLibraryService(), Player.Listener {
    @Inject lateinit var repo: Repository
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaLibrarySession
    private lateinit var audioCache: SimpleCache
    private lateinit var cacheFactory: CacheDataSource.Factory
    private var preloadJob: Job? = null
    private val scope =
        CoroutineScope(
            SupervisorJob() +
                Dispatchers.Main.immediate +
                CoroutineExceptionHandler { _, error ->
                    android.util.Log.e("XMP.Playback", "Playback task failed", error)
                    Audio.error.value = "Не удалось выполнить действие"
                }
        )
    private val prefs by lazy { getSharedPreferences("queue", 0) }
    private var sleep: Job? = null
    private var eq: Equalizer? = null
    private var id: String? = null
    private var event: PlaybackHistory? = null
    private var runningSince: Long? = null
    private var previousId: String? = null
    var playbackSource = "Медиатека"
    private val writes =
        kotlinx.coroutines.channels.Channel<suspend () -> Unit>(
            kotlinx.coroutines.channels.Channel.UNLIMITED
        )
    private val writer = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var songs = emptyList<Song>()
    private val libraryReady = CompletableDeferred<Unit>()
    private var failures = 0
    private var cachedQueue = ""

    fun queued(key: String) =
        (0 until player.mediaItemCount).any { player.getMediaItemAt(it).mediaId == key }

    var wave = false
    var mix = 0
    var activeProfile: Profile? = null
    var suggestions = emptySet<String>()
    private var refreshing: Job? = null
    private var lastRequest = 0L
    private var warm: Deferred<List<MediaItem>>? = null
    private var warmProfile: Profile? = null
    private var warmAt = 0L
    private var startJob: Job? = null
    private var waveTicket = 0
    private var anchors = emptyList<Song>()
    private var seedOffset = 0

    private suspend fun recommendationsFrom(
        seeds: List<Song>,
        source: String,
    ): List<io.exempale.provider.Remote> = coroutineScope {
        val api = repo.provider(source)
        val selected = List(minOf(3, seeds.size)) { seeds[(seedOffset + it) % seeds.size] }
        seedOffset = (seedOffset + selected.size) % seeds.size
        selected
            .map { song ->
                async {
                    try {
                        val t = song.track
                        val remote =
                            t.remote?.takeIf { t.source == source }
                                ?: api.search(t.artist + " " + t.title)
                                    .songs
                                    .firstOrNull { matches(t, it.title, it.artist, it.ms) }
                                    ?.id
                        if (remote == null) emptyList() else api.similar(remote)
                    } catch (e: Exception) {
                        ensureActive()
                        emptyList()
                    }
                }
            }
            .awaitAll()
            .flatten()
            .distinctBy { it.id }
    }

    private var waveArtist: io.exempale.provider.Performer? = null
    private var artistCatalog = emptyList<io.exempale.provider.Remote>()
    private var artistPage = 0
    private var artistCatalogEnded = false
    private var verifiedArtistLocalIds = emptySet<String>()

    private suspend fun artistBatch(
        artist: io.exempale.provider.Performer,
        profile: Profile,
        limit: Int,
        excluded: Set<String>,
        played: Set<String>,
    ): List<MediaItem> {
        val api = repo.provider(artist.source)
        val artistId = requireNotNull(artist.id)
        val ticket = waveTicket
        val pool = songs
        val local =
            pool.filter { it.path != null }.associateBy { it.track.source to it.track.remote }
        suspend fun available(): List<io.exempale.provider.Remote> {
            val catalog = artistCatalog
            return withContext(Dispatchers.Default) {
                discovery(catalog, pool, profile, played).filter {
                    trackKey(it.source, it.id) !in excluded &&
                        local[it.source to it.id]?.track?.id !in excluded
                }
            }
        }

        var chosen = available()
        // Read more of the selected artist's catalogue when the queue needs tracks.
        // Never use recommendations or a similar-artist station as a fallback.
        repeat(4) {
            if (chosen.size < limit && !artistCatalogEnded) {
                val rows =
                    try {
                            api.artistTracks(artistId, artistPage)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (artistPage != 0) throw e
                            emptyList()
                        }
                        .let { page ->
                            if (artistPage == 0 && page.isEmpty()) api.artist(artistId).tracks
                            else page
                        }
                currentCoroutineContext().ensureActive()
                if (ticket != waveTicket) return emptyList()
                val filtered = rows.filter { belongsToArtist(it, artist) }
                val merged = (artistCatalog + filtered).distinctBy { it.id }
                if (rows.isEmpty() || (artistPage > 0 && merged.size == artistCatalog.size))
                    artistCatalogEnded = true
                artistCatalog = merged
                artistPage++
                chosen = available()
            }
        }
        chosen = chosen.take(limit)
        val streams = streamItems(repo, chosen.filter { local[it.source to it.id] == null })
        currentCoroutineContext().ensureActive()
        if (ticket != waveTicket) return emptyList()
        val localItems = chosen.mapNotNull { local[it.source to it.id]?.item() }
        verifiedArtistLocalIds = verifiedArtistLocalIds + localItems.map { it.mediaId }
        return waveQueue(localItems, streams, profile, knownWaveIds(pool, chosen, played))
            .take(limit)
    }

    private var radio: PersonalRadio? = null
    private val radioBatches = linkedMapOf<String, String?>()
    private var radioStarted = false
    private var reportingTrack: String? = null
    private val feedback = Channel<Pair<PersonalRadio, RadioEvent>>(64)

    private suspend fun yandexBatch(limit: Int, excluded: Set<String>): List<MediaItem> {
        val provider = repo.provider("ya") as Yandex
        currentCoroutineContext().ensureActive()
        val active =
            radio?.takeIf { it.provider === provider }
                ?: PersonalRadio(provider).also {
                    radio = it
                    radioBatches.clear()
                    radioStarted = false
                    reportingTrack = null
                }
        val blocked = excluded.mapNotNull { parseTrackKey(it)?.second }.toSet()
        // Consume small ordered batches to let real listens affect the next request.
        repeat(3) {
            val page = active.next(minOf(3, limit), blocked)
            if (page.isEmpty()) return@repeat
            val items = streamItems(repo, page.map { it.track })
            currentCoroutineContext().ensureActive()
            if (radio !== active) return emptyList()
            if (items.isNotEmpty()) {
                for (entry in page) radioBatches[entry.track.id] = entry.batch
                while (radioBatches.size > 80) radioBatches.remove(radioBatches.keys.first())
                return items
            }
        }
        return emptyList()
    }

    private fun reportStart(mediaId: String) {
        val active = radio ?: return
        val id = parseTrackKey(mediaId)?.takeIf { it.first == "ya" }?.second ?: return
        if (!wave || mix != YANDEX_WAVE || id !in radioBatches) return
        val batch = radioBatches[id]
        if (!radioStarted) {
            feedback.trySend(active to RadioEvent("radioStarted", batch))
            radioStarted = true
        }
        feedback.trySend(active to RadioEvent("trackStarted", batch, id))
        reportingTrack = id
    }

    private fun reportEnd(heardMs: Long, end: Boolean, skipped: Boolean) {
        val active = radio ?: return
        val id = reportingTrack ?: return
        reportingTrack = null
        if (end || skipped)
            feedback.trySend(
                active to
                    RadioEvent(if (end) "trackFinished" else "skip", radioBatches[id], id, heardMs)
            )
    }

    private suspend fun batch(
        selected: Profile,
        kind: Int,
        limit: Int,
        excluded: Set<String>,
        continuation: Song? = null,
    ): List<MediaItem> {
        libraryReady.await()
        if (kind == YANDEX_WAVE) {
            return try {
                yandexBatch(limit, excluded)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Audio.error.value = "Я. Волна · " + io.exempale.provider.failure(e)
                emptyList()
            }
        }
        val pool = songs
        val seed = continuation ?:
            if (anchors.isEmpty()) pool.find { it.track.id == id }
            else anchors[seedOffset % anchors.size]
        if (anchors.isNotEmpty() && selected.mode == "OFFLINE")
            seedOffset = (seedOffset + 1) % anchors.size
        val played = repo.dao.playedRemoteIds().toSet() + listOfNotNull(id) + excluded
        if (kind == -1) {
            val artist = waveArtist ?: return emptyList()
            return try {
                artistBatch(artist, selected, limit, excluded, played)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                emptyList()
            }
        }
        val history = repo.dao.recentListening()
        val seeds = anchors
        val rows =
            if (selected.mode == "OFFLINE") emptyList()
            else
                try {
                    if (seeds.isEmpty()) {
                        val offset = seedOffset
                        val api = repo.provider(selected.source)
                        withContext(Dispatchers.Default) {
                                recommendationRows(
                                    api,
                                    pool,
                                    seed?.takeIf { it.track.source == selected.source && it.track.remote != null },
                                    kind,
                                    selected,
                                    offset,
                                )
                            }
                            .also { seedOffset += 2 }
                    } else recommendationsFrom(seeds, selected.source)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
        val lastArtist =
            if (excluded.isNotEmpty() && player.mediaItemCount > 0) {
                player.getMediaItemAt(player.mediaItemCount - 1).mediaMetadata.artist?.toString()
            } else player.mediaMetadata.artist?.toString()
        val queuedRecordings = RecordingSet()
        if (excluded.isNotEmpty()) {
            for (i in 0 until player.mediaItemCount) {
                val item = player.getMediaItemAt(i)
                if (item.mediaId in excluded) queuedRecordings.add(item.recording())
            }
        }
        val (candidates, local, known) =
            withContext(Dispatchers.Default) {
                val shown = discovery(rows, pool, selected, played, mix = kind,
                    history = history, rankedFeed = true)
                val files = pool.filter { it.path != null }
                val filesByTitle = files.groupBy { it.track.title.lowercase() }
                val localKeys =
                    files.mapNotNull { trackKey(it.track.source, it.track.remote) }.toSet()
                val eligible =
                    shown.filter { r ->
                        val key = trackKey(r.source, r.id)
                        key !in excluded &&
                            key !in localKeys &&
                            filesByTitle[r.title.lowercase()].orEmpty().none {
                                matches(it.track, r.title, r.artist, r.ms)
                            } &&
                            seeds.none {
                                (it.track.source == r.source && it.track.remote == r.id) ||
                                    matches(it.track, r.title, r.artist, r.ms)
                            }
                    }
                val knownIds = knownWaveIds(pool, shown, played)
                // Reserve slots for both categories before resolving costly stream URLs.
                val remote =
                    mixByFreshness(
                            eligible.filter { queuedRecordings.add(Recording(it.title, it.artist, it.ms)) },
                            selected,
                            { trackKey(it.source, it.id) !in knownIds },
                            { it.artist },
                            lastArtist,
                        )
                        .take(limit)
                val local =
                    rank(
                            pool,
                            selected,
                            seed,
                            if (seeds.isEmpty()) kind else 1,
                            matchCandidates(pool, shown),
                            history = history,
                        )
                        .filter { song ->
                            val t = song.track
                            val key = trackKey(t.source, t.remote)
                            t.id !in excluded &&
                                key !in excluded &&
                                (selected.values[7] > 0 || key !in played) &&
                                seeds.none { it.track.id == t.id } &&
                                (seeds.isEmpty() ||
                                    selected.mode == "OFFLINE" ||
                                    shown.isEmpty() ||
                                    shown.any {
                                        (it.source == t.source && it.id == t.remote) ||
                                            matches(t, it.title, it.artist, it.ms)
                                    })
                        }
                        .filter { queuedRecordings.add(it.track.recording()) }
                        .take(limit)
                Triple(remote, local, knownIds)
            }
        val streams = streamItems(repo, candidates, pool, selected.downloaded && !selected.onlyNew)
        return waveQueue(local.map { it.item() }, streams, selected, known, lastArtist).take(limit)
    }

    fun warmWave(profile: Profile) {
        if (Audio.saving || smartJob?.isActive == true) return
        if (
            wave ||
                startJob?.isActive == true ||
                (profile.mode != "OFFLINE" &&
                    !getSharedPreferences("private", 0).let {
                        if (profile.source == "ya") it.contains("auth")
                        else it.getBoolean("svc-${profile.source}", false)
                    })
        )
            return
        if (
            warmProfile == profile &&
                warm != null &&
                (warm?.isActive == true || System.currentTimeMillis() - warmAt < 120000)
        )
            return
        warm?.cancel()
        warmProfile = profile
        warmAt = System.currentTimeMillis()
        warm = scope.async { batch(profile, 0, 3, emptySet()).also { preloadAudio(it) } }
    }

    private fun preloadAudio(items: List<MediaItem>) {
        if (Audio.saving) return
        preloadJob?.cancel()
        preloadJob =
            scope.launch(Dispatchers.IO) {
                items
                    .asSequence()
                    .mapNotNull { it.localConfiguration?.uri }
                    .filter { it.scheme == "https" }
                    .take(2)
                    .forEach { uri ->
                        ensureActive()
                        val spec = DataSpec.Builder().setUri(uri).setLength(768L * 1024).build()
                        try {
                            CacheWriter(cacheFactory.createDataSource(), spec, null, null).cache()
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            android.util.Log.w(
                                "XMP.Playback",
                                "Audio prefetch failed: " + e.javaClass.simpleName,
                            )
                        }
                    }
            }
    }

    private fun acceptsQueued(item: MediaItem, profile: Profile, history: Set<String>): Boolean {
        val key = item.mediaId
        val remote = parseTrackKey(key)
        if (remote == null && (profile.onlyNew || !profile.downloaded)) return false
        val meta = item.mediaMetadata
        val duration = meta.extras?.getLong(DURATION_KEY) ?: 0L
        var heard = key in history
        var fresh = !heard
        for (song in songs) {
            val t = song.track
            if (
                t.id != key &&
                    (remote == null || t.source != remote.first || t.remote != remote.second) &&
                    !matches(t, meta.title.toString(), meta.artist.toString(), duration)
            )
                continue
            if (t.banned || (!profile.downloaded && song.path != null)) return false
            if (song.countPlayed > 0 || trackKey(t.source, t.remote) in history) heard = true
            if (!isNew(song)) fresh = false
        }
        return (!heard || profile.values[7] > 0) && freshnessAllows(fresh && !heard, profile)
    }

    fun startWave(
        profile: Profile,
        kind: Int,
        artist: io.exempale.provider.Performer? = null,
        seeds: List<Song> = emptyList(),
    ) {
        val prepared =
            warm?.takeIf {
                kind == 0 && warmProfile == profile && System.currentTimeMillis() - warmAt < 120000
            }
        if (prepared == null) warm?.cancel()
        warm = null
        configureWave(profile, kind)
        anchors = seeds
        seedOffset = if (prepared == null) 0 else 2
        waveArtist = artist
        val previous = player.currentMediaItem?.mediaId
        if (profile.onlyNew || profile.values[7] == 0) player.repeatMode = Player.REPEAT_MODE_OFF
        val direct = kind == YANDEX_WAVE
        Audio.error.value = ""
        val artistOnly = kind == -1
        val strict =
            direct || artistOnly || profile.onlyNew || !profile.downloaded || profile.values[7] == 0
        if (strict) player.pause()
        if (blendDeck != null) stopBlend()
        if (direct) {
            player.shuffleModeEnabled = false
            player.repeatMode = Player.REPEAT_MODE_OFF
        }
        val ticket = waveTicket
        // Media3 may call onMediaItemTransition synchronously when clearing the queue.
        // Publish the job first so it cannot start a second radio session in that callback.
        startJob =
            scope.launch(start = CoroutineStart.LAZY) {
                val current = previous
                val history =
                    if (direct) emptySet()
                    else repo.dao.playedRemoteIds().toSet() + listOfNotNull(current)
                if (strict) player.clearMediaItems()
                val cached =
                    prepared?.await().orEmpty().filter {
                        it.mediaId != current && acceptsQueued(it, profile, history)
                    }
                val initial =
                    cached.ifEmpty {
                        batch(
                                profile,
                                kind,
                                3,
                                if (direct || artistOnly) emptySet() else setOfNotNull(current),
                            )
                            .filter { direct || acceptsQueued(it, profile, history) }
                    }
                if (ticket != waveTicket) return@launch
                if (initial.isEmpty()) {
                    if (artistOnly)
                        Audio.error.value = "Нет доступных треков выбранного исполнителя"
                    else if (!direct) Audio.error.value = "Нет треков, подходящих настройкам волны"
                    else if (Audio.error.value.isBlank())
                        Audio.error.value = "Яндекс Музыка не вернула доступных треков"
                    configureWave(null, 0)
                    return@launch
                }
                player.setMediaItems(initial)
                player.prepare()
                player.play()
                if (initial.size < 2 || artistOnly) refreshCandidates(force = true)
            }
        startJob?.invokeOnCompletion { scope.launch { updateWidgets() } }
        startJob?.start()
    }

    fun resumeStation(): Boolean {
        if (wave && mix == YANDEX_WAVE) {
            startWave(Profile(mode = "ONLINE"), YANDEX_WAVE)
            return true
        }
        val artist = waveArtist ?: return false
        val profile = activeProfile ?: return false
        if (!wave || mix != -1) return false
        startWave(profile, -1, artist)
        return true
    }

    fun refreshCandidates(force: Boolean = false) {
        val selected = activeProfile ?: return
        val remaining = player.mediaItemCount - player.currentMediaItemIndex - 1
        if (mix == YANDEX_WAVE && remaining > 1) return
        if (
            !wave ||
                refreshing?.isActive == true ||
                (!force &&
                    (remaining > 3 ||
                        System.currentTimeMillis() - lastRequest <
                            (if (mix == YANDEX_WAVE) 2500 else 12000)))
        )
            return
        lastRequest = System.currentTimeMillis()
        val ticket = waveTicket
        refreshing =
            scope.launch {
                val excluded =
                    (0 until player.mediaItemCount)
                        .map { player.getMediaItemAt(it).mediaId }
                        .toSet()
                val next = batch(selected, mix, if (mix == -1) 10 else 5, excluded)
                if (ticket != waveTicket || next.isEmpty()) return@launch
                val history =
                    if (mix == YANDEX_WAVE) emptySet() else repo.dao.playedRemoteIds().toSet()
                if (ticket != waveTicket) return@launch
                val ended = player.playbackState == Player.STATE_ENDED
                val existing =
                    (0 until player.mediaItemCount)
                        .map { player.getMediaItemAt(it).mediaId }
                        .toSet()
                val additions =
                    next.filter {
                        it.mediaId !in existing &&
                            (mix == YANDEX_WAVE || acceptsQueued(it, selected, history))
                    }
                if (additions.isEmpty()) return@launch
                val oldIndex = player.mediaItemCount
                player.addMediaItems(additions)
                if (oldIndex <= player.currentMediaItemIndex + 1) preloadAudio(additions)
                if (ended) {
                    player.seekToDefaultPosition(oldIndex)
                    player.prepare()
                    player.play()
                }
                val trim = (player.currentMediaItemIndex - 15).coerceAtLeast(0)
                if (trim > 0) player.removeMediaItems(0, trim)
            }
    }

    private var smartEnabled = false
    private var smartProfile = Profile()
    private var smartJob: Job? = null
    private var smartAttempt: MediaItem? = null
    var loadingPlaylist = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) extendQueue()
        }

    private fun canExtend() = shouldContinue(
        smartEnabled, wave, loadingPlaylist, player.shuffleModeEnabled,
        player.repeatMode, player.currentMediaItem?.mediaId, player.hasNextMediaItem(),
    ) && player.playWhenReady && player.playerError == null

    private fun extendQueue() {
        val current = player.currentMediaItem ?: return
        if (!canExtend() || smartAttempt == current || smartJob?.isActive == true) return
        val ticket = waveTicket
        val profile = smartProfile
        smartJob = scope.launch {
            // Let the controller finish sending the rest of the user's playlist.
            delay(400)
            if (!canExtend() || player.currentMediaItem != current) return@launch
            val excluded = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }.toSet()
            val seed = songs.find { it.track.id == current.mediaId } ?: current.asSeed()
            val next = batch(profile, 1, 4, excluded, seed)
            if (ticket != waveTicket || !canExtend() || current != player.currentMediaItem ||
                smartProfile != profile) return@launch
            smartAttempt = current
            if (next.isEmpty()) return@launch
            val ended = player.playbackState == Player.STATE_ENDED
            val index = player.mediaItemCount
            player.addMediaItems(next.map { it.automatic() })
            // Retain a short history of generated tracks, never trim the user's entries.
            val obsolete = (0 until player.currentMediaItemIndex)
                .filter { player.getMediaItemAt(it).isAutomatic() }.dropLast(20)
            for (i in obsolete.asReversed()) player.removeMediaItem(i)
            if (ended) {
                player.seekToDefaultPosition(index - obsolete.size)
                player.prepare()
            }
        }
    }

    private fun resetSmartQueue() {
        smartJob?.cancel()
        smartAttempt = null
        if (wave) return
        for (i in player.mediaItemCount - 1 downTo player.currentMediaItemIndex + 1)
            if (player.getMediaItemAt(i).isAutomatic()) player.removeMediaItem(i)
    }

    fun configureWave(profile: Profile?, kind: Int) {
        loadingPlaylist = false
        smartJob?.cancel()
        smartAttempt = null
        seedOffset = 0
        waveTicket++
        startJob?.cancel()
        refreshing?.cancel()
        lastRequest = 0L
        activeProfile = profile
        mix = kind
        radio = null
        radioBatches.clear()
        radioStarted = false
        reportingTrack = null
        anchors = emptyList()
        waveArtist = null
        artistCatalog = emptyList()
        artistPage = 0
        artistCatalogEnded = false
        verifiedArtistLocalIds = emptySet()
        wave = profile != null
        suggestions = emptySet()
    }

    override fun onPlaybackStateChanged(state: Int) {
        if (state == Player.STATE_ENDED) {
            lyrics.finish()
            checkpoint(finish = true, end = true)
        }
        if (!wave && state == Player.STATE_READY) extendQueue()
        if (state == Player.STATE_ENDED && wave && startJob?.isActive != true)
            refreshCandidates(force = true)
    }

    private var rmsTarget: Int? = null

    private fun baseVolume(key: String? = id): Float {
        val target = rmsTarget ?: return 1f
        val remote = parseTrackKey(key.orEmpty())?.second
        val db =
            songs
                .find {
                    it.track.id == key ||
                        (remote != null &&
                            it.track.remote == remote &&
                            it.track.source == parseTrackKey(key.orEmpty())?.first)
                }
                ?.db ?: return 1f
        return Math.pow(10.0, (target - db.toDouble()) / 20).toFloat().coerceIn(.1f, 1f)
    }

    private fun gain() {
        // During a crossfade both decks apply the target on the next fade tick.
        if (blendDeck?.isPlaying != true) player.volume = baseVolume()
    }

    private var blendDeck: ExoPlayer? = null
    private var blendSeconds = 0

    private fun stopBlend() {
        blendDeck?.release()
        blendDeck = null
        gain()
    }

    private fun setupTransitions() {
        scope.launch {
            combine(settings.data, PowerSaver.battery) { prefs, battery -> prefs to battery }
                .collect { (it, battery) ->
                    val target = if (it[rmsEnabledKey] == true) rmsLevel(it) else null
                    if (rmsTarget != target) {
                        rmsTarget = target
                        gain()
                    }
                    Audio.saving = PowerSaver.active(it, battery)
                    if (Audio.saving) {
                        Audio.meter.value = 0f
                        warm?.cancel()
                        warm = null
                        preloadJob?.cancel()
                        if (blendDeck != null) stopBlend()
                    }
                    blendSeconds =
                        if (Audio.saving) 0
                        else
                            it[androidx.datastore.preferences.core.intPreferencesKey("fadeSeconds")]
                                ?.coerceIn(0, 12) ?: 0
                }
        }
        scope.launch {
            while (isActive) {
                val duration = player.duration
                val left = duration - player.currentPosition
                val fade = minOf(blendSeconds * 1000L, duration / 3)
                val next = player.nextMediaItemIndex
                if (
                    fade < 300 ||
                        !player.isPlaying ||
                        next !in 0 until player.mediaItemCount ||
                        player.repeatMode == Player.REPEAT_MODE_ONE ||
                        player.shuffleModeEnabled ||
                        left > fade + 4000
                ) {
                    if (blendDeck != null) stopBlend()
                    delay(if (blendSeconds == 0) 2500 else 160)
                    continue
                }
                val upcoming = player.getMediaItemAt(next)
                val second =
                    blendDeck
                        ?: buildDeck(false).also { deck ->
                            blendDeck = deck
                            deck.volume = 0f
                            deck.setMediaItems(
                                (0 until player.mediaItemCount).map { player.getMediaItemAt(it) },
                                next,
                                0,
                            )
                            deck.prepare()
                        }
                if (
                    second.currentMediaItem != upcoming ||
                        second.mediaItemCount != player.mediaItemCount ||
                        second.currentMediaItemIndex != next ||
                        second.playerError != null
                ) {
                    stopBlend()
                    delay(150)
                    continue
                }
                val nextDuration =
                    second.duration.takeIf { it > 0 }
                        ?: upcoming.mediaMetadata.extras?.getLong(DURATION_KEY)
                        ?: 0L
                val overlap = if (nextDuration > 0) minOf(fade, nextDuration / 3) else fade
                if (
                    overlap >= 300 && left <= overlap && second.playbackState == Player.STATE_READY
                ) {
                    second.play()
                    val portion = (second.currentPosition.toDouble() / overlap).coerceIn(0.0, 1.0)
                    val angle = portion * Math.PI / 2
                    player.volume = (baseVolume() * kotlin.math.cos(angle)).toFloat()
                    second.volume = baseVolume(upcoming.mediaId) * kotlin.math.sin(angle).toFloat()
                    if (left < 100 && second.isPlaying && second.currentPosition > 0) {
                        val old = player
                        old.removeListener(this@Playback)
                        old.setAudioAttributes(AudioAttributes.DEFAULT, false)
                        old.pause()
                        mainAudio?.lyrics = null
                        mainAudio = nextAudio
                        mainAudio?.lyrics = lyrics
                        player = second
                        blendDeck = null
                        player.repeatMode = old.repeatMode
                        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
                        player.addListener(this@Playback)
                        session.setPlayer(player)
                        try {
                            eq?.release()
                        } catch (e: RuntimeException) {
                            android.util.Log.w("XMP.Playback", "Equalizer release failed", e)
                        }
                        eq = null
                        if (selectedPreset >= 0 && presets().isNotEmpty()) preset(selectedPreset)
                        onMediaItemTransition(upcoming, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
                        val overlapMs = second.currentPosition
                        event =
                            event?.let { row ->
                                row.copy(
                                    started = row.started?.minus(overlapMs),
                                    heard = row.heard + overlapMs,
                                )
                            }
                        old.release()
                        updateWidgets(force = true)
                    }
                }
                delay(if (left <= fade) 20 else 100)
            }
        }
    }

    private fun carCallback() =
        object : MediaLibrarySession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ): MediaSession.ConnectionResult {
                // Недоверенным контроллерам (системная шторка, медиа-капсула) нужны полные
                // команды плеера: по умолчанию им отдаётся только read-only набор без
                // play/pause, и пауза из капсулы не срабатывает. Браузинг библиотеки
                // остаётся доступным только контроллеру уведомления и доверенным.
                val library =
                    session.isMediaNotificationController(controller) || controller.isTrusted
                val builder =
                    MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                if (!library)
                    return builder
                        .setAvailablePlayerCommands(
                            MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                        )
                        .build()
                return builder
                    .setAvailableSessionCommands(
                        MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                            .buildUpon()
                            .add(likeCommand)
                            .build()
                    )
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: android.os.Bundle,
            ): com.google.common.util.concurrent.ListenableFuture<SessionResult> {
                if (customCommand != likeCommand)
                    return super.onCustomCommand(session, controller, customCommand, args)
                widgetLike()
                return com.google.common.util.concurrent.Futures.immediateFuture(
                    SessionResult(SessionResult.RESULT_SUCCESS)
                )
            }

            private fun folder(id: String, title: String) =
                MediaItem.Builder()
                    .setMediaId(id)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(title)
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                            .build()
                    )
                    .build()

            private val root = folder("xmp-root", "XMP.")
            private val categories =
                listOf(
                    folder("xmp-local", "Медиатека"),
                    folder("xmp-liked", "Любимые"),
                    folder("xmp-lists", "Плейлисты"),
                )

            private fun audio(song: Song): MediaItem {
                val item = song.item()
                return item
                    .buildUpon()
                    .setMediaMetadata(
                        item.mediaMetadata
                            .buildUpon()
                            .setIsBrowsable(false)
                            .setIsPlayable(true)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                            .build()
                    )
                    .build()
            }

            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?,
            ) =
                com.google.common.util.concurrent.Futures.immediateFuture(
                    LibraryResult.ofItem(root, params)
                )

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?,
            ): com.google.common.util.concurrent.ListenableFuture<
                LibraryResult<com.google.common.collect.ImmutableList<MediaItem>>
            > {
                val future =
                    com.google.common.util.concurrent.SettableFuture.create<
                        LibraryResult<com.google.common.collect.ImmutableList<MediaItem>>
                    >()
                scope.launch {
                    try {
                        libraryReady.await()
                        val local = songs.filter { it.path != null }
                        val children =
                            when (parentId) {
                                "xmp-root" -> categories
                                "xmp-local" -> local.map(::audio)
                                "xmp-liked" -> local.filter { it.track.liked }.map(::audio)
                                "xmp-lists" ->
                                    repo.dao.playlists().first().map {
                                        folder("playlist:" + it.name, it.name)
                                    }
                                else -> {
                                    val lookup = local.associateBy { it.track.id }
                                    repo.dao
                                        .ordered(parentId.removePrefix("playlist:"))
                                        .mapNotNull { lookup[it.id]?.let(::audio) }
                                }
                            }
                        val start =
                            (page.toLong() * pageSize).coerceIn(0L, children.size.toLong()).toInt()
                        future.set(
                            LibraryResult.ofItemList(children.drop(start).take(pageSize), params)
                        )
                    } catch (e: Exception) {
                        future.setException(e)
                    }
                }
                return future
            }

            override fun onGetItem(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String,
            ): com.google.common.util.concurrent.ListenableFuture<LibraryResult<MediaItem>> {
                val item =
                    (categories + root).find { it.mediaId == mediaId }
                        ?: songs
                            .firstOrNull { it.path != null && it.track.id == mediaId }
                            ?.let(::audio)
                return com.google.common.util.concurrent.Futures.immediateFuture(
                    if (item == null) LibraryResult.ofError<MediaItem>(SessionError.ERROR_BAD_VALUE)
                    else LibraryResult.ofItem(item, null)
                )
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: List<MediaItem>,
            ): com.google.common.util.concurrent.ListenableFuture<List<MediaItem>> {
                if (
                    controller.uid == android.os.Process.myUid() ||
                        controller.packageName == packageName
                )
                    return com.google.common.util.concurrent.Futures.immediateFuture(mediaItems)
                val catalogue = songs.filter { it.path != null }.associateBy { it.track.id }
                val items = mediaItems.mapNotNull { catalogue[it.mediaId]?.let(::audio) }
                if (items.isNotEmpty()) {
                    configureWave(null, 0)
                    playbackSource = "Android Auto"
                }
                return com.google.common.util.concurrent.Futures.immediateFuture(items)
            }
        }

    private var seekJob: Job? = null

    fun seekStream(id: String?, target: Long) {
        val item = player.currentMediaItem ?: return
        if (item.mediaId != id) return
        seekJob?.cancel()
        if (player.isCurrentMediaItemSeekable || target == 0L) {
            player.seekTo(target)
            return
        }
        val parsed = parseTrackKey(item.mediaId)
        if (parsed == null) {
            Audio.error.value = "Для этого источника перемотка недоступна"
            return
        }
        val (source, remote) = parsed
        seekJob =
            scope.launch {
                try {
                    val url = repo.streamUrl(remote, source) ?: error("No stream")
                    ensureActive()
                    if (player.currentMediaItem != item) return@launch
                    if (!player.isCurrentMediaItemSeekable) {
                        val index = player.currentMediaItemIndex
                        val mime =
                            when (source) {
                                "yt" -> null // YouTube can return either MP4 or WebM.
                                "sp" -> MimeTypes.AUDIO_OGG
                                else -> MimeTypes.AUDIO_MPEG
                            }
                        val seekable = item.buildUpon().setUri(url).setMimeType(mime).build()
                        player.replaceMediaItem(index, seekable)
                        player.prepare()
                    }
                    player.seekTo(target)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Audio.error.value = "Не удалось перемотать поток"
                }
            }
    }

    fun presets() =
        runCatching {
                val effect =
                    eq
                        ?: Equalizer(0, player.audioSessionId.also { require(it > 0) }).also {
                            eq = it
                        }
                List(effect.numberOfPresets.toInt()) { effect.getPresetName(it.toShort()) }
            }
            .getOrDefault(emptyList())

    fun preset(index: Int) =
        runCatching {
                requireNotNull(eq).apply {
                    if (index >= 0) usePreset(index.toShort())
                    enabled = index >= 0
                    selectedPreset = index
                }
            }
            .isSuccess

    var sleepUntil = 0L
        private set

    var selectedPreset = -1
        private set

    fun timer(minutes: Int) {
        sleepUntil =
            if (minutes > 0) android.os.SystemClock.elapsedRealtime() + minutes * 60000L else 0L
        sleep?.cancel()
        if (minutes > 0)
            sleep =
                scope.launch {
                    delay(minutes * 60000L)
                    player.pause()
                }
    }

    internal val lyrics = LyricsSession(this, scope)
    private var mainAudio: Reactive? = null
    private var nextAudio: Reactive? = null

    private fun startLyrics() {
        val item = player.currentMediaItem ?: return
        if (item.mediaId.isLiveRadio()) return
        val current = currentTrack() ?: item.asSeed()?.track ?: item.recording().let {
            if (it.title.isBlank() || item.mediaId.startsWith("stream-") &&
                !item.mediaId.startsWith("stream-medved-track-")) return
            Track(item.mediaId, it.title, it.artist, ms = it.ms)
        }
        lyrics.start(current.copy(id = item.mediaId))
    }

    private fun buildDeck(focus: Boolean) =
        ExoPlayer.Builder(this, Reactive(this).also {
            if (focus) {
                mainAudio = it
                it.lyrics = lyrics
            } else nextAudio = it
        })
            .setMediaSourceFactory(
                RadioSource(
                    DefaultMediaSourceFactory(
                        cacheFactory,
                        androidx.media3.extractor
                            .DefaultExtractorsFactory()
                            .setConstantBitrateSeekingEnabled(true)
                            .setConstantBitrateSeekingAlwaysEnabled(true)
                            .setMp3ExtractorFlags(
                                androidx.media3.extractor.mp3.Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING
                            ),
                    )
                )
            )
            .setAudioAttributes(AudioAttributes.DEFAULT, focus)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
            .apply { setPreloadConfiguration(ExoPlayer.PreloadConfiguration(20_000_000L)) }

    override fun onCreate() {
        super.onCreate()
        // Preserve event order without blocking Media3 or local history writes.
        scope.launch {
            for ((owner, event) in feedback) {
                try {
                    if (
                        radio === owner && repo.provider("ya") === owner.provider && radio === owner
                    )
                        owner.report(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("XMP.Radio", "Feedback failed: " + e.javaClass.simpleName)
                }
            }
        }
        writer.launch {
            for (row in writes) {
                try {
                    row()
                } catch (e: Exception) {
                    android.util.Log.e("XMP", "History write failed", e)
                }
            }
        }
        audioCache =
            SimpleCache(
                File(cacheDir, "wave-audio"),
                LeastRecentlyUsedCacheEvictor(64L * 1024 * 1024),
                StandaloneDatabaseProvider(this),
            )
        cacheFactory =
            CacheDataSource.Factory()
                .setCache(audioCache)
                .setUpstreamDataSourceFactory(DefaultDataSource.Factory(this))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        player = buildDeck(true)
        session = MediaLibrarySession.Builder(this, player, carCallback()).build()
        setupTransitions()
        Audio.engine = this
        player.addListener(this)
        scope.launch {
            settings.data.map { prefs ->
                (prefs[autoLyricsKey] != false) to (prefs[voiceLyricsKey] != false)
            }.distinctUntilChanged().collect { (enabled, recognition) ->
                if (lyrics.enabled != enabled || lyrics.recognition != recognition) {
                    lyrics.stop()
                    lyrics.enabled = enabled
                    lyrics.recognition = recognition
                    if (player.isPlaying) startLyrics()
                }
            }
        }
        scope.launch {
            var first = true
            repo.playable.collect { list ->
                if (warm != null && songs !== list) {
                    warm?.cancel()
                    warm = null
                }
                songs = list
                refreshCustomArt()
                if (rmsTarget != null) gain()
                val active = activeProfile
                if (
                    wave &&
                        mix != YANDEX_WAVE &&
                        active != null &&
                        (active.onlyNew || !active.downloaded || active.values[7] == 0)
                ) {
                    for (i in player.mediaItemCount - 1 downTo player.currentMediaItemIndex + 1) {
                        if (!acceptsQueued(player.getMediaItemAt(i), active, emptySet()))
                            player.removeMediaItem(i)
                    }
                }
                updateWidgets()
                if (first && player.mediaItemCount == 0) {
                    wave = prefs.getBoolean("wave", false)
                    mix = prefs.getInt("mix", 0)
                    waveArtist =
                        prefs.getString("waveArtistId", null)?.let {
                            io.exempale.provider.Performer(
                                it,
                                prefs.getString("waveArtistName", null).orEmpty(),
                            )
                        }
                    if (wave)
                        activeProfile =
                            prefs.getString("profile", null)?.let {
                                kotlinx.serialization.json.Json.decodeFromString<Profile>(it)
                            }
                    verifiedArtistLocalIds =
                        if (wave && mix == -1 && waveArtist != null)
                            prefs
                                .getStringSet("verifiedArtistLocalIds", emptySet())
                                .orEmpty()
                                .toSet()
                        else emptySet()
                    val lookup =
                        songs
                            .filter { song ->
                                val profile = activeProfile
                                song.path != null &&
                                    (!wave ||
                                        mix != -1 ||
                                        song.track.id in verifiedArtistLocalIds) &&
                                    (!wave ||
                                        profile == null ||
                                        (profile.downloaded &&
                                            !profile.onlyNew &&
                                            !song.track.banned &&
                                            (profile.values[7] > 0 || song.countPlayed == 0)))
                            }
                            .associateBy { it.track.id }
                    val items =
                        prefs.getString("ids", "").orEmpty().split(",").mapNotNull {
                            lookup[it]?.item()
                        }
                    if (items.isNotEmpty()) {
                        player.setMediaItems(
                            items,
                            items
                                .indexOfFirst { it.mediaId == prefs.getString("id", "") }
                                .coerceAtLeast(0),
                            prefs.getLong("pos", 0).let { pos ->
                                if (
                                    pos + 700 >= (lookup[prefs.getString("id", "")]?.track?.ms ?: 0)
                                )
                                    0L
                                else pos
                            },
                        )
                        player.prepare()
                    }
                }
                first = false
                libraryReady.complete(Unit)
            }
        }
        scope.launch {
            repo.context.settings.data
                .map { prefs ->
                    val enabled = prefs[androidx.datastore.preferences.core.booleanPreferencesKey("smartQueue")] != false
                    val profile = prefs[androidx.datastore.preferences.core.stringPreferencesKey("wave")]?.let {
                        runCatching {
                                kotlinx.serialization.json.Json.decodeFromString<Profile>(it)
                            }
                            .getOrNull()
                    } ?: Profile()
                    enabled to profile
                }
                .distinctUntilChanged()
                .collect { (enabled, profile) ->
                    smartEnabled = enabled
                    smartProfile = profile
                    resetSmartQueue()
                    extendQueue()
                    warmWave(profile)
                }
        }
        scope.launch {
            var ticks = 0
            var idleTicks = 0
            val power = getSystemService(android.os.PowerManager::class.java)
            while (isActive) {
                val saving = Audio.saving
                delay(if (saving) 2000 else 500)
                if (!saving && !wave && ++idleTicks % 30 == 0) warmWave(warmProfile ?: Profile())
                if (
                    wave && player.playbackState == Player.STATE_ENDED && startJob?.isActive != true
                )
                    refreshCandidates()
                if (player.isPlaying) {
                    val interval = if (saving) 5 else 10
                    if (ticks % interval == 0) checkpoint()
                    failures = 0
                    val live = player.currentMediaItem?.mediaId.isLiveRadio()
                    val widgetTick = if (saving) !live && ticks % 5 == 0 else live || ticks % 2 == 0
                    if (widgetTick && power.isInteractive) updateWidgets()
                    if (++ticks % interval == 0) {
                        save()
                        if (wave) refreshCandidates()
                    }
                }
            }
        }
    }

    private fun currentTrack(): Track? {
        val key = player.currentMediaItem?.mediaId ?: return null
        val parsed = parseTrackKey(key)
        return songs
            .find {
                it.track.id == key ||
                    (parsed != null &&
                        it.track.source == parsed.first &&
                        it.track.remote == parsed.second)
            }
            ?.track
    }

    private val likeCommand = SessionCommand("io.exempale.xmp.LIKE", android.os.Bundle.EMPTY)
    private var lastHeart: Boolean? = null

    private fun notificationLiked(radio: Boolean) =
        currentTrack()?.liked == true ||
            (radio &&
                radioSong?.let { song ->
                    songs.any { it.track.liked && song.matches(it.track.title, it.track.artist) }
                } == true)

    private fun updateHeart() {
        val key = player.currentMediaItem?.mediaId
        val radio = key.isLiveRadio()
        val track = currentTrack()
        val liked =
            if (
                key == null ||
                    (if (radio) radioSong == null else track == null && parseTrackKey(key) == null)
            )
                null
            else notificationLiked(radio)
        if (lastHeart == liked) return
        lastHeart = liked
        session.setMediaButtonPreferences(
            if (liked == null) emptyList()
            else
                listOf(
                    CommandButton.Builder(
                            if (liked) CommandButton.ICON_HEART_FILLED
                            else CommandButton.ICON_HEART_UNFILLED
                        )
                        .setDisplayName(if (liked) "Убрать из избранного" else "В избранное")
                        .setSessionCommand(likeCommand)
                        .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
                        .build()
                )
        )
    }

    fun widgetLike() {
        val key = player.currentMediaItem?.mediaId ?: return
        val track = currentTrack()
        val meta = player.mediaMetadata
        val duration = player.displayDuration()
        scope.launch {
            runCatching {
                    if (track != null && !key.startsWith("device-")) repo.like(track)
                    else if (parseTrackKey(key) != null) {
                        val (source, remote) = parseTrackKey(key)!!
                        val added =
                            repo.db.withTransaction {
                                val item =
                                    io.exempale.provider.Remote(
                                        remote,
                                        meta.title.toString(),
                                        meta.artist?.toString().orEmpty(),
                                        meta.albumTitle?.toString().orEmpty(),
                                        meta.artworkUri?.toString(),
                                        duration,
                                        null,
                                        null,
                                        null,
                                        emptyList(),
                                        source,
                                    )
                                repo.dao.queue(PendingSyncAction(syncKey(source, remote), true))
                                repo.merge(item, true)
                            }
                        markLike(added)
                        enqueuePriority(repo, added)
                    } else if (key.startsWith("device-")) {
                        val source = songs.find { it.track.id == key }?.path ?: return@launch
                        repo.import(listOf(source.toUri()), false, "♥") {}
                    } else if (key.isLiveRadio()) {
                        val song = radioSong ?: return@launch
                        val matches =
                            repo.dao.songs().first().filter {
                                song.matches(it.track.title, it.track.artist)
                            }
                        val existing =
                            matches.firstOrNull { it.track.liked }
                                ?: matches.firstOrNull {
                                    it.track.remote != null || it.path != null
                                }
                        if (existing != null) {
                            repo.like(existing.track)
                            schedule(this@Playback)
                            return@launch
                        }
                        val exact =
                            repo.provider().search(song.query, 0).songs.firstOrNull {
                                song.matches(it.title, it.artist)
                            }
                        if (exact != null) {
                            val added =
                                repo.db.withTransaction {
                                    repo.dao.queue(PendingSyncAction(exact.id, true))
                                    repo.merge(exact, true)
                                }
                            markLike(added)
                            enqueuePriority(repo, added)
                            schedule(this@Playback)
                        } else Audio.error.value = "Трек не найден в Яндекс Музыке"
                    } else return@launch
                    schedule(this@Playback)
                }
                .onFailure { Audio.error.value = "Не удалось изменить лайк" }
        }
    }

    private var widgetStart: Job? = null

    fun performWidgetCommand(command: String) {
        if (!::player.isInitialized) return
        when (command) {
            "xmp.play" -> {
                if (widgetStart?.isActive == true || startJob?.isActive == true) {
                    widgetStart?.cancel()
                    configureWave(null, 0)
                    player.pause()
                } else if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) {
                    player.pause()
                } else {
                    widgetStart =
                        scope.launch {
                            libraryReady.await()
                            if (player.mediaItemCount == 0) {
                                val json =
                                    repo.context.settings.data
                                        .first()[
                                            androidx.datastore.preferences.core
                                                .stringPreferencesKey("wave")]
                                val selected =
                                    json?.let {
                                        runCatching {
                                                kotlinx.serialization.json.Json.decodeFromString<
                                                    Profile
                                                >(
                                                    it
                                                )
                                            }
                                            .getOrNull()
                                    } ?: Profile()
                                if (!resumeStation()) startWave(selected, 0)
                            } else {
                                if (player.playbackState == Player.STATE_ENDED)
                                    player.seekToDefaultPosition(0)
                                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                                player.play()
                            }
                        }
                    widgetStart?.invokeOnCompletion { scope.launch { updateWidgets() } }
                }
            }
            "xmp.prev" -> if (player.mediaItemCount > 0) player.seekToPrevious()
            "xmp.next" ->
                if (player.hasNextMediaItem()) player.seekToNext()
                else if (wave) refreshCandidates(force = true)
            "xmp.heart" -> widgetLike()
            "xmp.shuffle" -> player.shuffleModeEnabled = !player.shuffleModeEnabled
            "xmp.repeat" ->
                player.repeatMode =
                    if (player.repeatMode == Player.REPEAT_MODE_OFF) Player.REPEAT_MODE_ONE
                    else Player.REPEAT_MODE_OFF
        }
        updateWidgets(seek = command == "xmp.prev" || command == "xmp.next")
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (!wave && events.containsAny(Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) {
            resetSmartQueue()
            extendQueue()
        }
        if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) refreshCustomArt()
        watchRadio(player.currentMediaItem?.mediaId.isLiveRadio() && player.isPlaying)
        if (
            blendDeck != null &&
                events.containsAny(
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                )
        )
            stopBlend()
        if (
            events.containsAny(
                Player.EVENT_MEDIA_METADATA_CHANGED,
                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_REPEAT_MODE_CHANGED,
                Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,
                Player.EVENT_POSITION_DISCONTINUITY,
            )
        ) {
            updateWidgets(seek = events.contains(Player.EVENT_POSITION_DISCONTINUITY))
        }
    }

    private var widgetJob: Job? = null
    private var widgetCover: android.graphics.Bitmap? = null
    private var widgetUri: String? = null

    // Прямой эфир: текущая песня и её обложка для виджета и лайка из виджета.
    private var polledStation: Broadcast? = null
    private var radioPoll: Job? = null
    private var radioArtUri: String? = null
    private var radioSong: AirSong? = null

    /** Пока играет эфир, опрашивает «сейчас в эфире» и подтягивает обложку трека. */
    private fun watchRadio(active: Boolean) {
        val station = player.currentMediaItem?.mediaId.broadcast()?.takeIf { active }
        if (station == null || polledStation != station) {
            polledStation = station
            radioPoll?.cancel()
            radioPoll = null
            radioSong = null
            if (radioArtUri != null) {
                radioArtUri = null
                widgetUri = null
                widgetCover = null
                updateWidgets(force = true)
            }
        }
        if (station == null || radioPoll?.isActive == true) return
        radioPoll =
            scope.launch {
                while (isActive && player.currentMediaItem?.mediaId == station.mediaId) {
                    val song =
                        try {
                            medved(station.nowPath).airSong()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    ensureActive()
                    if (player.currentMediaItem?.mediaId != station.mediaId) break
                    if (song != null && (song.title != radioSong?.title || song.artist != radioSong?.artist)) {
                        lyrics.stop()
                        lyrics.start(Track(station.mediaId, song.title, song.artist))
                    }
                    radioSong = song
                    if (song?.art != radioArtUri) {
                        radioArtUri = song?.art
                        updateWidgets()
                    }
                    delay(20000)
                }
            }
    }

    private fun refreshCustomArt() {
        val item = player.currentMediaItem ?: return
        val track = currentTrack() ?: return
        val art =
            track.art?.let(::File)?.takeIf {
                it.name.startsWith("custom-") && it.parentFile == repo.dir
            } ?: return
        val metadata =
            item.mediaMetadata
                .buildUpon()
                .setArtworkUri(Uri.fromFile(art))
                .setTitle(track.title)
                .setArtist(track.artist)
                .setAlbumTitle(track.album)
                .build()
        if (metadata != item.mediaMetadata)
            player.replaceMediaItem(
                player.currentMediaItemIndex,
                item.buildUpon().setMediaMetadata(metadata).build(),
            )
    }

    fun updateWidgets(force: Boolean = false, seek: Boolean = false) {
        if (!::player.isInitialized || Audio.engine !== this) return
        updateHeart()
        val manager = android.appwidget.AppWidgetManager.getInstance(this)
        if (
            listOf(MusicWidget::class.java, CompactWidget::class.java).all {
                manager.getAppWidgetIds(android.content.ComponentName(this, it)).isEmpty()
            }
        )
            return
        val radio = player.currentMediaItem?.mediaId.isLiveRadio()
        val art = if (radio) null else player.mediaMetadata.artworkUri?.toString()
        if (art != widgetUri) {
            widgetUri = art
            widgetCover = null
            widgetJob?.cancel()
            if (art != null)
                widgetJob =
                    scope.launch {
                        val result =
                            coil.Coil.imageLoader(this@Playback)
                                .execute(
                                    coil.request.ImageRequest.Builder(this@Playback)
                                        .data(art)
                                        .size(160)
                                        .transformations(
                                            coil.transform.RoundedCornersTransformation(30f)
                                        )
                                        .allowHardware(false)
                                        .build()
                                )
                        if (widgetUri == art) {
                            widgetCover =
                                (result.drawable as? android.graphics.drawable.BitmapDrawable)
                                    ?.bitmap
                            // Сохраняем обложку, чтобы виджет показывал её даже после смерти
                            // процесса.
                            widgetCover?.let { bmp ->
                                try {
                                    java.io.File(filesDir, "widget_cover.png").outputStream().use {
                                        out ->
                                        bmp.scale(256, 256, filter = true)
                                            .compress(
                                                android.graphics.Bitmap.CompressFormat.PNG,
                                                85,
                                                out,
                                            )
                                    }
                                } catch (e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    android.util.Log.w(
                                        "XMP.Playback",
                                        "Widget artwork unavailable: " + e.javaClass.simpleName,
                                    )
                                }
                            }
                            updateWidgets()
                        }
                    }
        }
        renderWidgets(
            this,
            player,
            widgetCover,
            notificationLiked(radio),
            force,
            seek,
            widgetStart?.isActive == true || startJob?.isActive == true,
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        if (
            controllerInfo.uid == android.os.Process.myUid() ||
                controllerInfo.isTrusted ||
                controllerInfo.packageName == "com.google.android.projection.gearhead"
        )
            session
        else null

    private fun savePodcast(id: String?, position: Long) {
        if (id?.startsWith("stream-podcast-") == true)
            getSharedPreferences("podcast_positions", 0).edit {
                putLong(id, position.coerceAtLeast(0L))
            }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (oldPosition.mediaItem?.mediaId != newPosition.mediaItem?.mediaId)
            savePodcast(oldPosition.mediaItem?.mediaId, oldPosition.positionMs)
        else savePodcast(newPosition.mediaItem?.mediaId, newPosition.positionMs)
    }

    private fun save() {
        savePodcast(
            player.currentMediaItem?.mediaId,
            if (player.playbackState == Player.STATE_ENDED) 0L else player.currentPosition,
        )
        if (
            player.currentMediaItem?.mediaId?.let {
                // Ссылки стримов короткоживущие — очередь из них не восстанавливаем.
                it.startsWith("stream-") || it.startsWith("device-") || parseTrackKey(it) != null
            } == true
        )
            return
        val current =
            player.currentMediaItem
                ?: run {
                    prefs.edit { clear() }
                    return
                }
        prefs.edit {
            val ids = if (current.isAutomatic()) listOf(cachedQueue, current.mediaId)
                .filter { it.isNotBlank() }.joinToString(",") else cachedQueue
            putString("ids", ids)
            putBoolean("wave", wave)
            putInt("mix", mix)
            putString("waveArtistId", waveArtist?.id)
            putString("waveArtistName", waveArtist?.name)
            putStringSet("verifiedArtistLocalIds", verifiedArtistLocalIds)
            putString(
                "profile",
                activeProfile?.let {
                    kotlinx.serialization.json.Json.encodeToString(Profile.serializer(), it)
                },
            )
            putString("id", current.mediaId)
            putLong("pos", player.currentPosition)
        }
    }

    private fun begin() {
        startLyrics()
        val item = player.currentMediaItem ?: return
        val t = currentTrack()
        if (event == null) {
            val now = System.currentTimeMillis()
            val remote =
                t?.remote
                    ?: item.mediaId
                        .takeIf { parseTrackKey(it) != null }
                        ?.let { parseTrackKey(it)?.second }
            val profileName =
                when (mix) {
                    -2 -> namedProfile
                    -1 -> waveArtist?.name
                    0 -> "Моя волна"
                    1 -> "Похожие"
                    YANDEX_WAVE -> "Я. Волна"
                    2 -> "Любимые исполнители"
                    3 -> "Открытия"
                    4 -> "Энергия"
                    5 -> "Спокойное"
                    else -> namedProfile
                }
            event =
                PlaybackHistory(
                    key =
                        -java.util.UUID.randomUUID()
                            .mostSignificantBits
                            .and(Long.MAX_VALUE)
                            .coerceAtLeast(1),
                    id = item.mediaId,
                    at = now,
                    started = now,
                    heard = 0,
                    skipped = false,
                    title = item.mediaMetadata.title?.toString(),
                    artist = item.mediaMetadata.artist?.toString(),
                    genre = t?.genre ?: item.mediaMetadata.genre?.toString(),
                    source = if (wave) "Волна" else playbackSource,
                    mode = if (wave) activeProfile?.mode else null,
                    profile = if (wave) profileName else null,
                    online =
                        item.localConfiguration?.uri?.scheme in
                            listOf("https", "http", SPOTIFY_AUDIO_SCHEME),
                    liked = false,
                    remoteId = remote,
                    repeated = previousId == item.mediaId,
                    duration = player.displayDuration(t?.ms ?: 0).takeIf { it > 0 },
                    finished = false,
                )
            reportStart(item.mediaId)
            previousId = item.mediaId
        }
        if (runningSince == null) runningSince = android.os.SystemClock.elapsedRealtime()
    }

    var namedProfile: String? = null

    private fun checkpoint(finish: Boolean = false, end: Boolean = false, skip: Boolean = false) {
        val old = event ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        val delta = runningSince?.let { (now - it).coerceAtLeast(0) } ?: 0L
        val total = old.heard + delta
        val row =
            old.copy(
                at = if (runningSince != null) System.currentTimeMillis() else old.at,
                heard = total,
                finished = finish,
                skipped = skip,
                completed =
                    if (finish) end && (old.duration?.let { total + 1000 >= it } ?: true) else null,
            )
        if (finish) reportEnd(total, end, skip)
        if (total > 0) writes.trySend { repo.dao.log(row) }
        event = if (finish) null else row
        runningSince = if (!finish && player.isPlaying) now else null
    }

    fun markLike(track: Track) {
        val row = event ?: return
        if (
            track.liked &&
                (row.id == track.id || row.remoteId != null && row.remoteId == track.remote)
        ) {
            event = row.copy(liked = true)
            checkpoint()
        }
    }

    suspend fun resetListening() {
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        writes.send {
            try {
                repo.dao.resetHistory()
                done.complete(Unit)
            } catch (e: Exception) {
                done.completeExceptionally(e)
            }
        }
        event = null
        runningSince = null
        previousId = null
        if (player.isPlaying) begin()
        done.await()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        cachedQueue =
            (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
                .filterNot { it.isAutomatic() }
                .joinToString(",") { it.mediaId }
        save()
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (blendDeck != null) stopBlend()
        val auto =
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
        checkpoint(finish = true, end = auto, skip = !auto && player.playerError == null)
        lyrics.stop()
        id = mediaItem?.mediaId
        if (player.playWhenReady) startLyrics()
        val next = player.nextMediaItemIndex
        if (next != C.INDEX_UNSET && next != player.currentMediaItemIndex) {
            val upcoming = player.getMediaItemAt(next)
            preloadAudio(listOf(upcoming))
            upcoming.mediaMetadata.artworkUri
                ?.toString()
                ?.takeIf { it.startsWith("https://") }
                ?.let { coil.Coil.imageLoader(this).enqueue(artworkRequest(this, it)) }
        }
        smartJob?.cancel()
        smartAttempt = null
        if (player.isPlaying) begin()
        if (wave && startJob?.isActive != true) refreshCandidates()
        if (!wave) extendQueue()
        gain()
        save()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (!isPlaying && !wave && !player.playWhenReady) smartJob?.cancel()
        if (isPlaying) {
            begin()
            extendQueue()
        }
        if (!isPlaying) {
            if (blendDeck != null) stopBlend()
            save()
            checkpoint(
                finish = player.playbackState == Player.STATE_ENDED,
                end = player.playbackState == Player.STATE_ENDED,
            )
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        val failed = player.currentMediaItem
        if (failed != null && failed.mediaId.startsWith("stream-medved-track-") &&
            error.errorCode in setOf(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE)) {
            val metadata = failed.mediaMetadata
            val song = AirSong(metadata.title.toString(), metadata.artist.toString(), null, null)
            val index = player.currentMediaItemIndex
            val ticket = waveTicket
            scope.launch {
                yield()
                val replacement = repo.historyRecording(song, songs)
                if (ticket != waveTicket || player.currentMediaItem != failed ||
                    player.currentMediaItemIndex != index || player.playerError !== error) return@launch
                if (replacement == null) {
                    Audio.error.value = HISTORY_UNAVAILABLE
                    return@launch
                }
                Audio.error.value = ""
                player.replaceMediaItem(index, replacement)
                player.prepare()
            }
            return
        }
        val urls = failed?.localConfiguration?.uri?.let { youtubeAlternates.remove(it.toString()) }
        if (failed != null && !urls.isNullOrEmpty() && player.currentPosition < 1000L) {
            if (urls.size > 1) youtubeAlternates.put(urls.first(), urls.drop(1))
            val index = player.currentMediaItemIndex
            val replacement = failed.buildUpon().setUri(urls.first()).build()
            scope.launch {
                yield()
                if (player.currentMediaItem != failed || player.currentMediaItemIndex != index)
                    return@launch
                player.replaceMediaItem(index, replacement)
                player.prepare()
            }
            return
        }
        if (failed != null && failed.canRecover() && !failed.mediaId.startsWith("stream-") &&
            !(wave && mix == YANDEX_WAVE) &&
            error.errorCode in PlaybackException.ERROR_CODE_IO_UNSPECIFIED until
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED) {
            val index = player.currentMediaItemIndex
            val position = player.currentPosition.coerceAtLeast(0)
            val ticket = waveTicket
            val original = currentTrack()?.takeIf { it.remote != null }?.asRemote()
                ?: failed.asSeed()?.track?.asRemote()
            val profile = activeProfile
            scope.launch {
                yield()
                val replacement = repo.alternative(
                    failed.recording(), original, songs, failed.localConfiguration?.uri?.toString(),
                    allowLocal = profile == null || (profile.downloaded && !profile.onlyNew),
                    allowNetwork = profile?.mode != "OFFLINE",
                    refresh = failed.replacementId() == null,
                )
                if (ticket != waveTicket || player.currentMediaItem != failed ||
                    player.currentMediaItemIndex != index || player.playerError !== error) return@launch
                if (replacement == null) {
                    reportFailure(failed, error)
                    return@launch
                }
                Audio.error.value = ""
                player.replaceMediaItem(index, replacement.transportFor(failed))
                player.seekTo(index, position)
                player.prepare()
            }
            return
        }
        reportFailure(failed, error)
    }

    private fun reportFailure(failed: MediaItem?, error: PlaybackException) {
        val remote = failed?.mediaId?.let(::parseTrackKey)
        if (
            !wave &&
                remote?.first == "yt" &&
                player.currentPosition < 1000L &&
                failed.localConfiguration?.uri?.scheme == "https" &&
                !player.hasNextMediaItem() &&
                Audio.webPlayback.subscriptionCount.value > 0 &&
                Audio.webPlayback.tryEmit(remote.second)
        )
            return
        Audio.error.value =
            if (player.currentMediaItem?.localConfiguration?.uri?.scheme == SPOTIFY_AUDIO_SCHEME)
                "Spotify · " + (error.cause?.message ?: "Не удалось открыть поток Premium")
            else
                when (error.errorCode) {
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
                        "Файл не найден. Повторите импорт."
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                        "Сервер отклонил ссылку на аудио"
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ->
                        "Проверьте интернет и повторите воспроизведение"
                    else -> "Не удалось воспроизвести · " + error.errorCodeName
                }
        if (++failures < 4 && player.hasNextMediaItem())
            scope.launch {
                yield()
                if (player.currentMediaItem != failed || !player.hasNextMediaItem()) return@launch
                player.seekToNextMediaItem()
                player.prepare()
            }
    }

    override fun onDestroy() {
        lyrics.stop()
        stopBlend()
        save()
        checkpoint(finish = true)
        writes.close()
        try {
            player.pause()
            updateWidgets(force = true)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            android.util.Log.w(
                "XMP.Playback",
                "Final widget update failed: " + e.javaClass.simpleName,
            )
        }
        Audio.engine = null
        scope.cancel()
        eq?.release()
        player.removeListener(this)
        session.release()
        player.release()
        audioCache.release()
        super.onDestroy()
    }
}
