package io.exempale.xmp

import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft

import androidx.activity.compose.*
import androidx.room.withTransaction
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.core.graphics.drawable.toBitmap
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.*
import io.exempale.provider.Sources

private fun String.searchForm() = lowercase().replace('ё','е')
private val wordSeparator = Regex("""\s+""")

internal fun <T> filterLibraryItems(rows: List<T>, query: String, text: (T) -> String): List<T> {
    if (query.isBlank()) return rows
    val terms = query.trim().searchForm().split(wordSeparator)
    return rows.filter { item ->
        val normalized = text(item).searchForm()
        terms.all { it in normalized }
    }
}

internal fun filterSavedTracks(rows: List<Song>, query: String): List<Song> =
    filterLibraryItems(rows, query) { "${it.track.title} ${it.track.artist} ${it.track.album}" }

@Composable
fun LibraryScreen(vm: Model, all: List<Song>, search: Boolean, openSearch: () -> Unit = {}) {
    var tab by androidx.compose.runtime.saveable.rememberSaveable(search) { mutableIntStateOf(0) }
    var finding by rememberSaveable(search) { mutableStateOf(false) }
    var query by rememberSaveable(search) { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    val scroll = rememberLazyListState()
    fun closeSearch() {
        focus.clearFocus()
        finding = false
        query = ""
    }
    BackHandler(finding) { closeSearch() }
    LaunchedEffect(query, finding, tab) {
        if (finding) scroll.scrollToItem(0)
    }
    var list by rememberSaveable(search) { mutableStateOf("") }
    var sort by rememberSaveable { mutableIntStateOf(0) }
    var librarySource by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<Song?>(null) }
    val lists by vm.lists.collectAsStateWithLifecycle()
    val artists by vm.followed.collectAsStateWithLifecycle()
    val links by vm.links.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val permission =
        if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_AUDIO
        else android.Manifest.permission.READ_EXTERNAL_STORAGE
    val ask =
        rememberLauncherForActivityResult(RequestPermission()) { granted ->
            if (granted) vm.scanDevice()
            else vm.notice.value = "Доступ не выдан · используйте «Файлы»"
        }
    val target = list
    val files =
        rememberLauncherForActivityResult(OpenMultipleDocuments()) { vm.load(it, false, target) }
    val folder =
        rememberLauncherForActivityResult(OpenDocumentTree()) {
            if (it != null) vm.load(listOf(it), true, target)
        }
    val playable by vm.indexed.collectAsStateWithLifecycle()
    val sorted =
        remember(all, playable, list, links, sort) {
            val ids = links.filter { it.list == list }.map { it.id }.toSet()
            val indexed = playable.associateBy { it.track.id }
            all.filter { saved ->
                    val t = saved.track
                    when (list) {
                        "♥" -> t.liked
                        "" -> t.liked || t.remote == null || links.any { it.id == t.id && it.list != "♥" }
                        else -> t.id in ids
                    }
                }
                .map { saved -> indexed[saved.track.id]?.copy(track = saved.track) ?: saved }
                .let { songs -> when (sort) { 1 -> songs.sortedBy { it.track.title.lowercase() }; 2 -> songs.sortedBy { it.track.artist.lowercase() }; else -> songs.sortedByDescending { it.track.addedAt ?: 0L } } }
        }
    LaunchedEffect(sort, list, librarySource) {
        if (!search && tab == 0) scroll.scrollToItem(0)
    }
    val transfers by vm.dao.transfers().collectAsStateWithLifecycle(emptyList())
    val cachedSpotify = remember(transfers) { transfers.filter { it.state == SPOTIFY_CACHED }.map { it.id }.toSet() }
    val visible = remember(sorted, query, librarySource) { filterSavedTracks(sorted, query).filter { librarySource.isEmpty() || (it.track.remote != null && it.track.source == librarySource) } }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (finding) {
            LaunchedEffect(Unit) { requester.requestFocus() }
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Btn(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "К медиатеке", action = ::closeSearch)
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.weight(1f).focusRequester(requester),
                    placeholder = { Text(listOf("Трек, артист или альбом","Имя артиста","Название плейлиста")[tab], fontSize = 14.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(18.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    trailingIcon = {
                        if (query.isNotEmpty()) Btn(Icons.Outlined.Close, "Очистить") { query = "" }
                    },
                )
            }
            LazyRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                itemsIndexed(listOf("Треки","Артисты","Плейлисты")) { index,title ->
                    FilterChip(tab==index,{ focus.clearFocus(); query=""; tab=index },{Text(title)},shape=CircleShape)
                }
            }
            val count = when(tab) {
                1 -> filterLibraryItems(artists,query) {it.name}.size
                2 -> filterLibraryItems(lists,query) {it.name}.size
                else -> visible.size
            }
            Text(listOf(if (list == "♥") "Любимые" else "Мои треки","Артисты","Плейлисты")[tab] + " · " + count,
                Modifier.padding(vertical = 8.dp), color = Ink, fontSize = 13.sp)
        } else if (!search) {
            Box(Modifier.fillMaxWidth()) {
                LibraryDots(Modifier.matchParentSize())
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().height(54.dp), verticalAlignment = Alignment.CenterVertically) {
                        Logo()
                        Spacer(Modifier.weight(1f))
                        Btn(Icons.Outlined.Search, "Поиск в медиатеке") {
                            finding = true
                        }
                        Box {
                            Btn(Icons.Outlined.MoreVert, "Меню") { menu = true }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem({ Text("Найти на телефоне") }, { menu = false; ask.launch(permission) })
                                listOf("", "♥").forEach { name ->
                                    DropdownMenuItem({ Text(name.ifEmpty { "Все треки" }) }, { list = name; tab=0; menu = false })
                                }
                            }
                        }
                    }
                    DotLibraryTitle(Modifier.padding(top = 7.dp, bottom = 22.dp))
                    LazyRow(horizontalArrangement=Arrangement.spacedBy(8.dp), modifier=Modifier.padding(bottom=10.dp)) {
                        itemsIndexed(listOf("Треки","Артисты","Плейлисты")) { index,title ->
                            FilterChip(tab==index,{tab=index},{Text(title)},shape=CircleShape,
                                colors=FilterChipDefaults.filterChipColors(selectedContainerColor=Ruby,selectedLabelColor=androidx.compose.ui.graphics.Color.White))
                        }
                    }
                    if(tab==0) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button({ files.launch(arrayOf("audio/*", "application/ogg")) }, Modifier.weight(1f).height(48.dp), enabled = !busy) {
                            Icon(Icons.Outlined.CreateNewFolder, null, Modifier.size(20.dp)); Spacer(Modifier.width(6.dp)); Text("+ Файлы")
                        }
                        OutlinedButton({ folder.launch(null) }, Modifier.weight(1f).height(48.dp), enabled = !busy) {
                            Icon(Icons.Outlined.FolderOpen, null, Modifier.size(20.dp)); Spacer(Modifier.width(6.dp)); Text("+ Папка")
                        }
                    }
                    Box(Modifier.padding(top = 10.dp)) {
                        TextButton({ sortMenu = true }) {
                            Text(listOf("Сначала новые", "По названию", "По исполнителю")[sort], color = androidx.compose.ui.graphics.Color.White)
                            Icon(Icons.Outlined.ExpandMore, null, Modifier.size(18.dp), tint = Ink)
                        }
                        DropdownMenu(sortMenu, { sortMenu = false }) {
                            listOf("Сначала новые", "По названию", "По исполнителю").forEachIndexed { index, label ->
                                DropdownMenuItem({ Text(label) }, { sort = index; sortMenu = false })
                            }
                        }
                    }
                    if (list.isNotEmpty()) TextButton({ list = "" }) { Text("${list} ×") }
                    }
                }
            }
        } else {
            SearchPage(vm, playable, { ask.launch(permission) }, { vm.selected.value = it })
        }
        if (!search && tab==1) FollowedArtists(vm,openSearch,query)
        if (!search && tab==2) PlaylistsTab(vm,playable,lists,links,query,::closeSearch)
        if (!search && tab==0) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf("", Sources.YANDEX, Sources.SOUNDCLOUD, Sources.SPOTIFY, Sources.YOUTUBE)) { src ->
                    FilterChip(librarySource == src, { librarySource = src }, { Text(if (src.isEmpty()) "Все" else serviceLabel(src)) })
                }
            }
        }
        if (!search && tab==0) LazyColumn(state = scroll) {
                if (visible.isEmpty())
                    item {
                        Text(
                            if (query.isNotBlank()) "В сохранённых треках совпадений нет"
                            else if (list == "♥") "В избранном пока нет треков"
                            else "Добавьте аудио через «Файлы» или «Папка».",
                            Modifier.padding(vertical = 24.dp),
                            color = Ink,
                        )
                    }
                itemsIndexed(visible, key = { _, s -> s.track.id }) { i, s ->
                    val t = s.track
                    Row(
                        Modifier.fillMaxWidth()
                            .animateItem()
                            .padding(vertical = 2.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .border(1.dp, androidx.compose.ui.graphics.Color(0xff202020), RoundedCornerShape(18.dp))
                            .clickable {
                                if (finding && (s.path != null || t.remote != null)) {
                                    focus.clearFocus()
                                    vm.playPlaylist(visible, i)
                                }
                                else if (s.path == null && s.track.remote != null) vm.playRemoteSong(s)
                                else if (s.path == null) edit = s
                                else vm.play(visible.filter { it.path != null }, visible.take(i).count { it.path != null })
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(Panel),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (t.art != null)
                                coil.compose.AsyncImage(
                                    coverModel(t.art),
                                    null,
                                    Modifier.fillMaxSize(),
                                )
                            else Icon(Icons.Outlined.MusicNote, null, tint = Ink)
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                t.artist + " · " + when {
                                    trackKey(t.source, t.remote) in cachedSpotify -> "Кэш Spotify"
                                    s.path == null -> "Нет файла"
                                    else -> clock(t.ms)
                                },
                                fontSize = 12.sp,
                                color = Ink,
                                maxLines = 1,
                            )
                        }
                        Btn(
                            if (t.liked) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder,
                            "Лайк",
                            if (t.liked) Red else Ink,
                        ) {
                            vm.task {
                                vm.repo.like(t)
                                schedule(vm.c)
                            }
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Btn(Icons.Outlined.MoreVert, "Действия") { vm.selected.value = s }
                            if (t.remote != null) ServiceBadge(t.source)
                        }
                    }
                }
        }
    }
    edit?.let { TrackEditor(vm, all, it) { edit = null } }
}

@Composable
fun TrackEditor(vm: Model, all: List<Song>, original: Song, close: () -> Unit) {
    original.let { original ->
        val s = all.find { it.track.id == original.track.id } ?: original
        var t by remember { mutableStateOf(s.track) }
        var image by rememberSaveable(t.id) { mutableStateOf<android.net.Uri?>(null) }
        val pick = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
            if (uri != null) image = uri
        }
        var saving by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var name by remember { mutableStateOf("") }
        var confirm by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!saving) close() },
            title = { Text("Композиция") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    coil.compose.AsyncImage(image ?: t.art, "Обложка", Modifier.size(100.dp).clip(RoundedCornerShape(12.dp)))
                    TextButton({
                        pick.launch(androidx.activity.result.PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                    }, enabled = !saving) { Text("Обложка из галереи") }
                    if (image != null) TextButton({ image = null }, enabled = !saving) { Text("Отменить выбор") }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Text(
                        "BPM ${s.bpm?:"—"}  ·  Энергия ${s.energy?.let{(it*100).toInt()}?:"—"}  ·  Бас ${s.bass?.let{(it*100).toInt()}?:"—"}"
                    )
                    Text(
                        "Центр спектра · " +
                            (s.centroid?.let { "$it Гц" } ?: "—") +
                            "\nПреобладающий аккорд · " +
                            (s.tonal ?: "—"),
                        color = Ink,
                        fontSize = 13.sp,
                    )
                    if (s.path == null && s.track.remote == null) {
                        Text(
                            "Нужен ваш аудиофайл. XMP проверит название, артиста и длительность.",
                            color = Ink,
                        )
                        TextButton({
                            close()
                            vm.scanDevice()
                        }) {
                            Text("Найти на телефоне")
                        }
                    }
                    OutlinedTextField(
                        t.title,
                        { t = t.copy(title = it) },
                        label = { Text("Название") },
                    )
                    OutlinedTextField(
                        t.artist,
                        { t = t.copy(artist = it) },
                        label = { Text("Исполнитель") },
                    )
                    OutlinedTextField(
                        t.album,
                        { t = t.copy(album = it) },
                        label = { Text("Альбом") },
                    )
                    OutlinedTextField(name, { name = it }, label = { Text("Добавить в плейлист") })
                    OutlinedTextField(
                        t.genre.orEmpty(),
                        { t = t.copy(genre = it.takeIf { v -> v.isNotBlank() }) },
                        label = { Text("Жанр") },
                    )
                    OutlinedTextField(
                        t.language.orEmpty(),
                        { t = t.copy(language = it.takeIf { v -> v.isNotBlank() }) },
                        label = { Text("Язык") },
                    )
                    OutlinedTextField(
                        t.mood?.toString().orEmpty(),
                        {
                            if (it.isEmpty() || it.toIntOrNull() in 0..100)
                                t = t.copy(mood = it.toIntOrNull())
                        },
                        label = { Text("Настроение 0–100") },
                    )
                    OutlinedTextField(
                        t.popularity?.toString().orEmpty(),
                        {
                            if (it.isEmpty() || it.toIntOrNull() in 0..100)
                                t = t.copy(popularity = it.toIntOrNull())
                        },
                        label = { Text("Популярность 0–100") },
                    )
                    TextButton({
                        t =
                            t.copy(
                                vocals =
                                    when (t.vocals) {
                                        null -> "Вокал"
                                        "Вокал" -> "Инструментал"
                                        else -> null
                                    }
                            )
                    }) {
                        Text("Тип · " + (t.vocals ?: "Неизвестно"))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(t.banned, { t = t.copy(banned = it) })
                        Text("Исключить из волны")
                    }
                    if (s.path != null && !s.path.startsWith("content:"))
                        TextButton({
                            if (confirm) {
                                vm.delete(s)
                                close()
                            } else confirm = true
                        }) {
                            Text(if (confirm) "Подтвердить удаление копии" else "Удалить копию")
                        }
                }
            },
            confirmButton = {
                TextButton({
                    val edited = t
                    val selection = image
                    saving = true
                    vm.task {
                        try {
                            vm.repo.saveTrackEdit(edited, selection)
                            vm.repo.add(name.trim(), edited.id)
                            close()
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            error = "Не удалось сохранить. Проверьте изображение и свободное место."
                        } finally {
                            saving = false
                        }
                    }
                }, enabled = !saving) {
                    Text("Сохранить")
                }
            },
            dismissButton = { TextButton({ close() }, enabled = !saving) { Text("Назад") } },
        )
    }
}

@Composable
fun Downloads(vm: Model, all: List<Song>, showHeading: Boolean = true) {
    val transfers by remember { vm.dao.transfers() }.collectAsStateWithLifecycle(emptyList())
    var input by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf("") }
    var sha by remember { mutableStateOf("") }
    if (showHeading) Text("Загрузки", fontWeight = FontWeight.Bold, fontSize = 20.sp)
    Text(
        "Скачивание треков подключённых сервисов и файлов по HTTPS. Spotify хранит аудио в своём зашифрованном кэше XMP.",
        color = Ink,
        fontSize = 13.sp,
    )
    OutlinedButton({ input = true }) { Text("+ Аудио по HTTPS") }
    if (input)
        AlertDialog(
            onDismissRequest = { input = false },
            title = { Text("Новая загрузка") },
            text = {
                Column {
                    OutlinedTextField(
                        url,
                        { url = it.trim() },
                        label = { Text("Прямая ссылка на файл") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        sha,
                        { sha = it.trim() },
                        label = { Text("SHA-256, если известна") },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    {
                        vm.addUrl(url, sha)
                        input = false
                        url = ""
                        sha = ""
                    },
                    enabled = url.isNotEmpty(),
                ) {
                    Text("В очередь")
                }
            },
            dismissButton = { TextButton({ input = false }) { Text("Отмена") } },
        )
    // Подписи считаются один раз на изменение списка, а не на каждую рекомпозицию строки.
    // Задачи подкастов управляются на вкладке «Радио», здесь их не показываем.
    val libraryTransfers = remember(transfers) { transfers.filterNot { it.id.startsWith("stream-podcast-") } }
    val names =
        remember(libraryTransfers, all) {
            libraryTransfers.associate { d ->
                val parsed = parseTrackKey(d.id)
                d.id to
                    if (parsed != null) {
                        val (src, remote) = parsed
                        all.find { it.track.remote == remote && it.track.source == src }
                            ?.track
                            ?.let { "♥ ${it.artist} — ${it.title}" }
                            ?: "Трек ${Sources.title(src)}"
                    } else ""
            }
        }
    val failed = libraryTransfers.filter { it.failed }
    if (failed.size > 1)
        TextButton(onClick = { vm.retryFailedDownloads(failed) }) {
            Text("Повторить неудачные загрузки (${failed.size})", color = Red)
        }
    var limit by remember { mutableIntStateOf(40) }
    val shown = libraryTransfers.take(limit)
    shown.forEach { d ->
        val name = names[d.id]?.ifEmpty { "Файл" } ?: "Файл"
        Row(
            Modifier.fillMaxWidth().padding(vertical = 3.dp).pane().padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${d.state} · ${d.done/1024} КБ", color = Ink, fontSize = 12.sp)
                if (d.failed && d.id.startsWith("yt-"))
                    TextButton(onClick = { vm.youtubePage.value = d.id.removePrefix("yt-") }) {
                        Text("Веб-плеер YouTube Music", color = Red, fontSize = 12.sp)
                    }
            }
            if (d.state !in setOf("Готово", SPOTIFY_CACHED)) {
                if (d.state == "Пауза" || d.failed)
                    Btn(Icons.Outlined.PlayArrow, "Продолжить") { vm.transferAction(d, "start") }
                else Btn(Icons.Outlined.Pause, "Пауза") { vm.transferAction(d, "pause") }
            }
            Btn(Icons.Outlined.Close, "Убрать из очереди") { vm.transferAction(d, "remove") }
        }
    }
    if (libraryTransfers.size > shown.size)
        TextButton(onClick = { limit += 40 }) {
            Text("Показать ещё ${minOf(40, libraryTransfers.size - shown.size)}", color = Red)
        }
}

@Composable
fun LibraryDots(modifier: Modifier) {
    Canvas(modifier) {
        for (i in 0..29) for (j in 0..11) {
            val x = size.width * .6f + i * size.width / 60f
            val y = size.height * .12f + j * size.height / 26f
            val fade = (1f - kotlin.math.abs(i - j * 2f - 6f) / 18f).coerceIn(0f, 1f)
            if (fade > 0) drawCircle((if (i > 16) Red else androidx.compose.ui.graphics.Color.White).copy(alpha = fade * .25f), 1.2.dp.toPx(), androidx.compose.ui.geometry.Offset(x, y))
        }
    }
}

@Composable
fun DotLibraryTitle(modifier: Modifier = Modifier) {
    val glyphs = remember { listOf(
        "10001/11011/10101/10101/10001/10001/10001", "11111/10000/10000/11110/10000/10000/11111",
        "01110/01010/01010/01010/10001/11111/10001", "10001/10011/10101/10101/11001/10001/10001",
        "01110/10001/10001/11111/10001/10001/10001", "11111/00100/00100/00100/00100/00100/00100",
        "11111/10000/10000/11110/10000/10000/11111", "10001/10010/10100/11000/10100/10010/10001",
        "01110/10001/10001/11111/10001/10001/10001").map { it.split('/') } }
    Canvas(modifier.height(32.dp).aspectRatio(53f / 7f)) {
        val pitch = minOf(size.width / 53f, size.height / 7f)
        glyphs.forEachIndexed { i, rows -> rows.forEachIndexed { y, row -> row.forEachIndexed { x, dot ->
            if (dot == '1') drawCircle(androidx.compose.ui.graphics.Color.White, pitch * .32f, androidx.compose.ui.geometry.Offset((i*6+x+.5f)*pitch,(y+.5f)*pitch))
        } } }
    }
}

private suspend fun Repository.saveTrackEdit(edited: Track, image: android.net.Uri?) = withContext(Dispatchers.IO) {
    val dest = image?.let { java.io.File(dir, "custom-${java.util.UUID.randomUUID()}.jpg") }
    var old: String? = null
    try {
        if (dest != null) {
            val result = coil.Coil.imageLoader(context).execute(
                coil.request.ImageRequest.Builder(context).data(image).allowHardware(false)
                    .size(1400).build()
            ) as coil.request.SuccessResult
            val bitmap = result.drawable.toBitmap()
            dest.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 94, it)) }
        }
        db.withTransaction {
            val current = checkNotNull(dao.find(edited.id))
            old = current.art
            dao.put(current.copy(title = edited.title, artist = edited.artist, album = edited.album,
                genre = edited.genre, language = edited.language, mood = edited.mood,
                popularity = edited.popularity, vocals = edited.vocals, banned = edited.banned,
                art = dest?.path ?: current.art))
        }
    } catch (e: Exception) {
        if (e !is kotlinx.coroutines.CancellationException) dest?.delete()
        throw e
    }
    if (dest != null) old?.let { java.io.File(it) }
        ?.takeIf { it.parentFile == dir && it.name.matches(Regex("custom-[a-f0-9-]{36}[.]jpg")) }?.delete()
}
