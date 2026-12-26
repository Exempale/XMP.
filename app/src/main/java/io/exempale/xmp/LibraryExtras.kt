package io.exempale.xmp

import androidx.core.net.toUri

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.room.withTransaction
import coil.compose.AsyncImage
import io.exempale.provider.Album
import io.exempale.provider.Performer
import java.io.File
import kotlinx.coroutines.*

@Composable
fun PlaybackScrubber(player: Player, timing: PlaybackTime, drag: Float?, change: (Float?) -> Unit) {
    val duration = timing.duration
    val id = player.currentMediaItem?.mediaId
    val currentChange by rememberUpdatedState(change)
    Box(
        Modifier.fillMaxWidth().height(46.dp).pointerInput(id, duration) {
            if (duration <= 0) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                fun fraction(x: Float) = (x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                currentChange(fraction(down.position.x))
                try {
                    while (true) {
                        val point =
                            awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        val value = fraction(point.position.x)
                        point.consume()
                        currentChange(value)
                        if (!point.pressed) {
                            if (player.currentMediaItem?.mediaId == id) {
                                val target = (duration * value).toLong().coerceIn(0L, duration - 1)
                                if (player.isCurrentMediaItemSeekable) player.seekTo(target)
                                else Audio.engine?.seekStream(id, target)
                            }
                            break
                        }
                    }
                } finally {
                    currentChange(null)
                }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Bar(drag ?: timing.fraction, thumb = duration > 0)
    }
}

@Composable
fun ArtistLinks(vm: Model, track: Track?, player: Player?, size: Int) {
    if (track == null) return
    val extras = player?.currentMediaItem?.takeIf { it.mediaId == track.id }?.mediaMetadata?.extras
    val names =
        extras?.getStringArray("artistNames")?.toList().orEmpty().takeUnless { names -> names.any { it.damagedText() } }.orEmpty().ifEmpty {
            track.artist.split(", ")
        }
    val ids = extras?.getStringArray("artistIds")
    Row(
        Modifier.fillMaxWidth().height(if (size > 12) 32.dp else 22.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        names.forEachIndexed { index, name ->
            if (index > 0) Text(", ", color = Ink, fontSize = size.sp)
            Text(
                name,
                Modifier.clickable(enabled = name.isNotBlank()) {
                    vm.showArtist(track, name, ids?.getOrNull(index))
                },
                color = Ink,
                maxLines = 1,
                fontSize = size.sp,
                fontFamily = labelFont,
                lineHeight = (size + 3).sp,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun ArtistOverlay(vm: Model, initial: Performer, library: List<Song>) {
    val stack = remember { mutableStateListOf(initial) }
    var album by remember { mutableStateOf<Album?>(null) }
    Surface(Modifier.fillMaxSize(), color = Color.Black) {
        Box(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            val release = album
            if (release != null)
                DiscoveryScreen(vm, "", release, library, { vm.selected.value = it }) {
                    album = null
                }
            else
                key(stack.last()) {
                    ArtistScreen(
                        vm,
                        stack.last(),
                        library,
                        { vm.selected.value = it },
                        { album = it },
                        { stack.add(it) },
                    ) {
                        if (stack.size > 1) stack.removeAt(stack.lastIndex)
                        else vm.artistView.value = null
                    }
                }
        }
    }
}

internal fun FollowedArtist.performer(): Performer {
    if (id.startsWith("local:")) return Performer(null, name, photo)
    val source = when {
        ':' in id -> id.substringBefore(':')
        id.startsWith("UC") && id.length == 24 -> "yt"
        id.length == 22 && id.all { it.isLetterOrDigit() } -> "sp"
        photo?.contains(".sndcdn.com/") == true -> "sc"
        else -> "ya"
    }
    return Performer(id.substringAfter(':'), name, photo, source)
}

@Composable
fun FollowedArtists(vm: Model, search: () -> Unit, query: String = "") {
    val followed by vm.followed.collectAsStateWithLifecycle()
    val visible = remember(followed, query) { filterLibraryItems(followed, query) { it.name } }
    val state = rememberLazyListState()
    LaunchedEffect(query) { state.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize(), state = state) {
        if (visible.isEmpty() && query.isNotBlank())
            item { Text("Артисты не найдены", Modifier.padding(vertical = 16.dp), color = Ink) }
        if (followed.isEmpty() && query.isBlank())
            item {
                Text(
                    "Здесь появятся артисты, на которых ты подпишешься.",
                    Modifier.padding(vertical = 16.dp),
                    color = Ink,
                )
                Button(search) { Text("Найти артиста") }
            }
        items(visible, key = { it.id }) { row ->
            val artist =
                row.performer()
            ArtistRow(artist) { vm.artistView.value = artist }
        }
    }
}

private suspend fun Model.moveSong(name: String, id: String, step: Int) {
    repo.db.withTransaction {
        val rows = dao.ordered(name).toMutableList()
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0 || index + step !in rows.indices) return@withTransaction
        rows.add(index + step, rows.removeAt(index))
        rows.forEachIndexed { i, row ->
            if (row.position != i + 1L) dao.link(row.copy(position = i + 1L))
        }
    }
}

@Composable
private fun ListArt(cover: String?, size: Int) {
    Box(
        Modifier.size(size.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xff351119)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Outlined.MusicNote, null, tint = Red)
        if (cover != null)
            AsyncImage(
                coverModel(cover),
                null,
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
    }
}

@Composable
private fun PlaylistEditor(
    vm: Model,
    original: Playlist?,
    close: () -> Unit,
    saved: (String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(original?.name.orEmpty()) }
    var photo by rememberSaveable { mutableStateOf(original?.cover) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) {
            if (it != null) photo = it.toString()
        }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        containerColor = Panel,
        title = { Text(if (original == null) "Новый плейлист" else "Изменить плейлист") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val preview = photo
                if (preview?.startsWith("content:") == true)
                    AsyncImage(
                        preview.toUri(),
                        null,
                        Modifier.size(112.dp).clip(RoundedCornerShape(16.dp)),
                        contentScale = ContentScale.Crop,
                    )
                else ListArt(photo, 112)
                Row {
                    TextButton({ picker.launch("image/*") }, enabled = !busy) {
                        Text("Обложка", color = Red)
                    }
                    if (photo != null)
                        TextButton({ photo = null }, enabled = !busy) {
                            Text("Убрать", color = Ink)
                        }
                }
                OutlinedTextField(
                    name,
                    {
                        name = it
                        error = ""
                    },
                    enabled = !busy,
                    label = { Text("Название") },
                    singleLine = true,
                )
                if (error.isNotEmpty()) Text(error, color = Red)
            }
        },
        confirmButton = {
            Button(
                {
                    val title = name.trim()
                    busy = true
                    vm.task {
                        try {
                            val cover =
                                withContext(Dispatchers.IO) {
                                    vm.copyPhoto(photo, "playlist-covers")
                                }
                            vm.repo.db.withTransaction {
                                if (title != original?.name && vm.dao.findList(title) != null)
                                    throw IllegalArgumentException()
                                if (original == null) vm.dao.playlist(Playlist(title, cover))
                                else {
                                    check(vm.dao.findList(original.name) == original)
                                    vm.dao.editList(original.name, title, cover)
                                    vm.dao.renameLinks(original.name, title)
                                    vm.dao.renameImportedList(original.name, title)
                                }
                            }
                            saved(title)
                            original
                                ?.cover
                                ?.takeIf { it != cover }
                                ?.let { File(it) }
                                ?.takeIf { it.parentFile == File(vm.c.filesDir, "playlist-covers") }
                                ?.delete()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: IllegalArgumentException) {
                            error = "Проверь название и обложку. Возможно, плейлист уже существует."
                        } catch (e: Exception) {
                            error = "Не удалось сохранить плейлист"
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && name.isNotBlank() && name.trim() != "♥",
            ) {
                Text("Сохранить")
            }
        },
        dismissButton = { TextButton(close, enabled = !busy) { Text("Отмена") } },
    )
}

@Composable
fun PlaylistsTab(
    vm: Model,
    library: List<Song>,
    lists: List<Playlist>,
    links: List<PlaylistTrack>,
    libraryQuery: String = "",
    onOpen: () -> Unit = {},
) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable(selected, adding) { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val scroll = rememberLazyListState()
    LaunchedEffect(query, libraryQuery, selected, adding) { scroll.scrollToItem(0) }
    fun back() {
        focus.clearFocus()
        when {
            query.isNotEmpty() -> query = ""
            adding -> adding = false
            else -> selected = null
        }
    }
    val playlist = lists.find { it.name == selected }
    val indexed = remember(library) { library.associateBy { it.track.id } }
    val grouped = remember(links) { links.groupBy { it.list } }
    val tracks =
        remember(indexed, grouped, selected) {
            grouped[selected].orEmpty().mapNotNull { indexed[it.id] }
        }
    BackHandler(selected != null) { back() }
    if (editing)
        PlaylistEditor(vm, playlist, { editing = false }) {
            onOpen()
            selected = it
            editing = false
        }
    if (playlist == null) {
        Button(
            {
                selected = null
                editing = true
            },
            Modifier.fillMaxWidth(),
        ) {
            Text("+ Создать плейлист")
        }
        val visibleLists =
            remember(lists, libraryQuery) { filterLibraryItems(lists, libraryQuery) { it.name } }
        LazyColumn(Modifier.fillMaxSize(), state = scroll) {
            if (visibleLists.isEmpty())
                item {
                    Text(
                        if (libraryQuery.isNotBlank()) "Плейлисты не найдены"
                        else "Создай свой первый плейлист",
                        Modifier.padding(vertical = 16.dp),
                        color = Ink,
                    )
                }
            items(visibleLists, key = { it.name }) { list ->
                val entries = grouped[list.name].orEmpty()
                Row(
                    Modifier.fillMaxWidth()
                        .clickable {
                            onOpen()
                            selected = list.name
                            adding = false
                        }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ListArt(
                        list.cover ?: entries.firstOrNull()?.let { indexed[it.id]?.track?.art },
                        62,
                    )
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(
                            list.name,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text("Треков · " + entries.size, color = Ink, fontSize = 13.sp)
                    }
                    Icon(Icons.Outlined.ChevronRight, null, tint = Ink)
                }
            }
        }
        return
    }
    val name = playlist.name
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Btn(Icons.AutoMirrored.Outlined.ArrowBack, "Назад") { back() }
        ListArt(playlist.cover ?: tracks.firstOrNull()?.track?.art, 46)
        Text(
            name,
            Modifier.weight(1f).padding(horizontal = 10.dp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            fontWeight = FontWeight.Bold,
        )
        if (tracks.isNotEmpty())
            Btn(Icons.Outlined.GraphicEq, "Волна по плейлисту", Red) { vm.seededWave(tracks, name) }
        Btn(Icons.Outlined.Edit, "Изменить плейлист") { editing = true }
    }
    TextButton({
        adding = !adding
        query = ""
    }) {
        Text(if (adding) "Готово" else "+ Добавить треки", color = Red)
    }
    OutlinedTextField(
        query,
        { query = it },
        Modifier.fillMaxWidth(),
        placeholder = {
            Text(if (adding) "Поиск по медиатеке" else "Поиск в плейлисте", fontSize = 14.sp)
        },
        singleLine = true,
        shape = RoundedCornerShape(18.dp),
        leadingIcon = { Icon(Icons.Outlined.Search, null, tint = Ink) },
        trailingIcon = {
            if (query.isNotEmpty()) Btn(Icons.Outlined.Close, "Очистить") { query = "" }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
    )
    val ids = remember(tracks) { tracks.map { it.track.id }.toSet() }
    val positions = remember(tracks) { tracks.mapIndexed { i, s -> s.track.id to i }.toMap() }
    val rows =
        remember(adding, tracks, library, query) {
            filterSavedTracks(
                if (adding) library.filterNot { it.track.id.startsWith("device-") } else tracks,
                query,
            )
        }
    if (query.isNotBlank())
        Text(
            "Найдено · " + rows.size,
            color = Ink,
            fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 6.dp),
        )
    key(adding, name) {
        LazyColumn(Modifier.fillMaxSize(), state = scroll) {
            if (rows.isEmpty())
                item {
                    Text(
                        if (query.isNotBlank()) "Треки не найдены"
                        else if (adding) "Добавь трек через меню ⋮ в поиске или импортируй файл."
                        else "В плейлисте пока нет треков",
                        Modifier.padding(vertical = 14.dp),
                        color = Ink,
                    )
                }
            itemsIndexed(rows, key = { _, song -> song.track.id }) { index, song ->
                val t = song.track
                Row(
                    Modifier.fillMaxWidth().animateItem().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.weight(1f).clickable {
                            focus.clearFocus()
                            if (!adding && (song.path != null || t.remote != null))
                                vm.playPlaylist(rows, index)
                            else if (song.path != null)
                                vm.play(
                                    rows.filter { it.path != null },
                                    rows.take(index).count { it.path != null },
                                )
                            else if (t.remote != null) vm.playRemoteSong(song)
                            else vm.selected.value = song
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Art(t, Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)))
                        Column(Modifier.weight(1f).padding(start = 8.dp)) {
                            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                t.artist,
                                color = Ink,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (!adding) {
                        val position = positions[t.id] ?: -1
                        Btn(
                            Icons.Outlined.KeyboardArrowUp,
                            "Выше",
                            if (position > 0) Color.White else Ink,
                        ) {
                            if (position > 0) vm.task { vm.moveSong(name, t.id, -1) }
                        }
                        Btn(
                            Icons.Outlined.KeyboardArrowDown,
                            "Ниже",
                            if (position in 0 until tracks.lastIndex) Color.White else Ink,
                        ) {
                            if (position in 0 until tracks.lastIndex)
                                vm.task { vm.moveSong(name, t.id, 1) }
                        }
                    }
                    if (t.id in ids)
                        Btn(
                            if (adding) Icons.Outlined.Check
                            else Icons.Outlined.RemoveCircleOutline,
                            "Убрать из плейлиста",
                            Red,
                        ) {
                            vm.task { vm.dao.removeFrom(name, t.id) }
                        }
                    else Btn(Icons.Outlined.Add, "Добавить") { vm.task { vm.repo.add(name, t.id) } }
                }
            }
        }
    }
}
