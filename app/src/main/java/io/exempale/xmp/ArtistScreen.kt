package io.exempale.xmp

import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import coil.compose.AsyncImage
import io.exempale.provider.Album
import io.exempale.provider.ArtistPage
import io.exempale.provider.Performer
import io.exempale.provider.Remote
import kotlinx.coroutines.CancellationException
import io.exempale.provider.Sources

@Composable
fun ArtistPhoto(artist: Performer, size: Int) {
    Box(
        Modifier.size(size.dp)
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(Color(0xff632332), Panel))),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            artist.name.take(1).uppercase(),
            fontWeight = FontWeight.Bold,
            fontSize = (size * .39f).sp,
        )
        artist.photo?.let {
            AsyncImage(it, artist.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
fun ArtistRow(artist: Performer, open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .padding(vertical = 4.dp)
            .pane(20)
            .clickable(onClick = open)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArtistPhoto(artist, 56)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(
                artist.name,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("Артист", color = Ink, fontSize = 12.sp)
        }
        ServiceBadge(artist.source.takeIf { artist.id != null })
        Icon(Icons.Outlined.ChevronRight, null, tint = Ink)
    }
}

@Composable
fun ArtistScreen(
    vm: Model,
    requested: Performer,
    library: List<Song>,
    more: (Song) -> Unit,
    album: (Album) -> Unit,
    related: (Performer) -> Unit,
    back: () -> Unit,
) {
    var page by remember { mutableStateOf<ArtistPage?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var allTracks by remember(requested) { mutableStateOf(false) }
    BackHandler { if (allTracks) allTracks = false else back() }
    LaunchedEffect(requested, retry) {
        loading = true
        message = ""
        try {
            // Источник берём у самой карточки артиста: из поиска приходит «его» сервис.
            val source = requested.source.ifBlank { "ya" }
            val api = vm.repo.searchProvider(source)
            val id =
                requested.id
                    ?: api.search(requested.name)
                        .artists
                        .firstOrNull { it.name.equals(requested.name, true) }
                        ?.id
            if (id != null) page = api.artist(id)
            else message = "Артист не найден в ${Sources.title(source)}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message = io.exempale.provider.failure(e)
        } finally {
            loading = false
        }
    }
    val artist = page?.artist?.let {
        it.copy(name = it.name.takeUnless { name -> name.isBlank() || name == it.id } ?: requested.name,
            photo = it.photo ?: requested.photo, source = requested.source.ifBlank { Sources.YANDEX })
    } ?: requested
    val tracks =
        remember(page, library) {
            val saved = library.filter { it.track.remote != null }.associateBy { it.track.source to it.track.remote }
            page
                ?.tracks
                ?.map { row -> saved[row.source to row.id]?.preferCatalogCover(row) ?: row.asSong() }
                .orEmpty()
                .ifEmpty {
                    library
                        .filter { it.track.source == artist.source && it.track.artist.equals(artist.name, true) }
                        .sortedByDescending { it.countPlayed }
                }
        }
    if (allTracks) {
        ArtistTracksScreen(vm, artist, tracks, library, more) { allTracks = false }
        return
    }
    val albums =
        remember(page, tracks) {
            page?.albums.orEmpty().ifEmpty {
                tracks
                    .map { it.track }
                    .filter { it.album.isNotBlank() }
                    .distinctBy { it.album }
                    .map { Album(null, it.album, it.artist, it.art, it.source) }
            }
        }
    val similar = page?.similar.orEmpty()
    val followed by vm.followed.collectAsStateWithLifecycle()
    val localKey = "local:"+artist.name.trim().lowercase()
    val artistKey = artist.id?.let { "${artist.source}:$it" } ?: localKey
    val legacyKey = followed.firstOrNull { it.id == artist.id && it.performer().source == artist.source }?.id
    LaunchedEffect(legacyKey, artist.name) {
        if (legacyKey != null && artist.name.isNotBlank() && artist.name != legacyKey)
            vm.dao.renameFollowedArtist(legacyKey, artist.name)
    }
    val subscribed = followed.any { it.id == artistKey || it.id == localKey || it.id == legacyKey }
    LazyColumn(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 20.dp),
    ) {
        item {
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .background(
                        Brush.verticalGradient(listOf(Color(0xff541723), Color(0xff111113)))
                    )
            ) {
                LibraryDots(Modifier.matchParentSize())
                Column(
                    Modifier.fillMaxWidth().padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box {
                        ArtistPhoto(artist, 138)
                        if (!loading || artist.id != null) {
                            Box(
                                Modifier.align(Alignment.BottomEnd).padding(3.dp)
                                    .background(Panel, CircleShape).padding(7.dp)
                            ) {
                                ServiceBadge(artist.source.takeIf { page != null || artist.id != null })
                            }
                        }
                    }
                    Text(
                        artist.name,
                        fontWeight = FontWeight.Bold,
                        fontSize = 27.sp,
                        textAlign = TextAlign.Center,
                    )
                    OutlinedButton({
                        vm.task {
                            if (subscribed) {
                                vm.dao.unfollow(artistKey)
                                legacyKey?.let { vm.dao.unfollow(it) }
                                if (artistKey != localKey) vm.dao.unfollow(localKey)
                            }
                            else vm.dao.follow(FollowedArtist(artistKey,artist.name,artist.photo))
                        }
                    },Modifier.fillMaxWidth()) {
                        Text(if(subscribed) "Вы подписаны · Отписаться" else "Подписаться",color=Color.White)
                    }
                    if (artist.id != null && requested.source.ifBlank { "ya" } == Sources.YANDEX)
                        Button(
                            {
                                vm.artistWave(artist)
                                vm.notice.value = "Запускаем волну · " + artist.name
                            },
                            Modifier.fillMaxWidth().height(48.dp),
                            colors =
                                ButtonDefaults.buttonColors(
                                    containerColor = Ruby,
                                    contentColor = Color.White,
                                ),
                        ) {
                            Icon(Icons.Outlined.GraphicEq, null)
                            Spacer(Modifier.width(10.dp))
                            Text("Волна по артисту", fontWeight = FontWeight.Bold)
                        }
                }
                Btn(Icons.AutoMirrored.Outlined.ArrowBack, "Назад", action = back)
            }
        }
        if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth(), color = Red) }
        if (message.isNotEmpty())
            item {
                Text(message, color = Ink)
                TextButton({ retry++ }) { Text("Повторить", color = Red) }
            }
        if (tracks.isNotEmpty() || artist.id != null && !loading) {
            item {
                Section(
                    if (tracks.isEmpty()) "Треки" else if (page?.tracks.isNullOrEmpty()) "В медиатеке" else "Популярные треки",
                    "Все треки",
                ) { allTracks = true }
            }
            itemsIndexed(tracks.take(5)) { index, song ->
                ArtistTrackRow(song, { vm.toggleSong(song) }, { more(song) }) {
                    if (song.path != null || song.track.remote != null)
                        vm.playPlaylist(tracks, index, source = "Артист", ordered = true)
                    else more(song)
                }
            }
        }
        if (albums.isNotEmpty())
            item {
                Section("Альбомы")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(albums) { entry ->
                        Column(Modifier.width(132.dp).clickable { album(entry) }) {
                            Art(
                                Track("", entry.title, entry.artist, art = entry.cover),
                                Modifier.size(132.dp).clip(RoundedCornerShape(16.dp)),
                            )
                            Text(
                                entry.title,
                                Modifier.padding(top = 6.dp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                fontSize = 14.sp,
                            )
                        }
                    }
                }
            }
        if (similar.isNotEmpty())
            item {
                Section("Похожие исполнители")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(similar) { other ->
                        Column(
                            Modifier.width(100.dp).clickable { related(other) },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            ArtistPhoto(other, 94)
                            Text(
                                other.name,
                                Modifier.padding(top = 7.dp),
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                fontSize = 14.sp,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
    }
}

private fun Song.preferCatalogCover(row: Remote): Song =
    if (row.source == Sources.YOUTUBE && row.cover != null) copy(track = track.copy(art = row.cover)) else this

@Composable
private fun ArtistTracksScreen(
    vm: Model,
    artist: Performer,
    preview: List<Song>,
    library: List<Song>,
    more: (Song) -> Unit,
    back: () -> Unit,
) {
    var remote by remember(artist) { mutableStateOf<List<Remote>?>(null) }
    var loading by remember(artist) { mutableStateOf(true) }
    var retry by remember(artist) { mutableIntStateOf(0) }
    var error by remember(artist) { mutableStateOf<String?>(null) }
    LaunchedEffect(artist, retry) {
        error = null
        loading = true
        try {
            remote = artist.id?.let { id ->
                val api = vm.repo.searchProvider(artist.source.ifBlank { Sources.YANDEX })
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    if (api is io.exempale.provider.YouTubeMusic) api.loadArtistCatalog(id) { remote = it }
                    else api.artistCatalog(id)
                }
            }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = io.exempale.provider.failure(e)
        } finally {
            loading = false
        }
    }
    val songs = remember(remote, preview, library) {
        val saved = library.associateBy { it.track.source to it.track.remote }
        val catalog = remote.orEmpty().map { row ->
            saved[row.source to row.id]?.preferCatalogCover(row) ?: row.asSong()
        }
        (catalog + preview).distinctBy { it.track.id }
    }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Btn(Icons.AutoMirrored.Outlined.ArrowBack, "Назад", action = back)
            Column(Modifier.padding(8.dp)) {
                Text("Все треки", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(artist.name, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Red)
        error?.let {
            Text("Не удалось загрузить каталог. $it", color = Ink)
            TextButton({ retry++ }) { Text("Повторить", color = Red) }
        }
        if (!loading && remote != null && songs.isEmpty()) Text("У артиста пока нет доступных треков", color = Ink)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
            itemsIndexed(songs, key = { _, song -> song.track.id }) { index, song ->
                ArtistTrackRow(song, { vm.toggleSong(song) }, { more(song) }) {
                    if (song.path != null || song.track.remote != null)
                        vm.playPlaylist(songs, index, source = "Артист", ordered = true)
                    else more(song)
                }
            }
        }
    }
}

@Composable
private fun ArtistTrackRow(song: Song, like: () -> Unit, more: () -> Unit, play: () -> Unit) {
    val track = song.track
    Row(Modifier.fillMaxWidth().clickable(onClick = play), verticalAlignment = Alignment.CenterVertically) {
        Art(track, Modifier.size(50.dp).clip(RoundedCornerShape(12.dp)))
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(track.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                track.artist + if (track.ms > 0) " · " + clock(track.ms) else "",
                color = Ink, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        TrackBadge(track)
        HeartButton(track.liked, like)
        Btn(Icons.Outlined.MoreVert, "Действия", action = more)
    }
}
