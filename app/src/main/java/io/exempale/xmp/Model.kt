package io.exempale.xmp


import android.content.*
import android.net.*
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

@HiltViewModel
class Model @Inject constructor(val repo: Repository) : ViewModel() {
    val results =
        MutableStateFlow(io.exempale.provider.Results(emptyList(), emptyList(), emptyList()))
    val playlists = MutableStateFlow(emptyList<CollectionRef>())
    val auth = MutableStateFlow("")
    private val sessionConnected = MutableStateFlow(repo.context.getSharedPreferences("private", 0).contains("auth"))
    val authenticated = sessionConnected.asStateFlow()
    private val promptRequired = MutableStateFlow(repo.context.getSharedPreferences("private", 0).getBoolean("loginPromptRequired", false))
    val loginPromptRequired = promptRequired.asStateFlow()

    fun dismissLogin() = task {
        c.settings.edit { it[booleanPreferencesKey("onboardSkip")] = true }
        c.getSharedPreferences("private", 0).edit().remove("loginPromptRequired").apply()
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
                    val uid = try { api.account() } catch (e: Exception) {
                        ensureActive()
                        if (!fromSdk) throw e
                        yandexIdentity(token)
                    }
                    val syncAllowed = try { api.likes(uid); true } catch (e: Exception) {
                        ensureActive()
                        auth.value = "Проверяем воспроизведение…"
                        val candidates = api.wave().take(3)
                        if (candidates.none {
                            try { api.files(it.id,"hq",listOf("mp3")).isNotEmpty() }
                            catch (failure: Exception) {
                                ensureActive()
                                if (it == candidates.last()) throw failure
                                false
                            }
                        })
                            throw LoginFailure("Яндекс не предоставил доступ к воспроизведению.")
                        false
                    }
                    ensureActive()
                    val prefs = c.getSharedPreferences("account", 0)
                    if (prefs.getString("uid", uid) != uid)
                        throw LoginFailure("Локальная библиотека связана с другим аккаунтом.")
                    prefs.edit().putString("uid", uid).putBoolean("playOnly",!syncAllowed).apply()
                    Vault(c).save(token)
                    c.getSharedPreferences("private", 0).edit().remove("loginPromptRequired").apply()
                    promptRequired.value = false
                    sessionConnected.value = true
                    dao.state(SyncState("sync", if(syncAllowed) "Аккаунт подключён" else "Доступно воспроизведение без синхронизации"))
                    auth.value = "Подключено · $uid"
                    if(syncAllowed) schedule(c, true, true)
                }
                Audio.engine?.warmWave(profile.value)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val step = auth.value.removeSuffix("…")
                auth.value =
                    if (fromSdk) "Яндекс ID подтвердил вход. $step · " + failure(e) + " · Подключение по OAuth доступно в профиле."
                    else "$step · " + failure(e)
            }
        }
    }

    fun logout() = task {
        generation++
        authJob?.cancelAndJoin()
        auth.value = ""
        results.value = Results(emptyList(), emptyList(), emptyList())
        playlists.value = emptyList()
        withContext(Dispatchers.IO) {
            Vault(c).clear()
            sessionConnected.value = false
            resetProviders()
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
    val spotifyPremium = MutableStateFlow(privatePrefs().getString("spPremium", null)?.toBooleanStrictOrNull())
    val spotifyOffer = MutableStateFlow(false)
    val transfer =
        MutableStateFlow<TransferState?>(null)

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

    /** payload: SoundCloud — "clientId\ntoken", Spotify — sp_dc, YouTube Music — cookie. */
    fun connectService(service: String, payload: String, transferAfter: Boolean = false) = task {
        withContext(Dispatchers.IO) {
            val api: MusicProvider = when (service) {
                Sources.SOUNDCLOUD -> {
                    val parts = payload.split('\n', limit = 2)
                    if (parts.firstOrNull().isNullOrBlank() || parts.getOrNull(1).isNullOrBlank())
                        throw LoginFailure("Не найден токен SoundCloud")
                    Soundcloud(parts[0], parts[1])
                }
                Sources.SPOTIFY -> Spotify(payload.trim())
                Sources.YOUTUBE -> YouTubeMusic(payload.trim())
                else -> return@withContext
            }
            val uid = api.account()
            val account = c.getSharedPreferences("account", 0)
            val previous = account.getString("uid:$service", null)
            if (previous != null && previous != uid) throw LoginFailure("Медиатека связана с другим аккаунтом")
            if (service == Sources.YOUTUBE) api.entries(uid)
            account.edit().putString("uid:$service", uid).apply()
            Vault(c, service).save(payload.trim())
            privatePrefs().edit().putBoolean("svc-$service", true).apply()
            resetProviders()
            refreshServices()
        }
        notice.value = Sources.title(service) + " · подключено"
        schedule(c, periodic = true, force = true)
        if (service == Sources.SPOTIFY) checkSpotify()
        if (transferAfter) transferSpotify(service)
    }

    fun disconnectService(service: String) = task {
        withContext(Dispatchers.IO) {
            Vault(c, service).clear()
            privatePrefs().edit().putBoolean("svc-$service", false).apply()
            if (service == Sources.SPOTIFY) {
                spotifyPremium.value = null
                spotifyOffer.value = false
            }
            resetProviders()
            refreshServices()
        }
        notice.value = Sources.title(service) + " · отключено"
    }

    fun dismissSpotifyOffer() = task {
        spotifyOffer.value = false
        privatePrefs().edit().putBoolean("spOfferDismissed", true).apply()
    }

    /** Определение Premium: поле product из Web API, при его отсутствии — проба плеера. */
    fun checkSpotify() = task {
        withContext(Dispatchers.IO) {
            val api = repo.provider(Sources.SPOTIFY) as Spotify
            val premium = api.premium()
            spotifyPremium.value = premium
            privatePrefs().edit()
                .putString("spPremium", premium?.toString() ?: "unknown")
                .apply()
            if (premium == false && !privatePrefs().getBoolean("spOfferDismissed", false))
                spotifyOffer.value = true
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
                        val t = repo.merge(found, dao.byRemote(found.id, found.source)?.liked ?: false)
                        repo.add(target, t.id)
                    }
                }.getOrThrow()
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
        searchJob?.cancel()
        query = ""
        searchError.value = ""
        searchSource.value = source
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
                if (index == 0) results.value = Results(emptyList(), emptyList(), emptyList())
                query = text
                val r = repo.provider(src).search(text, index)
                currentCoroutineContext().ensureActive()
                if (src != searchSource.value) return@task
                results.value =
                    if (index == 0) r
                    else r.copy(
                        songs = (results.value.songs + r.songs).distinctBy { it.id },
                        albums = (results.value.albums + r.albums).distinctBy { it.id },
                        artists = (results.value.artists + r.artists).distinct()
                    )
                page = index
                query = text
                if (results.value.songs.isEmpty()) notice.value = "Нет результатов по трекам"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                searchError.value = failure(e)
            } finally {
                searching.value = false
            }
        }
    }

    fun collectRemote(r: io.exempale.provider.Remote) = task {
        saveRemote(r, false)
    }

    private suspend fun saveRemote(r: Remote, forceLike: Boolean) {
        val track = repo.db.withTransaction {
            val liked = forceLike || dao.byRemote(r.id, r.source)?.liked != true
            dao.queue(PendingSyncAction(syncKey(r.source, r.id), liked))
            repo.merge(r, liked)
        }
        if (track.liked) { Audio.engine?.markLike(track); enqueuePriority(repo, track) }
        schedule(c)
    }

    val playlistSource = MutableStateFlow(Sources.YANDEX)

    fun userLists(source: String = Sources.YANDEX) = task {
        playlistSource.value = source
        playlists.value = emptyList()
        val api = repo.provider(source)
        val rows = api.playlists(api.account())
        if (playlistSource.value != source) return@task
        playlists.value = rows
        if (playlists.value.isEmpty()) notice.value = "Нет плейлистов"
    }

    fun importList(ref: CollectionRef, source: String = Sources.YANDEX) = task {
        val api = repo.provider(source)
        val count = repo.syncPlaylist(api, api.account(), source, ref)
        repo.scheduleArt()
        notice.value = "В плейлисте · $count"
    }

    val updater = ReleaseUpdater(repo.context,viewModelScope)
    val telegram = TelegramLogin(repo.context)
    val c = repo.context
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
            val credit = if (id == null && remote != null) {
                try { repo.provider(track.source).details(listOf(remote)).firstOrNull()?.performers
                    ?.firstOrNull { it.name.equals(name, true) } }
                catch (e: Exception) { currentCoroutineContext().ensureActive(); null }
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
            p.mediaItemCount == 0 -> if (Audio.engine?.resumeArtistWave() != true) wave(0)
            p.currentMediaItem?.mediaId == LIVE_ID -> radioPlay(null)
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
        val existing = matchesInLibrary.firstOrNull { it.track.liked }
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
            WorkManager.getInstance(c).enqueueUniqueWork(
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
            runCatching {
                WorkManager.getInstance(c).cancelUniqueWork("podcast-${ep.id}").result.get()
            }
            podcastFile(c, ep.id).delete()
            File(File(c.filesDir, "podcasts"), "${ep.id}.part").delete()
            dao.dropTask(ep.id)
            notice.value = "Выпуск удалён из загрузок"
        }
    }

    internal fun radioPlay(episode: Episode?) {
        val local = episode?.let { podcastFile(c, it.id).takeIf { f -> f.exists() } }
        val meta = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(episode?.name ?: "MEDVED RADIO")
            .setArtist(episode?.date ?: "Прямой эфир")
            .setArtworkUri(episode?.art?.let { android.net.Uri.parse(it) })
            .setExtras(durationMetadata(episode?.ms ?: 0L)).build()
        val item = androidx.media3.common.MediaItem.Builder()
            .setMediaId(episode?.id ?: LIVE_ID)
            .setUri(
                local?.let { android.net.Uri.fromFile(it) }
                    ?: android.net.Uri.parse(episode?.url ?: LIVE_URL)
            )
            .setMediaMetadata(meta).build()
        controller.value?.repeatMode = androidx.media3.common.Player.REPEAT_MODE_OFF
        playMedia(listOf(item), source=if (episode==null) "Радио" else "Подкасты", position=episode?.let { c.getSharedPreferences("podcast_positions",0).getLong(it.id,0L).coerceIn(0L,(it.ms-1).coerceAtLeast(0L)) } ?: 0L)
    }

    internal suspend fun radioHistory(song: AirSong) {
        val stationId = song.stationId ?: run {
            notice.value = "У станции нет аудио для этой записи"
            return
        }
        val ticket = ++generation
        val url = medved("tracks/$stationId").stationAudio()
        currentCoroutineContext().ensureActive()
        if (ticket != generation) return
        if (url == null) {
            notice.value = "Демо трека недоступно на MEDVED RADIO"
            return
        }
        val item = androidx.media3.common.MediaItem.Builder()
            .setMediaId("stream-medved-track-$stationId")
            .setUri(url)
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(song.title)
                    .setArtist(song.artist)
                    .setAlbumTitle("MEDVED RADIO · Демо")
                    .setArtworkUri(song.art?.let { Uri.parse(it) })
                    .build()
            ).build()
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

    private fun openSpotify(kind: String, id: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:$kind:$id"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { c.startActivity(intent) }
        catch (_: ActivityNotFoundException) {
            c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com/$kind/$id"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private suspend fun spotifyPlayback(ids: List<String>) {
        if (ids.isEmpty()) { notice.value = "Spotify: нет доступных треков"; return }
        generation++
        playlistJob?.cancel()
        controller.value?.pause()
        Audio.engine?.configureWave(null, 0)
        val api = repo.provider(Sources.SPOTIFY) as Spotify
        try {
            api.startPlayback(ids)
            notice.value = "Воспроизведение через Spotify Connect"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            openSpotify("track", ids.first())
            notice.value = "Spotify · " + failure(e)
        }
    }

    fun spotifyQueue(id: String) = task {
        (repo.provider(Sources.SPOTIFY) as Spotify).addToQueue(id)
        notice.value = "Добавлено в очередь Spotify"
    }

    fun spotifyOffline(id: String) = task {
        val api = repo.provider(Sources.SPOTIFY) as Spotify
        val playlist = api.offlinePlaylist(id)
        openSpotify("playlist", playlist)
        notice.value = "В Spotify включите загрузку плейлиста XMP · Offline"
    }

    fun playRemoteSong(song: Song, source:String="Медиатека") = task {
        val t = song.track
        if (t.source == Sources.SPOTIFY && t.remote != null && SpotifyBridge.audio == null) {
            spotifyPlayback(listOf(t.remote))
            return@task
        }
        val remote = t.remote ?: return@task
        val item =
            streamItem(
                repo,
                Remote(remote, t.title, t.artist, t.album, t.art, t.ms, t.genre, t.year, null, emptyList(), t.source),
            )
        if (item != null) playMedia(listOf(item), source=source) else notice.value = "Не удалось получить аудиопоток"
    }

    fun playMatch(r: Remote) {
        val match =
            songs.value.firstOrNull { it.track.source == r.source && it.track.remote == r.id && it.path != null }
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
                    if (e is LoginFailure || e is ProviderException || e.javaClass.simpleName == "HttpException") failure(e)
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

    fun seededWave(tracks:List<Song>, title:String) {
        if(tracks.isEmpty()) return
        val first = tracks.first().track
        if (first.source == Sources.SPOTIFY && first.remote != null && SpotifyBridge.audio == null) {
            task { spotifyPlayback(repo.provider(Sources.SPOTIFY).similar(first.remote).map { it.id }) }
            return
        }
        val ticket=++generation
        ready {
            if(ticket==generation){
                Audio.engine?.namedProfile=title
                Audio.engine?.startWave(profile.value,-2,seeds=tracks)
            }
        }
    }

    fun artistWave(artist: Performer) {
        if (artist.source == Sources.SPOTIFY && artist.id != null && SpotifyBridge.audio == null) {
            task { spotifyPlayback(repo.provider(Sources.SPOTIFY).artistTracks(requireNotNull(artist.id)).map { it.id }) }
            return
        }
        val current = ++generation
        ready {
            if (current == generation) Audio.engine?.startWave(profile.value.copy(mode = "ONLINE"), -1, artist)
        }
    }

    fun yandexWave() {
        val current = ++generation
        ready {
            if (current == generation) Audio.engine?.startWave(Profile(mode = "ONLINE"), YANDEX_WAVE)
        }
    }

    fun wave(mix: Int, chosen: Profile = profile.value) {
        if (chosen.source == Sources.SPOTIFY && chosen.mode != "OFFLINE" && SpotifyBridge.audio == null) {
            task {
                val api = repo.provider(Sources.SPOTIFY)
                val seed = indexed.value.firstOrNull { it.track.source == Sources.SPOTIFY && it.track.liked }?.track?.remote
                val rows = if (mix == 1 && seed != null) api.similar(seed) else api.wave()
                spotifyPlayback(discovery(rows, indexed.value, chosen).map { it.id })
            }
            return
        }
        val current = ++generation
        ready {
            if (generation == current) { Audio.engine?.namedProfile=profiles.value.entries.firstOrNull { it.value==chosen }?.key; Audio.engine?.startWave(chosen, mix) }
        }
    }

    fun play(items: List<Song>, start: Int = 0, wave: Boolean = false, source:String="Медиатека") =
        playMedia(items.map { it.item() }, start, wave,source)

    private var playlistJob: Job? = null

    fun playPlaylist(rows: List<Song>, start: Int) {
        val firstSong = rows.getOrNull(start) ?: return
        if (firstSong.path == null && firstSong.track.source == Sources.SPOTIFY && SpotifyBridge.audio == null) {
            task { spotifyPlayback(rows.drop(start).filter { it.track.source == Sources.SPOTIFY }.mapNotNull { it.track.remote }) }
            return
        }
        playlistJob?.cancel()
        val ticket = ++generation
        ready { controller ->
            if (ticket != generation) return@ready
            playlistJob = task {
                suspend fun resolve(song: Song) = when {
                    song.path != null -> song.item()
                    song.track.remote != null -> streamItem(repo, song.track.asRemote())
                    else -> null
                }
                val first = resolve(rows[start])
                if (ticket != generation) return@task
                if (first == null) {
                    notice.value = "Трек недоступен"
                    return@task
                }
                Audio.engine?.configureWave(null, 0)
                Audio.engine?.playbackSource = "Медиатека"
                controller.setMediaItem(first)
                controller.prepare()
                controller.play()
                for (chunk in rows.drop(start + 1).chunked(4)) {
                    while (ticket == generation && controller.isConnected &&
                        controller.mediaItemCount - controller.currentMediaItemIndex > 6) delay(1000)
                    if (ticket != generation || !controller.isConnected) return@task
                    val next = coroutineScope { chunk.map { async { resolve(it) } }.awaitAll().filterNotNull() }
                    if (ticket != generation || !controller.isConnected) return@task
                    if (next.isEmpty()) continue
                    val end = controller.mediaItemCount
                    val resume = controller.playbackState == androidx.media3.common.Player.STATE_ENDED &&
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
        source:String="Медиатека",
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
            Audio.engine?.playbackSource=source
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
