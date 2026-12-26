package io.exempale.xmp

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.exempale.provider.*
import io.exempale.provider.Album
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private val genres =
    mapOf(
        "pop" to "Поп",
        "rock" to "Рок",
        "rap" to "Хип-хоп",
        "electronic" to "Электроника",
        "indie" to "Инди",
        "dance" to "Танцевальная",
        "metal" to "Метал",
        "jazz" to "Джаз",
        "classical" to "Классика",
        "rnb" to "R&B",
    )
private val moods =
    mapOf(
        "calm" to "Спокойное",
        "fun" to "Весёлое",
        "sad" to "Грустное",
        "energetic" to "Энергичное",
    )

private suspend fun MusicProvider.categories(isGenre: Boolean): List<Station> {
    val live =
        try {
            stations()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            emptyList()
        }
    val types = if (isGenre) setOf("genre") else setOf("mood", "moodenergyscore", "activity")
    return live
        .filter { it.id.substringBefore(':') in types && it.name.isNotBlank() }
        .distinctBy { it.id }
        .ifEmpty {
            (if (isGenre) genres else moods).map { (tag, label) ->
                Station((if (isGenre) "genre:" else "mood:") + tag, label)
            }
        }
}

private suspend fun MusicProvider.newSongs(): List<Remote> = coroutineScope {
    val gate = Semaphore(4)
    val albums =
        releases()
            .take(20)
            .map { id ->
                async {
                    gate.withPermit {
                        try {
                            album(id).take(4)
                        } catch (e: Exception) {
                            ensureActive()
                            emptyList()
                        }
                    }
                }
            }
            .awaitAll()
    albums.flatten()
}

@Composable
fun DiscoveryScreen(
    vm: Model,
    section: String,
    album: Album?,
    library: List<Song>,
    more: (Song) -> Unit,
    source: String = Sources.YANDEX,
    close: () -> Unit,
) {
    var station by remember { mutableStateOf<Station?>(null) }
    var choices by remember { mutableStateOf<List<Station>>(emptyList()) }
    var rows by remember { mutableStateOf<List<Remote>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var problem by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val connected by vm.authenticated.collectAsStateWithLifecycle()
    val profile by vm.profile.collectAsStateWithLifecycle()
    val menu = section in listOf("Жанры", "Настроения") && station == null
    val localAlbum = album != null && album.id == null
    val title = album?.title ?: station?.name ?: section
    fun back() {
        if (station != null) station = null else close()
    }
    BackHandler { back() }
    val selected = station
    LaunchedEffect(selected, retry, connected, profile, source, album, section) {
        rows = emptyList()
        problem = null
        loading = true
        try {
            // Альбом из поиска принадлежит своему сервису; подборки и чарты живут в Яндексе.
            val albumSource = album?.source?.ifBlank { source } ?: source
            val localAlbum = album != null && album.id == null
            if (localAlbum) {
                val match =
                    library
                        .firstOrNull {
                            it.track.source == albumSource && it.track.album == album.title &&
                                it.track.artist == album.artist &&
                                it.track.remote != null
                        }
                        ?.track
                if (match != null) {
                    val service = vm.repo.searchProvider(match.source)
                    val release =
                        service.details(listOf(requireNotNull(match.remote))).firstOrNull {
                            it.id == match.remote && it.album.equals(album.title, true)
                        }
                    release?.albumId?.let { rows = service.album(it) }
                }
                return@LaunchedEffect
            }
            val serviceConnected =
                albumSource == "ya" && connected || albumSource != "ya"
            if (!serviceConnected) {
                problem =
                    if (albumSource == "ya") "Войдите в Яндекс Музыку в профиле"
                    else "Подключите ${Sources.title(albumSource)} в профиле"
                return@LaunchedEffect
            }
            val api = vm.repo.searchProvider(albumSource)
            if (menu) {
                if (choices.isEmpty()) choices = if (albumSource == "ya") api.categories(section == "Жанры") else api.stations()
                return@LaunchedEffect
            }
            val id = album?.id
            if (id != null) {
                rows = api.album(id)
                return@LaunchedEffect
            }
            val candidates =
                when {
                    selected != null -> api.station(selected.id)
                    section == "Популярное" -> api.chart()
                    else -> api.newSongs()
                }
            val played = vm.dao.playedRemoteIds().toSet()
            val history = vm.dao.recentListening()
            rows =
                withContext(Dispatchers.Default) {
                    diverseArtists(
                        discovery(candidates, library, profile, played, includeFrequent = true, history = history),
                        { it.artist },
                    )
                }
            if (rows.isEmpty() && candidates.isNotEmpty())
                problem = "Нет треков под текущие настройки волны"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = failure(e)
        } finally {
            loading = false
        }
    }
    val songs =
        remember(rows, library, album) {
            if (localAlbum && rows.isEmpty())
                library.filter {
                    it.track.source == album.source && it.track.album == album.title && it.track.artist == album.artist
                }
            else {
                val saved =
                    library.filter { it.track.remote != null }.associateBy { it.track.source to it.track.remote }
                rows.map { saved[it.source to it.id] ?: it.asSong() }
            }
        }
    val list = rememberLazyListState()
    LaunchedEffect(selected) { list.scrollToItem(0) }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Btn(Icons.AutoMirrored.Outlined.ArrowBack, "Назад") { back() }
            Text(
                if (album != null) "Альбом" else section,
                Modifier.weight(1f),
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
            if (!loading && album == null && !menu)
                Btn(Icons.Outlined.Refresh, "Обновить") { retry++ }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Red)
        LazyColumn(
            Modifier.weight(1f),
            state = list,
            contentPadding = PaddingValues(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (menu) {
                items(choices.chunked(2)) { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        pair.forEach { choice ->
                            val tint =
                                Color.hsv((choice.id.hashCode().ushr(1) % 360).toFloat(), .6f, .37f)
                            Box(
                                Modifier.weight(1f)
                                    .heightIn(min = 94.dp)
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(Brush.linearGradient(listOf(tint, Panel)))
                                    .clickable { station = choice }
                            ) {
                                LibraryDots(Modifier.matchParentSize())
                                Text(
                                    choice.name,
                                    Modifier.align(Alignment.BottomStart).padding(14.dp),
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            } else {
                item {
                    Row(
                        Modifier.fillMaxWidth().pane(22).padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val cover = album?.cover ?: songs.firstOrNull()?.track?.art
                        if (cover != null)
                            Art(
                                Track("", title, "", art = cover),
                                Modifier.size(80.dp).clip(RoundedCornerShape(14.dp)),
                            )
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(
                                if (selected == null && album == null) "Для тебя" else title,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(album?.artist ?: Sources.title(source), color = Ink, fontSize = 13.sp)
                            if (songs.isNotEmpty())
                                Text("Треков · " + songs.size, color = Red, fontSize = 12.sp)
                        }
                    }
                }
                itemsIndexed(songs) { index, song ->
                    val t = song.track
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                if (song.path != null || t.remote != null)
                                    vm.playPlaylist(songs, index, source = album?.title ?: "Поиск", ordered = true)
                                else more(song)
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (album != null)
                            Text((index + 1).toString(), Modifier.width(32.dp), color = Ink)
                        else Art(t, Modifier.size(50.dp).clip(RoundedCornerShape(12.dp)))
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(
                                t.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                t.artist + if (t.ms > 0) " · " + clock(t.ms) else "",
                                color = Ink,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TrackBadge(t)
                        HeartButton(t.liked) { vm.toggleSong(song) }
                        Btn(Icons.Outlined.MoreVert, "Действия") { more(song) }
                    }
                }
            }
            if (!loading && (problem != null || (!menu && songs.isEmpty())))
                item {
                    Text(
                        problem ?: "Треки недоступны",
                        color = Ink,
                        modifier = Modifier.padding(12.dp),
                    )
                    if (connected && !localAlbum)
                        TextButton({ retry++ }) { Text("Повторить", color = Red) }
                }
        }
    }
}
