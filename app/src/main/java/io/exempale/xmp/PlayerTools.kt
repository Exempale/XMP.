package io.exempale.xmp

import androidx.core.net.toUri

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.media3.common.Player
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlinx.coroutines.*
import org.json.JSONArray

private var reverseTarget: String? = null

fun Player.stepTrack(forward: Boolean) {
    val index = if (forward) nextMediaItemIndex else previousMediaItemIndex
    if (index !in 0 until mediaItemCount) return
    reverseTarget = if (forward) null else getMediaItemAt(index).mediaId
    seekToDefaultPosition(index)
}

@Composable
fun TrackTransition(track: Track?, modifier: Modifier, content: @Composable (Track?) -> Unit) {
    AnimatedContent(
        track,
        modifier.clip(RectangleShape),
        contentKey = { it?.id },
        transitionSpec = {
            val direction = if (targetState?.id == reverseTarget) -1 else 1
            (slideInHorizontally(tween(240)) { direction * it / 4 } + fadeIn(tween(190)))
                .togetherWith(
                    slideOutHorizontally(tween(160)) { -direction * it / 4 } + fadeOut(tween(130))
                )
        },
        label = "Track",
    ) {
        content(it)
    }
}

private fun lyricsKey(t: Track): String {
    val identity = if (t.id.startsWith("stream-"))
        listOf(t.id, t.artist, t.title).joinToString("\u0000")
    else trackKey(t.source, t.remote) ?: t.id
    return digest(identity.toByteArray())
}

private fun customLyrics(context: android.content.Context, t: Track) =
    java.io.File(context.filesDir, "lyrics/" + lyricsKey(t) + ".user")

private val cache = android.util.LruCache<String, List<Verse>>(30)

internal val autoLyricsKey = booleanPreferencesKey("autoLyrics")
internal val voiceLyricsKey = booleanPreferencesKey("voiceLyrics")

internal fun loadWords(context: android.content.Context, t: Track, query: Track? = null): List<Verse> {
    val refresh = query != null
    val custom = customLyrics(context, t)
    if (custom.isFile) return parseLyrics(custom.readText())
    val key = lyricsKey(t)
    if (!refresh) cache.get(key)?.let {
        return it
    }
    val folder = java.io.File(context.filesDir, "lyrics").apply { mkdirs() }
    val file = java.io.File(folder, key)
    val json = kotlinx.serialization.json.Json
    val format = kotlinx.serialization.builtins.ListSerializer(Verse.serializer())
    if (!refresh && file.isFile)
        runCatching { json.decodeFromString(format, file.readText()) }
            .getOrNull()
            ?.let {
                cache.put(key, it)
                return it
            }
    val lines = fetchWords(query ?: t)
    if (lines.isNotEmpty()) {
        val temp = java.io.File.createTempFile("lrc", ".tmp", folder)
        try {
            temp.writeText(json.encodeToString(format, lines))
            check(temp.renameTo(file))
        } finally {
            temp.delete()
        }
        cache.put(key, lines)
    }
    return lines
}

fun keepLyrics(context: android.content.Context, track: Track) {
    try {
        loadWords(context, track)
    } catch (e: Exception) {
        android.util.Log.w("XMP.Lyrics", "Lyrics cache unavailable: " + e.javaClass.simpleName)
    }
}

private fun fetchWords(t: Track): List<Verse> {
    val queries = listOf(
        t.artist to t.title,
        lyricArtist(t.artist) to lyricTitle(t.title),
        "" to lyricTitle(t.title),
    ).distinct()
    for ((artist, title) in queries) {
        if (title.isBlank() || title.damagedText()) continue
        val verses = requestLyrics(t, artist, title)
        if (verses.isNotEmpty()) return verses
    }
    return emptyList()
}

private fun requestLyrics(t: Track, artist: String, title: String): List<Verse> {
    val url =
        "https://lrclib.net/api/search".toUri()
            .buildUpon()
            .apply { if (artist.isNotBlank()) appendQueryParameter("artist_name", artist) }
            .appendQueryParameter("track_name", title)
            .build()
            .toString()
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 4500
    connection.readTimeout = 6500
    connection.setRequestProperty("User-Agent", "XMP/" + BuildConfig.VERSION_NAME + " Android")
    val rows =
        try {
            if (connection.responseCode == 404) return emptyList()
            JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    val matches =
        (0 until rows.length())
            .map { rows.getJSONObject(it) }
            .filter {
                t.lyricMatch(it.optString("trackName"), it.optString("artistName"),
                    (it.optDouble("duration", 0.0) * 1000).toLong())
            }
            .sortedBy { abs(it.optDouble("duration") * 1000 - t.ms) }
    var plain = ""
    for (row in matches) {
        if (plain.isBlank() && !row.isNull("plainLyrics")) plain = row.optString("plainLyrics")
        if (row.isNull("syncedLyrics")) continue
        val verses = parseLyrics(row.getString("syncedLyrics"))
        if (plain.isBlank()) plain = verses.joinToString("\n") { it.words }
        if (
                t.ms <= 0 ||
                abs(row.optDouble("duration", 0.0) * 1000 - t.ms) > 3500
        )
            continue
        if (verses.firstOrNull()?.time != null) return verses
    }
    return plain.lines().filter { it.isNotBlank() }.map { Verse(null, it) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerTools(
    vm: Model,
    sheet: Int,
    label: String,
    track: Track?,
    player: Player,
    pos: Long,
    close: () -> Unit,
) {
    val engine = Audio.engine
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = Color(0xff111113),
        contentColor = Color.White,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp).padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(label, fontWeight = FontWeight.Bold, fontSize = 26.sp)
            if (track != null)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Art(track, Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)))
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(
                            track.title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(track.artist, color = Ink, maxLines = 1)
                    }
                }
            when (sheet) {
                3 -> QueuePanel(vm, player)
                0 ->
                    key(track?.id, track?.artist, track?.title) {
                        if (track != null)
                            Words(track.copy(ms = player.displayDuration(track.ms)), player, pos)
                    }
                1 -> {
                    val presets = remember(engine) { engine?.presets().orEmpty() }
                    var selected by remember { mutableIntStateOf(engine?.selectedPreset ?: -1) }
                    var failed by remember { mutableStateOf(false) }
                    if (presets.isEmpty() || failed)
                        Text("Эквалайзер недоступен для этого аудиовыхода", color = Ink)
                    if (presets.isNotEmpty())
                        LazyColumn(
                            Modifier.fillMaxWidth().heightIn(max = 360.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            itemsIndexed(listOf("Выкл") + presets) { i, name ->
                                val active = selected == i - 1
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(
                                            if (active) Color(0xff47151d) else Color(0xff202023)
                                        )
                                        .clickable {
                                            failed = engine?.preset(i - 1) != true
                                            if (!failed) selected = i - 1
                                        }
                                        .padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(name, Modifier.weight(1f), fontWeight = FontWeight.Medium)
                                    RadioButton(
                                        active,
                                        null,
                                        colors = RadioButtonDefaults.colors(selectedColor = Red),
                                    )
                                }
                            }
                        }
                }
                2 -> {
                    var until by remember { mutableLongStateOf(engine?.sleepUntil ?: 0L) }
                    var now by remember {
                        mutableLongStateOf(android.os.SystemClock.elapsedRealtime())
                    }
                    LaunchedEffect(until) {
                        while (now < until) {
                            now = android.os.SystemClock.elapsedRealtime()
                            delay(500)
                        }
                    }
                    val remaining = (until - now).coerceAtLeast(0)
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(24.dp))
                                .background(
                                    Brush.linearGradient(
                                        listOf(Color(0xff541522), Color(0xff211619))
                                    )
                                )
                                .padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (remaining > 0) clock(remaining + 999) else "Выключен",
                                fontSize = 32.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        listOf(5, 15, 30, 45, 60, 90).chunked(3).forEach { group ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                group.forEach { minutes ->
                                    FilledTonalButton(
                                        {
                                            now = android.os.SystemClock.elapsedRealtime()
                                            engine?.timer(minutes)
                                            until = engine?.sleepUntil ?: 0L
                                        },
                                        Modifier.weight(1f),
                                        contentPadding = PaddingValues(6.dp),
                                        colors =
                                            ButtonDefaults.filledTonalButtonColors(
                                                containerColor = Color(0xff29292d),
                                                contentColor = Color.White,
                                            ),
                                    ) {
                                        Text("$minutes мин")
                                    }
                                }
                            }
                        }
                        if (remaining > 0)
                            Button(
                                {
                                    engine?.timer(0)
                                    until = 0L
                                },
                                Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Ruby),
                            ) {
                                Text("Отменить таймер", color = Color.White)
                            }
                    }
                }
            }
        }
    }
}

@Composable
private fun Words(track: Track, player: Player, pos: Long) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var retry by remember { mutableIntStateOf(0) }
    var lines by remember { mutableStateOf<List<Verse>?>(null) }
    var error by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf(false) }
    var lookup by remember { mutableStateOf<Track?>(null) }
    if (edit) {
        var title by remember { mutableStateOf((lookup ?: track).title) }
        var artist by remember { mutableStateOf((lookup ?: track).artist) }
        AlertDialog(onDismissRequest = { edit = false },
            title = { Text("Поиск текста") },
            text = {
                Column {
                    OutlinedTextField(title, { title = it }, label = { Text("Название") }, singleLine = true)
                    OutlinedTextField(artist, { artist = it }, label = { Text("Исполнитель") }, singleLine = true)
                    Text("Теги трека останутся прежними", color = Ink, fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton({
                    lookup = track.copy(title = title.trim(), artist = artist.trim())
                    edit = false
                    retry++
                }, enabled = title.isNotBlank() && artist.isNotBlank()) { Text("Найти") }
            },
            dismissButton = { TextButton({ edit = false }) { Text("Отмена") } })
    }
    LaunchedEffect(track.id, track.ms, retry) {
        lines = null
        custom = withContext(Dispatchers.IO) { customLyrics(context, track).isFile }
        error = false
        try {
            val query = lookup
            val pending = Audio.engine?.lyrics?.existing(track.id)
            lines = if (retry == 0 && !custom && pending != null && !pending.isCancelled)
                try {
                    pending.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    withContext(Dispatchers.IO) { loadWords(context, track) }
                }
            else withContext(Dispatchers.IO) { loadWords(context, track, query) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = true
        }
    }
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf(false) }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val text = requireNotNull(context.contentResolver.openInputStream(uri)).use(::readLyricFile)
                    val target = customLyrics(context, track)
                    target.parentFile?.mkdirs()
                    val temp = java.io.File.createTempFile("lyrics", ".tmp", target.parentFile)
                    try {
                        temp.writeText(text)
                        check(temp.renameTo(target))
                    } finally {
                        temp.delete()
                    }
                }
                problem = false
                retry++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                problem = true
            }
        }
    }
    Row {
        TextButton({ picker.launch(arrayOf("*/*")) }) { Text("Открыть LRC / TXT") }
        if (!custom) TextButton({ edit = true }) { Text("Уточнить поиск") }
        if (custom) TextButton({
            if (customLyrics(context, track).delete()) retry++
        }) { Text("Вернуть автопоиск") }
    }
    if (problem) Text("Нужен текст UTF-8 или UTF-16 с BOM, до 1 МБ", color = Ink)
    val speech by voiceResult.collectAsStateWithLifecycle()
    val verses = lines
    when {
        error ->
            TextButton({ retry++ }) { Text("Не удалось загрузить текст · Повторить", color = Red) }
        verses == null -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = Red)
        verses.isEmpty() && speech.id == track.id && !speech.failed -> {
            Text("Whisper · распознавание на устройстве, возможны ошибки", color = Ink, fontSize = 12.sp)
            if (speech.text.isBlank()) Text("Слушаю вокал… Первые строки появятся по мере воспроизведения.", color = Ink)
            else Text(speech.text, Modifier.fillMaxWidth().heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState()), fontSize = 21.sp, fontFamily = labelFont)
        }
        verses.isEmpty() -> TextButton({ retry++ }) { Text("Текст пока недоступен · Повторить", color = Ink) }
        else -> {
            val state = rememberLazyListState()
            val synced = verses.first().time != null
            val active = verses.indexOfLast { it.time?.let { time -> time <= pos } == true }
            LaunchedEffect(active) {
                if (active >= 0)
                    state.animateScrollToItem(active, -state.layoutInfo.viewportSize.height / 3)
            }
            Text(
                (if (custom) "Мой файл" else "LRCLIB") +
                    if (synced) "  ·  Синхронный текст" else "  ·  Без синхронизации",
                fontSize = 12.sp,
                color = Ink,
            )
            LazyColumn(
                Modifier.fillMaxWidth().fillMaxHeight(.66f),
                state = state,
                contentPadding = PaddingValues(bottom = 120.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                itemsIndexed(verses) { i, line ->
                    val color by
                        animateColorAsState(
                            when {
                                i == active -> Red
                                !synced || i == active + 1 -> Color.White
                                else -> Color(0xff89898f)
                            },
                            tween(250),
                            label = "Line",
                        )
                    Text(
                        line.words,
                        Modifier.fillMaxWidth().clickable(
                            enabled = synced && player.isCurrentMediaItemSeekable
                        ) {
                            line.time?.let { player.seekTo(it) }
                        },
                        color = color,
                        fontFamily = labelFont,
                        fontSize = 24.sp,
                        lineHeight = 31.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@Composable
private fun QueuePanel(vm: Model, player: Player) {
    val config by vm.config.collectAsStateWithLifecycle()
    val key = booleanPreferencesKey("smartQueue")
    ProfileSwitch("Умная очередь", config[key] != false) { vm.setting(key.name, it) }
    var revision by remember(player) { mutableIntStateOf(0) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED)) revision++
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    val upcoming = remember(player, revision) {
        val timeline = player.currentTimeline
        buildList {
            var index = player.currentMediaItemIndex
            if (index in 0 until timeline.windowCount) {
                while (true) {
                    index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
                    if (index !in 0 until timeline.windowCount) break
                    add(index to player.getMediaItemAt(index))
                }
            }
        }
    }
    val hint = when {
        Audio.engine?.wave == true -> "Порядок определяет активная волна"
        player.shuffleModeEnabled || player.repeatMode != Player.REPEAT_MODE_OFF ->
            "Автоподбор приостановлен до отключения повтора и перемешивания"
        upcoming.isEmpty() -> "В очереди пока нет других треков"
        else -> "Далее · " + upcoming.size
    }
    Text(hint, color = Ink, fontSize = 13.sp)
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
        items(upcoming) { (index, item) ->
            Row(Modifier.fillMaxWidth().clickable {
                if (index < player.mediaItemCount && player.getMediaItemAt(index) == item) {
                    player.seekToDefaultPosition(index)
                    player.play()
                }
            }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.mediaMetadata.title?.toString().orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(item.mediaMetadata.artist?.toString().orEmpty(), color = Ink, fontSize = 13.sp, maxLines = 1)
                }
                if (item.isAutomatic()) Text("Подбор XMP", color = Red, fontSize = 12.sp)
            }
        }
    }
}
