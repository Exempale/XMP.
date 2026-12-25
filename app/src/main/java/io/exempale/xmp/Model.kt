package io.exempale.xmp

import android.content.*
import android.net.*
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.datastore.preferences.core.*
import androidx.lifecycle.*
import androidx.media3.session.*
import androidx.room.withTransaction
import androidx.work.*
import dagger.hilt.android.lifecycle.HiltViewModel
import io.exempale.provider.*
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.*
import kotlinx.serialization.json.Json

internal fun Results.mergePage(previous: Results?): Results =
    Results(
        songs = (previous?.songs.orEmpty() + songs).distinctBy { it.source to it.id },
        artists = (previous?.artists.orEmpty() + artists).distinctBy { it.source to (it.id ?: it) },
        albums = (previous?.albums.orEmpty() + albums).distinctBy { it.source to (it.id ?: it) },
    )

@HiltViewModel
class Model @Inject constructor(val repo: Repository) : ViewModel() {
    val results =
        MutableStateFlow(io.exempale.provider.Results(emptyList(), emptyList(), emptyList()))
    val playlists = MutableStateFlow(emptyList<CollectionRef>())
    val auth = MutableStateFlow("")
    private val sessionConnected =
        MutableStateFlow(repo.context.getSharedPreferences("private", 0).contains("auth"))
    val authenticated = sessionConnected.asStateFlow()
    private val promptRequired =
        MutableStateFlow(
            repo.context.getSharedPreferences("private", 0).getBoolean("loginPromptRequired", false)
        )
    val loginPromptRequired = promptRequired.asStateFlow()

    fun dismissLogin() = task {
        c.settings.edit { it[booleanPreferencesKey("onboardSkip")] = true }
        c.getSharedPreferences("private", 0).edit { remove("loginPromptRequired") }
        promptRequired.value = false
    }

    private var authJob: Job? = null

    fun login(input: String, fromSdk: Boolean = false) {
        authJob?.cancel()
        authJob = task {
            auth.value = "Проверяем доступ…"
            try {
                withContext(Dispatchers.IO) {
                    val token = input.trim()
                    val api = Yandex(token)
                    auth.value = "Проверяем аккаунт Музыки…"
                    val uid =
                        try {
                            api.account()
                        } catch (e: Exception) {
                            ensureActive()
                            if (!fromSdk) throw e
                            yandexIdentity(token)
                        }
                    val syncAllowed =
                        try {
                            api.likes(uid)
                            true
                        } catch (e: Exception) {
                            ensureActive()
                            auth.value = "Проверяем воспроизведение…"
                            val candidates = api.wave().take(3)
                            if (
                                candidates.none {
                                    try {
                                        api.files(it.id, "hq", listOf("mp3")).isNotEmpty()
                                    } catch (failure: Exception) {
                                        ensureActive()
                                        if (it == candidates.last()) throw failure
                                        false
                                    }
                                }
                            )
                                throw LoginFailure(
                                    "Яндекс не предоставил доступ к воспроизведению."
                                )
                            false
                        }
                    ensureActive()
                    val prefs = c.getSharedPreferences("account", 0)
                    if (prefs.getString("uid", uid) != uid)
                        throw LoginFailure("Локальная библиотека связана с другим аккаунтом.")
                    prefs.edit { putString("uid", uid).putBoolean("playOnly", !syncAllowed) }
                    Vault(c).save(token)
                    c.getSharedPreferences("private", 0).edit { remove("loginPromptRequired") }
                    promptRequired.value = false
                    sessionConnected.value = true
                    dao.state(
                        SyncState(
                            "sync",
                            if (syncAllowed) "Аккаунт подключён"
                            else "Доступно воспроизведение без синхронизации",
                        )
                    )
                    auth.value = "Подключено · $uid"
                    if (syncAllowed) schedule(c, true, true)
                }
                Audio.engine?.warmWave(profile.value)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val step = auth.value.removeSuffix("…")
                auth.value =
                    if (fromSdk)
                        "Яндекс ID подтвердил вход. $step · " +
                            failure(e) +
                            " · Подключение по OAuth доступно в профиле."
                    else "$step · " + failure(e)
            }
        }
    }

    fun logout() = task {
        generation++
        authJob?.cancelAndJoin()
        auth.value = ""
        if (searchSource.value == Sources.YANDEX) clearSearch()
        if (playlistSource.value == Sources.YANDEX) playlists.value = emptyList()
        withContext(Dispatchers.IO) {
            Vault(c).clear()
            sessionConnected.value = false
            resetProvider(Sources.YANDEX)
            val w = androidx.work.WorkManager.getInstance(c)
            if (connectedSyncSources(c).isEmpty()) {
                w.cancelUniqueWork("likes")
                w.cancelUniqueWork("period")
                dao.state(SyncState("sync", "Нет аккаунтов"))
            } else schedule(c, periodic = true, force = true)
        }
    }

    // ——— Подключение музыкальных сервисов ———

    // repo — свойство конструктора и уже готово; поле c инициализируется ниже по классу,
    // поэтому здесь нельзя его использовать (NPE при создании ViewModel).
    private fun privatePrefs() = repo.context.getSharedPreferences("private", 0)

    val services = MutableStateFlow(emptySet<String>())
    val spotifyPremium =
        MutableStateFlow(privatePrefs().getString("spPremium", null)?.toBooleanStrictOrNull())
    val spotifyOffer = MutableStateFlow(false)
    val transfer = MutableStateFlow<TransferState?>(null)

    data class TransferState(val done: Int, val total: Int, val matched: Int, val label: String)

    init {
        refreshServices()
    }

    private fun refreshServices() {
        val p = privatePrefs()
        services.value =
            setOf(Sources.SOUNDCLOUD, Sources.SPOTIFY, Sources.YOUTUBE)
                .filter { p.getBoolean("svc-$it", false) }
                .toSet()
    }

    fun connectService(service: String, payload: String, transferAfter: Boolean = false) = task {
        require(service in setOf(Sources.SOUNDCLOUD, Sources.SPOTIFY, Sources.YOUTUBE))
        notice.value = "Проверяем аккаунт · " + Sources.title(service)
        withContext(Dispatchers.IO) {
            val api: MusicProvider =
                when (service) {
                    Sources.SOUNDCLOUD,
                    Sources.SPOTIFY -> browserProvider(c, service, payload.trim())
                    Sources.YOUTUBE -> YouTubeMusic(payload.trim())
                    else -> return@withContext
                }
            val uid = api.account()
            val account = c.getSharedPreferences("account", 0)
            val previous = account.getString("uid:$service", null)
            if (
                previous != null &&
                    previous != uid &&
                    !(api is YouTubeMusic && api.containsSessionKey(previous))
            )
                throw LoginFailure("Медиатека связана с другим аккаунтом")
            if (api is YouTubeMusic) api.verifyConnection()
            ensureActive()
            if (service == Sources.SPOTIFY) SpotifyBridge.audio?.disconnect()
            synchronized(Vault::class.java) { Vault(c, service).save(payload.trim()) }
            account.edit { putString("uid:$service", uid) }
            dao.state(SyncState("sync:$service", "Подключено"))
            privatePrefs().edit { putBoolean("svc-$service", true) }
            resetProvider(service)
            refreshServices()
        }
        notice.value = Sources.title(service) + " · подключено"
        schedule(c, periodic = true, force = true)
        if (service == Sources.SPOTIFY) checkSpotify()
        if (transferAfter) transferSpotify(service)
    }

    fun disconnectService(service: String) = task {
        if (service == Sources.SPOTIFY) {
            premiumJob?.cancel()
            if (controller.value?.currentMediaItem?.mediaId?.startsWith("sp-") == true)
                controller.value?.pause()
        }
        if (searchSource.value == service) clearSearch()
        if (playlistSource.value == service) playlists.value = emptyList()
        withContext(Dispatchers.IO) {
            synchronized(Vault::class.java) { Vault(c, service).clear() }
            privatePrefs().edit { putBoolean("svc-$service", false) }
            if (service == Sources.SPOTIFY) {
                SpotifyBridge.audio?.disconnect()
                privatePrefs().edit { remove("spPremium").remove("spOfferDismissed") }
                spotifyPremium.value = null
                spotifyOffer.value = false
            }
            resetProvider(service)
            refreshServices()
        }
        if (connectedSyncSources(c).isEmpty()) {
            val work = WorkManager.getInstance(c)
            work.cancelUniqueWork("likes")
            work.cancelUniqueWork("period")
            dao.state(SyncState("sync", "Нет аккаунтов"))
        }
        notice.value = Sources.title(service) + " · отключено"
    }

    fun dismissSpotifyOffer() = task {
        spotifyOffer.value = false
        privatePrefs().edit { putBoolean("spOfferDismissed", true) }
    }

    private var premiumJob: Job? = null

    fun checkSpotify() {
        premiumJob?.cancel()
        premiumJob = task {
            if (Sources.SPOTIFY !in services.value) return@task
            val premium =
                withContext(Dispatchers.IO) {
                    (repo.provider(Sources.SPOTIFY) as Spotify).premium()
                }
            if (Sources.SPOTIFY !in services.value) return@task
            spotifyPremium.value = premium
            privatePrefs().edit { putString("spPremium", premium?.toString() ?: "unknown") }
            spotifyOffer.value =
                premium == false && !privatePrefs().getBoolean("spOfferDismissed", false)
        }
    }

    /** Перенос коллекции Spotify в XMP через YouTube Music (сопоставление записей). */
    fun transferSpotifyToYtm() = transferSpotify(Sources.YOUTUBE)

    fun transferSpotify(destination: String) = task {
        if (transfer.value != null) return@task
        require(destination in setOf(Sources.YANDEX, Sources.SOUNDCLOUD, Sources.YOUTUBE))
        transfer.value = TransferState(0, 0, 0, "Подготовка")
        try {
            withContext(Dispatchers.IO) {
                val sp = repo.provider(Sources.SPOTIFY)
                val yt = repo.provider(destination)
                val spUid = sp.account()
                yt.account()

                suspend fun matchOne(origin: Remote): Remote? {
                    val hits = yt.search(TrackMatch.query(origin), 0).songs
                    return TrackMatch.best(origin, hits)
                }

                var done = 0
                var matched = 0
                val likedIds = sp.entries(spUid).keys.toList()
                val likedRows = sp.details(likedIds)
                val refs = sp.playlists(spUid)
                val total = likedRows.size + refs.size
                transfer.value = TransferState(0, total, 0, "Понравившиеся треки")
                for (row in likedRows) {
                    val found = matchOne(row)
                    if (found != null) {
                        matched++
                        repo.db.withTransaction {
                            dao.queue(PendingSyncAction(syncKey(destination, found.id), true))
                            repo.merge(found, true)
                        }
                    }
                    done++
                    transfer.value = TransferState(done, total, matched, "Понравившиеся треки")
                }
                for (ref in refs) {
                    transfer.value = TransferState(done, total, matched, "Плейлист · ${ref.title}")
                    runCatching {
                            val target = "Spotify · ${ref.title} · ${Sources.title(destination)}"
                            dao.playlist(Playlist(target))
                            for (row in sp.playlist(spUid, ref.kind)) {
                                val found = matchOne(row) ?: continue
                                val t =
                                    repo.merge(
                                        found,
                                        dao.byRemote(found.id, found.source)?.liked ?: false,
                                    )
                                repo.add(target, t.id)
                            }
                        }
                        .getOrThrow()
                    done++
                }
                repo.scheduleArt()
                schedule(c)
                notice.value = "Перенос завершён · совпало $matched из ${likedRows.size}"
            }
        } finally {
            schedule(c)
            transfer.value = null
        }
    }

    val selected = MutableStateFlow<Song?>(null)
    val widgetMenu = MutableStateFlow(false)
    val radioTab = MutableStateFlow(false)
    var page = 0
    val searching = MutableStateFlow(false)
    val searchError = MutableStateFlow("")
    private var searchJob: Job? = null
    var query = ""
    val searchSource = MutableStateFlow(Sources.YANDEX)

    fun setSource(source: String) {
        if (searchSource.value == source) return
        clearSearch()
        searchSource.value = source
    }

    fun clearSearch() {
        searchJob?.cancel()
        searchJob = null
        searching.value = false
        query = ""
        searchError.value = ""
        results.value = Results(emptyList(), emptyList(), emptyList())
        page = 0
    }

    fun search(text: String, more: Boolean = false, source: String? = null) {
        searchJob?.cancel()
        searchJob = task {
            searching.value = true
            searchError.value = ""
            try {
                val src = source ?: searchSource.value
                val index = if (more && text == query) page + 1 else 0
                if (index == 0) {
                    page = 0
                    results.value = Results(emptyList(), emptyList(), emptyList())
                }
                query = text
                val r = repo.searchProvider(src).search(text, index)
                currentCoroutineContext().ensureActive()
                if (src != searchSource.value) return@task
                results.value = r.mergePage(if (index == 0) null else results.value)
                page = index
                query = text
                if (results.value.songs.isEmpty()) notice.value = "Нет результатов по трекам"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                searchError.value = failure(e)
            } finally {
                if (currentCoroutineContext().isActive) searching.value = false
            }
        }
    }

    fun collectRemote(r: io.exempale.provider.Remote) = task { saveRemote(r, false) }

    private suspend fun saveRemote(r: Remote, forceLike: Boolean) {
        val track =
            repo.db.withTransaction {
                val liked = forceLike || dao.byRemote(r.id, r.source)?.liked != true
                dao.queue(PendingSyncAction(syncKey(r.source, r.id), liked))
                repo.merge(r, liked)
            }
        if (track.liked) {
            Audio.engine?.markLike(track)
            enqueuePriority(repo, track)
        }
        schedule(c)
    }

    val playlistSource = MutableStateFlow(Sources.YANDEX)

    fun userLists(source: String = Sources.YANDEX) = task {
        playlistSource.value = source
        playlists.value = emptyList()
        val api = repo.provider(source)
        val rows = api.playlists(api.account())
        if (
            playlistSource.value != source ||
                (if (source == Sources.YANDEX) !authenticated.value else source !in services.value)
        )
            return@task
        playlists.value = rows
        if (playlists.value.isEmpty()) notice.value = "Нет плейлистов"
    }

    fun importList(ref: CollectionRef, source: String = Sources.YANDEX) = task {
        val api = repo.provider(source)
        val count = repo.syncPlaylist(api, api.account(), source, ref)
        repo.scheduleArt()
        notice.value = "В плейлисте · $count"
    }

    val updater = ReleaseUpdater(repo.context, viewModelScope)
    val telegram = TelegramLogin(repo.context)
    val c
        get() = repo.context

    val dao = repo.dao

    fun <T> Flow<T>.live(initial: T) = stateIn(viewModelScope, SharingStarted.Eagerly, initial)

    val device = repo.device
    val indexed = repo.playable.live(emptyList())

    fun scanDevice() = task {
        device.value = withContext(Dispatchers.IO) { deviceSongs(c) }
        notice.value = "Музыка на устройстве · ${device.value.size}"
    }

    val songs = dao.songs().live(emptyList())
    val transfers = dao.transfers().live(emptyList())
    val followed = dao.followed().live(emptyList())
    val artistView = MutableStateFlow<Performer?>(null)
    private var artistLookup: Job? = null

    fun showArtist(track: Track, name: String, id: String?) {
        artistLookup?.cancel()
        artistLookup = task {
            val remote = track.remote
            val credit =
                if (id == null && remote != null) {
                    try {
                        repo
                            .searchProvider(track.source)
                            .details(listOf(remote))
                            .firstOrNull()
                            ?.performers
                            ?.firstOrNull { it.name.equals(name, true) }
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        null
                    }
                } else null
            artistView.value = credit ?: Performer(id, name, null, track.source)
        }
    }

    val lists = dao.playlists().live(emptyList())
    val links = dao.links().live(emptyList())
    val profiles =
        dao.profiles()
            .map { rows -> rows.associate { it.name to Json.decodeFromString<Profile>(it.json) } }
            .live(emptyMap())
    val config = c.settings.data.live(emptyPreferences())
    val profile =
        config
            .map {
                it[stringPreferencesKey("wave")]?.let { json ->
                    Json.decodeFromString<Profile>(json)
                } ?: Profile()
            }
            .live(Profile())
    val sync =
        dao.states()
            .map { it.firstOrNull { row -> row.key == "sync" }?.status ?: "Нет аккаунта" }
            .live("…")
    val notice = MutableStateFlow("")
    val busy = MutableStateFlow(false)
    val connected = MutableStateFlow(false)
    val controller = MutableStateFlow<MediaController?>(null)
    private var release: (() -> Unit)? = null
    private var connecting = false
    private var pendingPlay: ((MediaController) -> Unit)? = null

    private fun connect() {
        if (connecting || controller.value?.isConnected == true) return
        connecting = true
        release?.invoke()
        val future =
            MediaController.Builder(c, SessionToken(c, ComponentName(c, Playback::class.java)))
                .setListener(
                    object : MediaController.Listener {
                        override fun onDisconnected(player: MediaController) {
                            if (controller.value === player) controller.value = null
                        }
                    }
                )
                .buildAsync()
        release = { MediaController.releaseFuture(future) }
        future.addListener(
            {
                connecting = false
                runCatching {
                        val p = future.get()
                        controller.value = p
                        Audio.engine?.warmWave(profile.value)
                        val callback = pendingPlay
                        pendingPlay = null
                        callback?.invoke(p)
                    }
                    .onFailure {
                        pendingPlay = null
                        notice.value = "Не удалось подключить плеер. Нажмите ещё раз."
                    }
            },
            androidx.core.content.ContextCompat.getMainExecutor(c),
        )
    }

    fun ready(command: (MediaController) -> Unit) {
        val p = controller.value
        if (p != null && p.isConnected) command(p)
        else {
            pendingPlay = command
            connect()
        }
    }

    fun toggle() = ready { p ->
        when {
            p.isPlaying ||
                p.playWhenReady &&
                    p.playbackState == androidx.media3.common.Player.STATE_BUFFERING -> p.pause()
            p.mediaItemCount == 0 -> if (Audio.engine?.resumeStation() != true) wave(0)
            p.currentMediaItem?.mediaId.isLiveRadio() -> radioPlay(null, requireNotNull(p.currentMediaItem?.mediaId.broadcast()))
            else -> {
                if (p.playbackState == androidx.media3.common.Player.STATE_ENDED)
                    p.seekToDefaultPosition(0)
                if (p.playbackState == androidx.media3.common.Player.STATE_IDLE) p.prepare()
                p.play()
            }
        }
    }

    internal fun radioLiked(song: AirSong, library: List<Song>) =
        library.any { it.track.liked && song.matches(it.track.title, it.track.artist) }

    internal fun radioLike(song: AirSong, choose: (List<Remote>) -> Unit = {}) = task {
        val matchesInLibrary = songs.value.filter { song.matches(it.track.title, it.track.artist) }
        val existing =
            matchesInLibrary.firstOrNull { it.track.liked }
                ?: matchesInLibrary.firstOrNull { it.track.remote != null || it.path != null }
        if (existing != null) {
            repo.like(existing.track)
            schedule(c)
        } else {
            val matches = repo.provider().search(song.query, 0).songs
            val exact = matches.firstOrNull { song.matches(it.title, it.artist) }
            if (exact != null) saveRemote(exact, true)
            else if (matches.isEmpty()) notice.value = "Трек не найден в Яндекс Музыке"
            else choose(matches.take(8))
        }
    }

    internal fun radioSave(remote: Remote) = task { saveRemote(remote, true) }

    internal fun podcastLocal(ep: Episode) = podcastFile(c, ep.id).takeIf { it.exists() }

    internal fun podcastDownload(ep: Episode) = task {
        withContext(Dispatchers.IO) {
            val id = ep.id
            if (podcastFile(c, id).exists()) return@withContext
            val current = dao.transfer(id)
            if (current != null && current.state !in setOf("Ошибка", "Готово")) return@withContext
            Vault(c, "podcast-$id").save(ep.url)
            dao.saveTask(DownloadTask(id, "В очереди"))
            WorkManager.getInstance(c)
                .enqueueUniqueWork(
                    "podcast-$id",
                    ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<PodcastFetch>()
                        .setInputData(androidx.work.workDataOf("id" to id))
                        .setConstraints(
                            androidx.work.Constraints.Builder()
                                .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                                .setRequiresStorageNotLow(true)
                                .build()
                        )
                        .build(),
                )
        }
    }

    internal fun podcastRemove(ep: Episode) = task {
        withContext(Dispatchers.IO) {
            WorkManager.getInstance(c).cancelUniqueWork("podcast-${ep.id}").result.get()
            podcastFile(c, ep.id).delete()
            File(File(c.filesDir, "podcasts"), "${ep.id}.part").delete()
            dao.dropTask(ep.id)
            notice.value = "Выпуск удалён из загрузок"
        }
    }

    internal fun radioPlay(episode: Episode?, station: Broadcast = Broadcast.MEDVED) {
        val local = episode?.let { podcastFile(c, it.id).takeIf { f -> f.exists() } }
        val meta =
            androidx.media3.common.MediaMetadata.Builder()
                .setTitle(episode?.name ?: station.title)
                .setArtist(episode?.date ?: "Прямой эфир")
                .setArtworkUri(episode?.art?.let { it.toUri() })
                .setExtras(durationMetadata(episode?.ms ?: 0L))
                .build()
        val item =
            androidx.media3.common.MediaItem.Builder()
                .setMediaId(episode?.id ?: station.mediaId)
                .setUri(
                    local?.let { android.net.Uri.fromFile(it) }
                        ?: (episode?.url ?: station.url).toUri()
                )
                .setMediaMetadata(meta)
                .build()
        controller.value?.repeatMode = androidx.media3.common.Player.REPEAT_MODE_OFF
        playMedia(
            listOf(item),
            source = if (episode == null) "Радио" else "Подкасты",
            position =
                episode?.let {
                    c.getSharedPreferences("podcast_positions", 0)
                        .getLong(it.id, 0L)
                        .coerceIn(0L, (it.ms - 1).coerceAtLeast(0L))
                } ?: 0L,
        )
    }

    internal suspend fun radioHistory(song: AirSong, chooseEpisode: (List<Episode>) -> Unit) {
        val ticket = ++generation
        val stationId = song.stationId
        val url =
            try {
                stationId?.let { medved("tracks/$it").stationAudio() }
            } catch (_: java.io.FileNotFoundException) {
                null
            }
        currentCoroutineContext().ensureActive()
        if (ticket != generation) return
        if (url == null) {
            if (song.isShow) {
                val episodes = song.episodesIn(medved("podcasts").shows())
                if (ticket != generation) return
                val exact = song.episodeOnAirDate(episodes)
                when {
                    exact != null -> radioPlay(exact)
                    episodes.isNotEmpty() -> chooseEpisode(episodes)
                    else -> notice.value = "Станция пока не опубликовала выпуски этой передачи"
                }
                return
            }
            val local =
                (songs.value + device.value).firstOrNull {
                    it.path != null && song.matches(it.track.title, it.track.artist)
                }
            if (local != null) {
                play(listOf(local), source = "Радио")
                return
            }
            for (source in connectedSyncSources(c)) {
                val match =
                    try {
                        repo.provider(source).search(song.query).songs.firstOrNull {
                            song.matches(it.title, it.artist)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                if (ticket != generation) return
                val item = match?.let { streamItem(repo, it) }
                if (ticket != generation) return
                if (item != null) {
                    playMedia(listOf(item), source = "Радио")
                    return
                }
            }
            notice.value = "У станции нет демо, точную запись найти не удалось"
            return
        }
        val item =
            androidx.media3.common.MediaItem.Builder()
                .setMediaId("stream-medved-track-$stationId")
                .setUri(url)
                .setMediaMetadata(
                    androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(song.title)
                        .setArtist(song.artist)
                        .setAlbumTitle("MEDVED RADIO · Демо")
                        .setArtworkUri(song.art?.let { it.toUri() })
                        .build()
                )
                .build()
        playMedia(listOf(item), source = "Радио")
    }

    fun stream(raw: String) {
        val url = runCatching { publicAudio(raw.trim()) }.getOrNull()
        if (url == null) {
            notice.value = "Нужна прямая HTTPS-ссылка на аудиофайл"
            return
        }
        val title =
            url.path.substringAfterLast('/').substringBeforeLast('.').ifBlank { "Аудиопоток" }
        val id = "stream-" + digest(raw.toByteArray())
        generation++
        ready { p ->
            Audio.engine?.configureWave(null, 0)
            val data =
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(url.host)
                    .build()
            p.setMediaItem(
                androidx.media3.common.MediaItem.Builder()
                    .setUri(url.toASCIIString())
                    .setMediaId(id)
                    .setMediaMetadata(data)
                    .build()
            )
            p.prepare()
            p.play()
        }
    }

    val youtubePage = MutableStateFlow<String?>(null)

    fun playRemoteSong(song: Song, source: String = "Медиатека") = task {
        val t = song.track
        val remote = t.remote ?: return@task
        val ticket = ++generation
        val item =
            streamItem(
                repo,
                Remote(
                    remote,
                    t.title,
                    t.artist,
                    t.album,
                    t.art,
                    t.ms,
                    t.genre,
                    t.year,
                    null,
                    emptyList(),
                    t.source,
                ),
            )
        if (ticket != generation) return@task
        if (item != null) playMedia(listOf(item), source = source)
        else if (t.source == Sources.YOUTUBE) youtubePage.value = remote
        else notice.value = "Не удалось получить аудиопоток"
    }

    fun playMatch(r: Remote) {
        val match =
            songs.value.firstOrNull {
                it.track.source == r.source && it.track.remote == r.id && it.path != null
            }
                ?: songs.value.singleOrNull {
                    it.path != null && matches(it.track, r.title, r.artist, r.ms)
                }
        val source =
            match ?: device.value.singleOrNull { matches(it.track, r.title, r.artist, r.ms) }
        if (source != null) play(listOf(source))
        else
            notice.value =
                "Для этого трека нет разрешённого аудиопотока. Доступны метаданные и лайк."
    }

    private val network = c.getSystemService(ConnectivityManager::class.java)
    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, cap: NetworkCapabilities) {
                connected.value = cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }

            override fun onLost(n: Network) {
                connected.value = false
            }
        }

    init {
        val permission =
            if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_AUDIO
            else android.Manifest.permission.READ_EXTERNAL_STORAGE
        if (
            c.checkSelfPermission(permission) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        )
            task { device.value = withContext(Dispatchers.IO) { deviceSongs(c) } }
        analyzeLater(c)
        schedule(c, true)
        if (Sources.SPOTIFY in services.value) checkSpotify()
        viewModelScope.launch {
            connected.drop(1).collect {
                if (it) {
                    schedule(c)
                    Audio.engine?.refreshCandidates()
                    Audio.engine?.warmWave(profile.value)
                } else Audio.engine?.suggestions = emptySet()
            }
        }
        network.registerDefaultNetworkCallback(callback)
        connect()
    }

    override fun onCleared() {
        network.unregisterNetworkCallback(callback)
        pendingPlay = null
        release?.invoke()
    }

    fun task(block: suspend () -> Unit) =
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice.value =
                    if (
                        e is LoginFailure ||
                            e is ProviderException ||
                            e.javaClass.simpleName == "HttpException"
                    )
                        failure(e)
                    else if (e is java.io.IOException) failure(e)
                    else "Ошибка · " + e.javaClass.simpleName
            }
        }

    fun setting(key: String, value: Boolean) = task {
        c.settings.edit { it[booleanPreferencesKey(key)] = value }
    }

    fun setting(key: String, value: Int) = task {
        c.settings.edit { it[intPreferencesKey(key)] = value }
    }

    fun tune(p: Profile, name: String) = task {
        val json = Json.encodeToString(p)
        c.settings.edit { it[stringPreferencesKey("wave")] = json }
        if (name.isNotEmpty()) dao.profile(WaveProfile(name, json))
    }

    fun load(uris: List<Uri>, tree: Boolean, list: String) {
        if (busy.value || uris.isEmpty()) return
        busy.value = true
        task {
            try {
                repo.import(uris, tree, list) { notice.value = it }
            } finally {
                busy.value = false
                analyzeLater(c)
            }
        }
    }

    private var generation = 0

    fun seededWave(tracks: List<Song>, title: String) {
        if (tracks.isEmpty()) return
        val ticket = ++generation
        ready {
            if (ticket == generation) {
                Audio.engine?.namedProfile = title
                val src =
                    tracks.first().track.takeIf { it.remote != null }?.source
                        ?: profile.value.source
                Audio.engine?.startWave(profile.value.copy(source = src), -2, seeds = tracks)
            }
        }
    }

    fun artistWave(artist: Performer) {
        val current = ++generation
        ready {
            if (current == generation)
                Audio.engine?.startWave(profile.value.copy(mode = "ONLINE"), -1, artist)
        }
    }

    fun yandexWave() {
        val current = ++generation
        ready {
            if (current == generation)
                Audio.engine?.startWave(Profile(mode = "ONLINE"), YANDEX_WAVE)
        }
    }

    fun wave(mix: Int, chosen: Profile = profile.value) {
        val current = ++generation
        ready {
            if (generation == current) {
                Audio.engine?.namedProfile =
                    profiles.value.entries.firstOrNull { it.value == chosen }?.key
                Audio.engine?.startWave(chosen, mix)
            }
        }
    }

    fun playLocalSearch(text: String) {
        val ticket = ++generation
        task {
            val matches =
                withContext(Dispatchers.Default) {
                    val query = text.trim().take(256)
                    repo.playable.first().filter {
                        it.path != null && it.track.matchesMediaSearch(query)
                    }
                }
            if (ticket != generation) return@task
            if (matches.isEmpty()) notice.value = "В медиатеке нет подходящих файлов"
            else play(matches, source = "Поиск Android")
        }
    }

    fun play(
        items: List<Song>,
        start: Int = 0,
        wave: Boolean = false,
        source: String = "Медиатека",
    ) = playMedia(items.map { it.item() }, start, wave, source)

    private var playlistJob: Job? = null

    fun playPlaylist(
        rows: List<Song>,
        start: Int,
        source: String = "Медиатека",
        ordered: Boolean = false,
    ) {
        if (start !in rows.indices) return
        playlistJob?.cancel()
        val ticket = ++generation
        ready { controller ->
            if (ticket != generation) return@ready
            playlistJob = task {
                suspend fun resolve(song: Song) =
                    when {
                        song.path != null -> song.item()
                        song.track.remote != null -> streamItem(repo, song.track.asRemote())
                        else -> null
                    }
                val first = resolve(rows[start])
                if (ticket != generation) return@task
                if (first == null) {
                    val track = rows[start].track
                    if (track.source == Sources.YOUTUBE && track.remote != null)
                        youtubePage.value = track.remote
                    else notice.value = "Трек недоступен"
                    return@task
                }
                Audio.engine?.configureWave(null, 0)
                Audio.engine?.playbackSource = source
                if (ordered) {
                    controller.shuffleModeEnabled = false
                    controller.repeatMode = androidx.media3.common.Player.REPEAT_MODE_OFF
                }
                controller.setMediaItem(first)
                controller.prepare()
                controller.play()
                for (chunk in rows.drop(start + 1).chunked(4)) {
                    while (
                        ticket == generation &&
                            controller.isConnected &&
                            controller.mediaItemCount - controller.currentMediaItemIndex > 6
                    ) delay(1000)
                    if (ticket != generation || !controller.isConnected) return@task
                    val next = coroutineScope {
                        chunk
                            .map { song ->
                                async {
                                    try {
                                        resolve(song)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        null // One unavailable track must not stop the rest of the
                                             // queue.
                                    }
                                }
                            }
                            .awaitAll()
                            .filterNotNull()
                    }
                    if (ticket != generation || !controller.isConnected) return@task
                    if (next.isEmpty()) continue
                    val end = controller.mediaItemCount
                    val resume =
                        controller.playbackState == androidx.media3.common.Player.STATE_ENDED &&
                            controller.playWhenReady
                    controller.addMediaItems(next)
                    if (resume) controller.seekToDefaultPosition(end)
                }
            }
        }
    }

    fun playMedia(
        items: List<androidx.media3.common.MediaItem>,
        start: Int = 0,
        wave: Boolean = false,
        source: String = "Медиатека",
        position: Long = 0L,
    ) {
        if (!wave) {
            generation++
            Audio.engine?.configureWave(null, 0)
        }
        if (items.isEmpty()) {
            notice.value = "Нет доступных файлов"
            return
        }
        ready { p ->
            if (!wave) Audio.engine?.configureWave(null, 0)
            Audio.engine?.playbackSource = source
            p.setMediaItems(items, start.coerceIn(items.indices), position)
            p.prepare()
            p.play()
        }
    }

    fun delete(s: Song) = task {
        controller.value?.let { p ->
            for (i in p.mediaItemCount - 1 downTo 0) if (p.getMediaItemAt(i).mediaId == s.track.id)
                p.removeMediaItem(i)
        }
        withContext(Dispatchers.IO) {
            if (s.path?.startsWith("content:") == true) return@withContext
            if (s.path != null) check(File(s.path).delete() || !File(s.path).exists())
            dao.detach(s.track.id)
            dao.clearFeatures(s.track.id)
            if (s.track.remote == null) {
                dao.unlink(s.track.id)
                dao.remove(s.track.id)
            }
        }
    }
}
