package io.exempale.xmp

import androidx.core.content.edit
import androidx.core.net.toUri

import androidx.compose.material.icons.automirrored.outlined.ArrowBack

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.exempale.provider.Performer
import io.exempale.provider.Remote
import io.exempale.provider.Album
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import io.exempale.provider.Sources

fun Remote.asSong() =
    Song(
        Track(
            requireNotNull(trackKey(source, id)),
            title,
            artist,
            album,
            ms,
            cover,
            id,
            source,
            genre = genre,
            year = year,
        ),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        0,
        0,
        null,
        0,
    )

fun Track.asRemote() =
    Remote(
        requireNotNull(remote),
        title,
        artist,
        album,
        art,
        ms,
        genre,
        year,
        null,
        emptyList(),
        source,
    )

fun Model.toggleSong(s: Song) {
    val t = s.track
    when {
        t.remote != null && songs.value.none { it.track.id == t.id } -> collectRemote(t.asRemote())
        t.id.startsWith("device-") -> {
            val path = s.path
            if (path.isNullOrBlank()) notice.value = "Файл трека недоступен"
            else load(listOf(path.toUri()), false, "♥")
        }
        else ->
            task {
                repo.like(t)
                schedule(c)
            }
    }
}

/** Короткие подписи сервисов для чипов и значков треков. */
fun serviceLabel(source: String) =
    when (source) {
        ALL_SOURCES -> "Все источники"
        Sources.YANDEX -> "Яндекс"
        Sources.SOUNDCLOUD -> "SoundCloud"
        Sources.SPOTIFY -> "Spotify"
        Sources.YOUTUBE -> "YouTube"
        else -> source
    }

/** Значок источника композиции. */
@Composable
internal fun ServiceBadge(source: String?) {
    if (source == null) {
        Icon(Icons.Outlined.PhoneAndroid, "На устройстве", Modifier.size(20.dp), tint = Ink)
        return
    }
    val icon = when (source) {
        Sources.YANDEX -> R.drawable.service_ya
        Sources.SOUNDCLOUD -> R.drawable.service_sc
        Sources.SPOTIFY -> R.drawable.service_sp
        Sources.YOUTUBE -> R.drawable.service_yt
        else -> return
    }
    Icon(
        androidx.compose.ui.res.painterResource(icon),
        Sources.title(source),
        Modifier.size(20.dp),
        tint = Color.Unspecified,
    )
}

internal fun mergeSearchTracks(source: String, local: List<Song>, remote: List<Remote>): List<Song> {
    val saved = local.filter { it.track.remote != null && it.track.source == source }
    val byRemote = saved.associateBy { it.track.remote }
    return (saved + remote.filter { it.source == source }.map { byRemote[it.id] ?: it.asSong() })
        .distinctBy { it.track.remote }
}

@Composable
private fun SearchLogo() {    val glyphs = remember {
        listOf(
                "11111/10001/10001/10001/10001/10001/10001",
                "01110/10001/10001/10001/10001/10001/01110",
                "10001/10011/10011/10101/11001/11001/10001",
                "01110/10001/10000/10000/10000/10001/01110",
                "10001/10010/10100/11000/10100/10010/10001",
            )
            .map { it.split('/') }
    }
    Canvas(Modifier.width(136.dp).height(33.dp)) {
        val step = size.width / 29
        glyphs.forEachIndexed { i, rows ->
            rows.forEachIndexed { y, row ->
                row.forEachIndexed { x, c ->
                    if (c == '1')
                        drawCircle(
                            Color.White,
                            step * .36f,
                            androidx.compose.ui.geometry.Offset(
                                (6 * i + x + .5f) * step,
                                (y + .5f) * step,
                            ),
                        )
                }
            }
        }
    }
}

@Composable
fun SearchPage(vm: Model, library: List<Song>, scan: () -> Unit, more: (Song) -> Unit) {
    val queryField = rememberTextFieldState()
    val q = queryField.text.toString()
    var tab by remember { mutableIntStateOf(0) }
    val path = remember { mutableStateListOf<Performer>() }
    var album by remember { mutableStateOf<Album?>(null) }
    var section by remember { mutableStateOf("") }
    var browse by remember { mutableStateOf("") }
    val prefs = remember { vm.c.getSharedPreferences("search", 0) }
    var recent by remember {
        mutableStateOf(prefs.getString("recent", "").orEmpty().lines().filter { it.isNotBlank() })
    }
    val results by vm.results.collectAsStateWithLifecycle()
    val loading by vm.searching.collectAsStateWithLifecycle()
    val searchError by vm.searchError.collectAsStateWithLifecycle()
    val source by vm.searchSource.collectAsStateWithLifecycle()
    val lists by vm.lists.collectAsStateWithLifecycle()
    val links by vm.links.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    LaunchedEffect(q) { if (q.isNotEmpty()) browse = "" }
    val term = q.trim()
    val link = term.startsWith("https://", true)
    val home = term.isBlank() && browse.isEmpty()
    val combined = source == ALL_SOURCES
    fun save(items: List<String>) {
        recent = items.take(10)
        prefs.edit { putString("recent", recent.joinToString("\n")) }
    }
    fun commit() {
        focus.clearFocus()
        if (term.isNotBlank() && !link)
            save(listOf(term) + recent.filterNot { it.equals(term, true) })
    }
    fun reset() {
        queryField.setTextAndPlaceCursorAtEnd("")
        browse = ""
        tab = 0
        focus.clearFocus()
    }
    BackHandler(!home) { reset() }
    LaunchedEffect(term, source) {
        if (term.isEmpty() || link) vm.clearSearch()
        else {
            delay(300)
            if (term != vm.query) vm.search(term, source = source)
        }
    }
    LaunchedEffect(term, browse) {
        if (term.isNotBlank() && !link && browse.isEmpty()) {
            delay(1500)
            save(listOf(term) + recent.filterNot { it.equals(term, true) })
        }
    }
    val online = if (term.isNotEmpty() && term == vm.query) results else null
    val unified by produceState(emptyList<Song>(), library, term, online, combined, browse) {
        value = if (combined && term.isNotBlank() && !link && browse.isEmpty())
            withContext(Dispatchers.Default) { unifiedTracks(library, online?.songs.orEmpty(), term) }
        else emptyList()
    }
    val hits = if (combined && browse.isEmpty()) unified else
        remember(library, term, online, browse, links, source) {
            if (home) return@remember emptyList<Song>()
            val ids = links.filter { it.list == browse }.map { it.id }.toSet()
            if (browse.isNotEmpty() && browse != "На телефоне") {
                val indexed = library.associateBy { it.track.id }
                return@remember ids.mapNotNull { indexed[it] }
            }
            val local =
                library.filter {
                    val t = it.track
                    when {
                        browse == "На телефоне" -> it.path != null
                        browse.isNotEmpty() -> t.id in ids
                        else ->
                            t.source == source && t.remote != null && listOf(t.title, t.artist, t.album).any { value ->
                                value.contains(term, true)
                            }
                    }
                }
            if (browse.isNotEmpty()) local
            else mergeSearchTracks(source, local, online?.songs.orEmpty())
        }
    val artists =
        remember(hits, online, term) {
            val remote = (online?.artists.orEmpty() + online?.songs.orEmpty().flatMap { it.performers })
                .distinctBy { it.source to (it.id ?: it.name.lowercase()) }
            val names = remote.map { it.name.lowercase() }.toSet()
            val credited = online?.songs.orEmpty().filter { it.performers.isNotEmpty() }
                .map { it.source to it.id }.toSet()
            remote + hits.map { it.track }.filter {
                (it.source to it.remote) !in credited && it.artist.isNotBlank() &&
                    it.artist.lowercase() !in names && it.artist.contains(term, true)
            }.distinctBy { it.artist.lowercase() }.map { Performer(null, it.artist, source = it.source) }
        }
    val albums =
        remember(hits, online) {
            val remoteAlbums = online?.albums.orEmpty() + online?.songs.orEmpty().mapNotNull { song ->
                song.albumId?.let { Album(it,song.album,song.artist,song.cover,song.source) }
            }
            val releases = remoteAlbums.map { it.title to it.artist }.toSet()
            val localAlbums = hits.map { it.track }.filter { t ->
                t.album.isNotBlank() && (t.album to t.artist) !in releases
            }.map { Album(null,it.album,it.artist,it.art,it.source) }
            (remoteAlbums.distinctBy { it.source to (it.id ?: it) } + localAlbums.distinctBy { it.title to it.artist })
                .filter { it.title.isNotBlank() }
        }
    val playlists = lists.filter { list -> list.name.contains(term, true) && (combined || links.any { link -> link.list == list.name && library.any { it.track.id == link.id && it.track.source == source && it.track.remote != null } }) }
    val state = rememberLazyListState()
    LaunchedEffect(term, browse, tab, source) { state.scrollToItem(0) }
    fun choose(value: String) {
        queryField.setTextAndPlaceCursorAtEnd(value)
        browse = ""
        tab = 0
        focus.clearFocus()
    }
    fun start(s: Song) {
        commit()
        when {
            s.path != null -> vm.play(listOf(s),source="Поиск")
            s.track.remote != null -> vm.playRemoteSong(s,"Поиск")
            else -> more(s)
        }
    }
    if (section.isNotEmpty() || album != null) {
        DiscoveryScreen(vm,section,album,library,more, if (combined) playbackSources(vm.c).firstOrNull() ?: Sources.YANDEX else source) {
            section = ""
            album = null
        }
        return
    }
    if (path.isNotEmpty()) {
        val current = path.last()
        key(current) {
            ArtistScreen(vm,current,library,more,{ album = it },{ path.add(it) }) {
                path.removeLastOrNull()
            }
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        if (home)
            Box(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
                LibraryDots(Modifier.matchParentSize())
                Column {
                    Logo()
                    Spacer(Modifier.height(15.dp))
                    SearchLogo()
                }
            }
        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!home) Btn(Icons.AutoMirrored.Outlined.ArrowBack, "Назад") { reset() }
            Row(
                Modifier.weight(1f).height(52.dp).pane(19).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Search, null, Modifier.size(21.dp), Ink)
                BasicTextField(
                    state = queryField,
                    modifier = Modifier.weight(1f).padding(horizontal = 9.dp),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    textStyle = LocalTextStyle.current.copy(color = Color.White, fontSize = 15.sp),
                    cursorBrush = SolidColor(Red),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    onKeyboardAction = { commit() },
                    decorator = { inner ->
                        if (q.isEmpty())
                            Text(
                                browse.ifEmpty { "Трек, артист, альбом или ссылка" },
                                color = Ink,
                                fontSize = 13.sp,
                                maxLines = 1,
                            )
                        inner()
                    },
                )
                if (!home) Btn(Icons.Outlined.Close, "Очистить") { reset() }
                else
                    Btn(Icons.Outlined.DocumentScanner, "Найти на телефоне") {
                        scan()
                        browse = "На телефоне"
                    }
            }
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            itemsIndexed(
                listOf(ALL_SOURCES, Sources.YANDEX, Sources.SOUNDCLOUD, Sources.SPOTIFY, Sources.YOUTUBE)
            ) { _, src ->
                Box(
                    Modifier.clip(RoundedCornerShape(15.dp))
                        .background(if (source == src) Ruby else Panel)
                        .clickable { vm.setSource(src) }
                        .padding(horizontal = 14.dp, vertical = 9.dp)
                ) {
                    Text(serviceLabel(src), fontSize = 13.sp, color = Color.White)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            itemsIndexed(
                listOf(if (home) "Обзор" else "Все", "Треки", "Артисты", "Альбомы", "Плейлисты")
            ) { i, label ->
                val count = listOf(0, hits.size, artists.size, albums.size, playlists.size)[i]
                Box(
                    Modifier.clip(RoundedCornerShape(15.dp))
                        .background(if (tab == i) Ruby else Panel)
                        .clickable { tab = i }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(
                        if (!home && i > 0) "$label  $count" else label,
                        fontSize = 13.sp,
                        color = Color.White,
                    )
                }
            }
        }
        if (combined && home && tab == 0)
            Text("Поиск по медиатеке и подключённым сервисам", color = Ink, fontSize = 12.sp)
        if (loading && !home) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!home && searchError.isNotEmpty() && !link) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(searchError, Modifier.weight(1f), color = Ink, fontSize = 12.sp)
                TextButton({ vm.search(term, source = source) }) { Text("Повторить") }
            }
        }
        LazyColumn(
            Modifier.weight(1f),
            state = state,
            contentPadding = PaddingValues(bottom = 20.dp),
        ) {
            if (home && tab == 0) {
                if (recent.isNotEmpty()) {
                    item { Section("Недавние запросы", "Очистить") { save(emptyList()) } }
                    items(recent) { value ->
                        Row(
                            Modifier.fillMaxWidth().clickable { choose(value) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Outlined.History, null, tint = Ink)
                            Text(value, Modifier.weight(1f).padding(start = 12.dp), maxLines = 1)
                            Btn(Icons.Outlined.Close, "Удалить", Ink) { save(recent - value) }
                        }
                    }
                }
                item { Section("Актуальное") }
                items(2) { row ->
                    Row(
                        Modifier.padding(bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        repeat(2) { col ->
                            val i = row * 2 + col
                            val label = listOf("Популярное", "Новинки", "Жанры", "Настроения")[i]
                            Box(
                                Modifier.weight(1f).height(83.dp).pane(18, i == 0).clickable {
                                    section = label
                                }
                            ) {
                                if (i == 0) LibraryDots(Modifier.matchParentSize())
                                Column(Modifier.padding(13.dp)) {
                                    Icon(
                                        listOf(
                                            Icons.Outlined.LocalFireDepartment,
                                            Icons.Outlined.AutoAwesome,
                                            Icons.Outlined.GridView,
                                            Icons.Outlined.GraphicEq,
                                        )[i],
                                        null,
                                        tint = if (i == 0) Red else Ink,
                                    )
                                    Text(label, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            } else if (link) {
                item {
                    Row {
                        Button({ vm.stream(term) }) { Text("Слушать") }
                        TextButton({ vm.addUrl(term, "") }) { Text("Скачать") }
                    }
                }
            } else {
                if (tab == 0 && term.isNotBlank() && hits.isNotEmpty()) {
                    val best =
                        hits.firstOrNull { it.track.artist.equals(term, true) } ?: hits.first()
                    val match = artists.firstOrNull { it.name.equals(term,true) }
                        ?: artists.firstOrNull { it.name.equals(best.track.artist,true) && it.name.contains(term,true) }
                    val artist = match != null
                    item {
                        Section("Лучший результат")
                        Row(
                            Modifier.fillMaxWidth()
                                .pane(18)
                                .clickable {
                                    if (artist) {
                                        commit()
                                        path.add(requireNotNull(match))
                                    } else start(best)
                                }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (match != null) ArtistPhoto(match,56) else Art(best.track, Modifier.size(56.dp).clip(RoundedCornerShape(11.dp)))
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(
                                    match?.name ?: best.track.title,
                                    maxLines = 1,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    if (artist) "Артист" else best.track.artist,
                                    color = Ink,
                                    fontSize = 13.sp,
                                )
                            }
                            Icon(Icons.Outlined.ChevronRight, null, tint = Ink)
                        }
                    }
                }
                if (tab in 0..1 && hits.isNotEmpty()) {
                    item {
                        Section("Треки", if (tab == 0 && hits.size > 4) "Показать все" else "") {
                            tab = 1
                        }
                    }
                    items(if (tab == 0 && term.isNotBlank()) hits.take(4) else hits) { song ->
                        val t = song.track
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { start(song) }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Art(t, Modifier.size(49.dp).clip(RoundedCornerShape(11.dp)))
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(
                                    t.title,
                                    fontFamily = labelFont,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.Medium,
                                )
                                val credits = online?.songs?.firstOrNull { it.id == t.remote && it.source == t.source }
                                    ?.performers.orEmpty().ifEmpty {
                                        listOfNotNull(artists.firstOrNull { it.name.equals(t.artist,true) }
                                            ?: t.artist.takeIf { it.isNotBlank() }?.let { Performer(null,it, source = t.source) })
                                    }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState())) {
                                        credits.forEachIndexed { index, credit ->
                                            if (index > 0) Text(", ",color = Ink,fontSize = 13.sp)
                                            Text(credit.name, Modifier.clickable {
                                                commit()
                                                path.add(credit)
                                            },color = Ink,fontFamily = labelFont,fontSize = 13.sp,maxLines = 1)
                                        }
                                    }
                                    if (t.ms > 0) Text(" · "+clock(t.ms),color = Ink,fontSize = 13.sp)
                                    Spacer(Modifier.width(7.dp))
                                    TrackBadge(t)
                                }
                            }
                            HeartButton(t.liked) { vm.toggleSong(song) }
                            Btn(Icons.Outlined.MoreVert, "Действия") {
                                commit()
                                more(song)
                            }
                        }
                    }
                    if (tab == 1 && online != null && online.songs.isNotEmpty())
                        item {
                            TextButton({ vm.search(term, true) }, enabled = !loading) {
                                Text("Загрузить ещё")
                            }
                        }
                }
                if ((tab == 2 || tab == 0) && artists.isNotEmpty()) {
                    item { Section("Артисты", if (tab == 0 && artists.size > 3) "Показать все" else "") { tab = 2 } }
                    items(if(tab == 0) artists.take(3) else artists) { artist ->
                        ArtistRow(artist) { commit(); path.add(artist) }
                    }
                    if(tab == 2 && online?.artists?.isNotEmpty() == true) item {
                        TextButton({ vm.search(term,true) },enabled = !loading) { Text("Загрузить ещё") }
                    }
                }
                if ((tab == 0 || tab == 3) && albums.isNotEmpty())
                    item {
                        Section("Альбомы", if (tab == 0) "Показать все" else "") { tab = 3 }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(albums) { entry ->
                                Column(
                                    Modifier.width(125.dp).clickable {
                                        commit()
                                        album = entry
                                    }
                                ) {
                                    Art(
                                        Track(entry.id.orEmpty(), entry.title, entry.artist, art = entry.cover),
                                        Modifier.size(125.dp).clip(RoundedCornerShape(15.dp)),
                                    )
                                    Text(entry.title, maxLines = 2, fontSize = 13.sp, overflow = TextOverflow.Ellipsis)
                                    Text(entry.artist, maxLines = 1, fontSize = 12.sp, color = Ink, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                if (tab == 3 && online?.albums?.isNotEmpty() == true) item {
                    TextButton({ vm.search(term,true) },enabled = !loading) { Text("Загрузить ещё") }
                }
                if (tab == 4 || (tab == 0 && term.isNotEmpty()))
                    items(playlists) { list ->
                        TextButton({
                            commit()
                            queryField.setTextAndPlaceCursorAtEnd("")
                            browse = list.name
                            tab = 1
                        }) {
                            Text(list.name)
                        }
                    }
                if (
                    !loading &&
                        listOf(
                            hits.size + playlists.size + albums.size + artists.size,
                            hits.size,
                            artists.size,
                            albums.size,
                            playlists.size,
                        )[tab] == 0
                )
                    item {
                        Text("Ничего не найдено", Modifier.padding(vertical = 24.dp), color = Ink)
                    }
            }
        }
    }
}

@Composable
internal fun Section(title: String, action: String = "", click: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(top = 15.dp, bottom = 6.dp).heightIn(min = 38.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        if (action.isNotEmpty()) TextButton(click) { Text(action, color = Red, fontSize = 13.sp) }
    }
}

internal fun Track.badgeSource(): String? = source.takeIf { remote != null }

@Composable
internal fun TrackBadge(track: Track) {
    if (!track.id.startsWith("stream-")) ServiceBadge(track.badgeSource())
}
