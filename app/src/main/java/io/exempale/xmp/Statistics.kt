package io.exempale.xmp

import androidx.core.graphics.createBitmap

import androidx.compose.material.icons.automirrored.outlined.ArrowBack

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.serialization.*
import kotlinx.serialization.json.Json
import io.exempale.provider.Sources

private fun PlaybackHistory.dateTime() =
    Instant.ofEpochMilli(started ?: at).atZone(ZoneId.systemDefault())

private fun PlaybackHistory.trackKey(): String {
    val parsed = parseTrackKey(id)
    val remote = remoteId ?: parsed?.second
    return when {
        remote == null -> id
        parsed != null -> trackKey(parsed.first, remote) ?: id
        // Локальные треки Яндекса: удалённый id числовой, группируем как потоковые yd-….
        remote.matches(Regex("[0-9]+")) -> "yd-$remote"
        else -> "u-$remote"
    }
}

private fun PlaybackHistory.label() =
    listOfNotNull(title, artist).joinToString(" · ").ifEmpty { id }

private fun durationText(ms: Long): String =
    when {
        ms >= 3600000 -> "${ms/3600000} ч ${ms/60000%60} мин"
        ms >= 60000 -> "${ms/60000} мин ${ms/1000%60} с"
        else -> "${ms/1000} с"
    }

private fun percent(n: Int, d: Int) = if (d == 0) "—" else "${(100.0*n/d).roundToInt()}%"

private fun List<PlaybackHistory>.top(key: (PlaybackHistory) -> String?) =
    mapNotNull(key)
        .filter { it.isNotBlank() }
        .groupingBy { it }
        .eachCount()
        .entries
        .sortedByDescending { it.value }
        .take(10)

private fun List<PlaybackHistory>.timeBy(key: (PlaybackHistory) -> String) =
    groupingBy(key).fold(0L) { acc, row -> acc + row.heard }

private class Report(
    val all: List<PlaybackHistory>,
    val from: LocalDate?,
    val until: LocalDate,
    val songs: List<Song>,
) {
    val rows =
        all.filter {
            val d = it.dateTime().toLocalDate()
            (from == null || d >= from) && d <= until
        }
    val wave = rows.filter { it.source == "Волна" }
    val total = rows.sumOf { it.heard }
    val tracks = rows.top { it.label() }
    val artists = rows.top { it.artist }
    val genres = rows.top { it.genre }
    val days =
        rows
            .groupBy { it.dateTime().toLocalDate() }
            .mapValues { it.value.sumOf { row -> row.heard } }
    val first = from ?: days.keys.minOrNull() ?: until
    val dayCount = (until.toEpochDay() - first.toEpochDay() + 1).coerceAtLeast(1)
    val streak =
        generateSequence(if (until in days) until else until.minusDays(1)) { it.minusDays(1) }
            .takeWhile { it in days }
            .count()
    val firstArtists =
        all.filter { !it.artist.isNullOrBlank() }.distinctBy { it.artist?.lowercase() }
    val firstTracks = all.distinctBy { it.trackKey() }
    private val waveSet = wave.toHashSet()
    val waveArtists = firstArtists.filter { it.source == "Волна" && it in waveSet }
    val waveTracks = firstTracks.count { it.source == "Волна" && it in waveSet }
    val weekdays =
        rows.timeBy {
            it.dateTime()
                .dayOfWeek
                .getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.forLanguageTag("ru"))
        }
    val hours = rows.timeBy { "%02d".format(it.dateTime().hour) }
    val bestArtist = artists.firstOrNull()?.key
    val artistTime =
        rows.filter { it.artist == bestArtist && bestArtist != null }.sumOf { it.heard }
    val repeat = rows.filter { it.repeated == true }.top { it.label() }.firstOrNull()
    val periods =
        listOf(
            days.mapKeys { it.key.toString() },
            rows.timeBy { it.dateTime().toLocalDate().with(DayOfWeek.MONDAY).toString() },
            rows.timeBy { YearMonth.from(it.dateTime()).toString() },
            (0..23).associate {
                val key = "%02d".format(it)
                key to (hours[key] ?: 0L)
            },
        )
}

@Composable
private fun PanelBlock(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().pane(22).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title, fontWeight = FontWeight.Bold, fontSize = 19.sp)
        content()
    }
}

@Composable
private fun Metric(label: String, value: Any?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(label, Modifier.weight(1f), fontSize = 13.sp, color = Ink)
        Text(
            value?.toString() ?: "—",
            Modifier.widthIn(max = 165.dp),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun Ranking(title: String, items: List<Map.Entry<String, Int>>) {
    PanelBlock(title) {
        if (items.isEmpty()) Text("Нет данных", color = Ink)
        items.forEachIndexed { index, item ->
            Metric("${index+1}   ${item.key}", item.value)
            Box(
                Modifier.fillMaxWidth(item.value.toFloat() / items.first().value)
                    .height(3.dp)
                    .background(Ruby, CircleShape)
            )
        }
    }
}

@Composable
private fun Timeline(report: Report) {
    var scale by remember { mutableIntStateOf(0) }
    var selected by remember(report.first, report.until, scale) { mutableStateOf<String?>(null) }
    PanelBlock("Ритм прослушиваний") {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            itemsIndexed(listOf("Дни", "Недели", "Месяцы", "Часы")) { i, text ->
                FilterChip(scale == i, { scale = i }, { Text(text) })
            }
        }
        val points = report.periods[scale].toSortedMap()
        val maximum = points.values.maxOrNull()?.coerceAtLeast(1) ?: 1L
        val current = selected ?: points.keys.lastOrNull()
        Metric(current ?: "Нет данных", current?.let { points[it] }?.let(::durationText))
        LazyRow(
            Modifier.height(116.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            items(points.entries.toList()) { e ->
                Column(
                    Modifier.width(27.dp).fillMaxHeight().clickable { selected = e.key },
                    verticalArrangement = Arrangement.Bottom,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.width(15.dp)
                            .height((3 + 85f * e.value / maximum).dp)
                            .background(
                                if (current == e.key) Color.White
                                else if (e.value == 0L) Line else Ruby,
                                CircleShape,
                            )
                    )
                    Text(e.key.takeLast(2), fontSize = 10.sp, color = Ink)
                }
            }
        }
        Metric("День недели", report.weekdays.maxByOrNull { it.value }?.key)
        Metric("Самый активный час", report.hours.maxByOrNull { it.value }?.let { it.key + ":00" })
    }
    PanelBlock("Календарь активности") {
        var day by remember(report.first, report.until) { mutableStateOf(report.until) }
        val peak = report.days.values.maxOrNull()?.coerceAtLeast(1) ?: 1L
        val monday = report.until.with(DayOfWeek.MONDAY)
        val weeks =
            maxOf(
                1,
                ((monday.toEpochDay() - report.first.with(DayOfWeek.MONDAY).toEpochDay()) / 7 + 1)
                    .toInt(),
            )
        LazyRow(reverseLayout = true, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            items(weeks) { index ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    repeat(7) { weekday ->
                        val date = monday.minusWeeks(index.toLong()).plusDays(weekday.toLong())
                        val value = report.days[date] ?: 0L
                        val color =
                            when {
                                date > report.until || date < report.first -> Color.Transparent
                                value == 0L -> Line
                                else -> Red.copy(alpha = .22f + .78f * sqrt(value.toFloat() / peak))
                            }
                        Box(
                            Modifier.size(13.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(color)
                                .border(
                                    1.dp,
                                    if (day == date) Color.White else Color.Transparent,
                                    RoundedCornerShape(3.dp),
                                )
                                .clickable(enabled = date in report.first..report.until) {
                                    day = date
                                }
                        )
                    }
                }
            }
        }
        Metric(day.toString(), report.days[day]?.let(::durationText))
    }
}

@Composable
fun Statistics(vm: Model, all: List<Song>, close: () -> Unit) {
    val events by remember { vm.dao.history() }.collectAsStateWithLifecycle(emptyList())
    var period by remember { mutableIntStateOf(0) }
    var section by remember { mutableIntStateOf(0) }
    var reset by remember { mutableStateOf(false) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60000)
            today = LocalDate.now()
        }
    }
    val ranges =
        listOf("Всё время", "Сегодня", "7 дней", "Месяц", "Год", "Итоги месяца", "Итоги года")
    val from =
        when (period) {
            1 -> today
            2 -> today.minusDays(6)
            3 -> today.withDayOfMonth(1)
            4 -> today.withDayOfYear(1)
            5 -> today.minusMonths(1).withDayOfMonth(1)
            6 -> today.minusYears(1).withDayOfYear(1)
            else -> null
        }
    val until =
        when (period) {
            5 -> today.withDayOfMonth(1).minusDays(1)
            6 -> today.withDayOfYear(1).minusDays(1)
            else -> today
        }
    val report by
        produceState<Report?>(null, events, all, from, until) {
            value =
                withContext(Dispatchers.Default) {
                    val byId = all.associateBy { it.track.id }
                    val byRemote =
                        all.mapNotNull { s ->
                            s.track.remote?.let { remote -> trackKey(s.track.source, remote) to s }
                        }.toMap()
                    Report(
                        events.map { e ->
                            val t = (byId[e.id] ?: byRemote[e.id])?.track
                            e.copy(
                                title = e.title ?: t?.title,
                                artist = e.artist ?: t?.artist,
                                genre = e.genre ?: t?.genre,
                                remoteId = e.remoteId ?: t?.remote,
                            )
                        },
                        from,
                        until,
                        all,
                    )
                }
        }
    val firstAdded by
        produceState<String?>(null, all.size) { value = vm.dao.pref("firstAdded")?.value }
    val data = report ?: return
    val card =
        rememberLauncherForActivityResult(CreateDocument("image/png")) { uri ->
            if (uri != null)
                vm.task {
                    withContext(Dispatchers.IO) { saveCard(vm, uri, data) }
                    vm.notice.value = "Карточка сохранена"
                }
        }
    val save =
        rememberLauncherForActivityResult(CreateDocument("application/json")) { uri ->
            if (uri != null)
                vm.task {
                    withContext(Dispatchers.IO) {
                        requireNotNull(vm.c.contentResolver.openOutputStream(uri, "wt"))
                            .bufferedWriter()
                            .use { it.write(Json.encodeToString(data.all)) }
                    }
                    vm.notice.value = "История сохранена"
                }
        }
    val restore =
        rememberLauncherForActivityResult(OpenDocument()) { uri ->
            if (uri != null)
                vm.task {
                    withContext(Dispatchers.IO) {
                        val rows =
                            requireNotNull(vm.c.contentResolver.openInputStream(uri))
                                .bufferedReader()
                                .use { Json.decodeFromString<List<PlaybackHistory>>(it.readText()) }
                        require(
                            rows.all {
                                it.heard >= 0 &&
                                    it.at > 0 &&
                                    it.at <= System.currentTimeMillis() &&
                                    it.id.isNotBlank()
                            }
                        )
                        vm.repo.db.withTransaction { vm.dao.restoreHistory(rows) }
                    }
                    vm.notice.value = "История восстановлена"
                }
        }
    val list = rememberLazyListState()
    LaunchedEffect(section, period) { list.scrollToItem(0) }
    Column(Modifier.fillMaxSize().padding(horizontal = 17.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Btn(Icons.AutoMirrored.Outlined.ArrowBack, "Назад", action = close)
            Text("Статистика", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 25.sp)
            Btn(Icons.Outlined.IosShare, "Сохранить карточку", Red) {
                card.launch("XMP-$until.png")
            }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            itemsIndexed(ranges) { i, label ->
                FilterChip(i == period, { period = i }, { Text(label) })
            }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            itemsIndexed(listOf("Обзор", "Топы", "Волна", "Активность", "История", "Данные")) {
                i,
                label ->
                TextButton({ section = i }) { Text(label, color = if (section == i) Red else Ink) }
            }
        }
        LazyColumn(
            Modifier.weight(1f),
            state = list,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 32.dp),
        ) {
            if (section == 0) {
                item {
                    Box(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(26.dp))
                            .background(
                                Brush.linearGradient(listOf(Color(0xff631021), Color(0xff180a12)))
                            )
                    ) {
                        LibraryDots(Modifier.matchParentSize())
                        Column(
                            Modifier.padding(21.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Logo()
                            Text(
                                if (data.rows.isEmpty()) "Нет данных" else durationText(data.total),
                                fontSize = 32.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                "${data.first}  —  ${data.until}",
                                fontSize = 12.sp,
                                color = Color.LightGray,
                            )
                            if (data.bestArtist != null)
                                Text("На первом месте · " + data.bestArtist)
                        }
                    }
                }
                item {
                    PanelBlock("Прослушивания") {
                        Metric("Всего", data.rows.size)
                        Metric("Разных треков", data.rows.distinctBy { it.trackKey() }.size)
                        Metric("Исполнителей", data.rows.mapNotNull { it.artist }.distinct().size)
                        Metric(
                            "В среднем за день",
                            if (data.rows.isEmpty()) null
                            else durationText(data.total / data.dayCount),
                        )
                        Metric("Дней подряд", data.streak)
                        Metric(
                            "Дослушано",
                            data.rows
                                .filter { it.completed != null }
                                .takeIf { it.isNotEmpty() }
                                ?.count { it.completed == true },
                        )
                    }
                }
                item {
                    PanelBlock("Медиатека сейчас") {
                        Metric("Композиций", all.size)
                        Metric("Нравится", all.count { it.track.liked })
                    }
                }
                item {
                    PanelBlock("Рекорды за всё время") {
                        Metric("Первое прослушивание", data.all.firstOrNull()?.label())
                        Metric("Первый известный добавленный трек", firstAdded)
                        Metric(
                            "Первое открытие волны",
                            data.firstArtists.firstOrNull { it.source == "Волна" }?.artist,
                        )
                        Metric("Чаще всего звучал", data.all.top { it.label() }.firstOrNull()?.key)
                        val favorite = data.all.top { it.artist }.firstOrNull()?.key
                        if (favorite != null)
                            Metric(
                                favorite,
                                "%.2f ч"
                                    .format(
                                        data.all
                                            .filter { it.artist == favorite }
                                            .sumOf { it.heard } / 3600000.0
                                    ),
                            )
                    }
                }
                item {
                    Button({ card.launch("XMP-$until.png") }, Modifier.fillMaxWidth()) {
                        Text("Сохранить карточку итогов")
                    }
                }
            }
            if (section == 1) {
                item { Ranking("Топ треков", data.tracks) }
                item { Ranking("Исполнители", data.artists) }
                item { Ranking("Жанры", data.genres) }
                item {
                    PanelBlock("На повторе") {
                        Metric(data.repeat?.key ?: "Нет данных", data.repeat?.value)
                    }
                }
            }
            if (section == 2)
                item {
                    PanelBlock("Моя волна") {
                        val w = data.wave
                        val done = w.filter { it.finished == true }
                        Metric("Время", durationText(w.sumOf { it.heard }))
                        Metric("Рекомендаций запущено", w.size)
                        Metric("Новые исполнители", data.waveArtists.size)
                        Metric("Новые треки", data.waveTracks)
                        val hearts = w.count { it.liked == true }
                        Metric("Лайки", hearts)
                        Metric("Понравилось", percent(hearts, w.size))
                        Metric("Пропущено", percent(done.count { it.skipped }, done.size))
                        Metric("Дослушано", percent(done.count { it.completed == true }, done.size))
                        Metric(
                            "Онлайн / офлайн",
                            w.count { it.online == true }.toString() +
                                " / " +
                                w.count { it.online == false },
                        )
                        Metric("Частый профиль", w.top { it.profile }.firstOrNull()?.key)
                        Text(
                            "Открытия считаются по первому появлению в истории XMP.",
                            color = Ink,
                            fontSize = 12.sp,
                        )
                    }
                }
            if (section == 3) item { Timeline(data) }
            if (section == 4) {
                if (data.rows.isEmpty()) item { Text("Пока нет прослушиваний", color = Ink) }
                items(data.rows.asReversed(), key = { it.key }) { row ->
                    Column(Modifier.fillMaxWidth().pane().padding(13.dp)) {
                        Text(row.label(), fontWeight = FontWeight.SemiBold)
                        Text(
                            row.dateTime().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")) +
                                " · " +
                                durationText(row.heard) +
                                " · " +
                                (row.source ?: "—"),
                            color = Ink,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
            if (section == 5)
                item {
                    PanelBlock("История XMP") {
                        Text(
                            "Копия содержит всю историю. При восстановлении совпадающие записи пропускаются.",
                            color = Ink,
                        )
                        OutlinedButton({ save.launch("XMP-history.json") }) {
                            Text("Сохранить историю")
                        }
                        OutlinedButton({ restore.launch(arrayOf("application/json")) }) {
                            Text("Восстановить историю")
                        }
                        TextButton({ reset = true }) { Text("Сбросить статистику", color = Red) }
                    }
                }
            if (data.rows.any { it.started == null })
                item {
                    Text(
                        "У старых записей известны время фиксации и длительность. Подробные показатели доступны с версии 0.17.",
                        color = Ink,
                        fontSize = 12.sp,
                    )
                }
        }
    }
    if (reset)
        AlertDialog(
            onDismissRequest = { reset = false },
            title = { Text("Удалить всю историю?") },
            text = { Text("Статистика и история прослушиваний будут удалены за все периоды.") },
            confirmButton = {
                TextButton({
                    reset = false
                    vm.task { Audio.engine?.resetListening() ?: vm.dao.resetHistory() }
                }) {
                    Text("Удалить")
                }
            },
            dismissButton = { TextButton({ reset = false }) { Text("Отмена") } },
        )
}

private fun saveCard(vm: Model, uri: Uri, data: Report) {
    val bitmap =
        createBitmap(1080, 1350)
    val canvas = android.graphics.Canvas(bitmap)
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    canvas.drawColor(0xff0a090c.toInt())
    paint.color = 0xffff2941.toInt()
    for (i in 0..95) for (j in 0..15) canvas.drawCircle(
        12f * i,
        460f + 12 * j + 92 * sin(i * .074f + j * .08f),
        3f,
        paint,
    )
    fun line(text: String, y: Float, size: Float, color: Int = -1) {
        paint.color = color
        paint.textSize = size
        paint.isFakeBoldText = true
        while (paint.measureText(text) > 930 && paint.textSize > 22) paint.textSize -= 2
        canvas.drawText(
            android.text.TextUtils.ellipsize(
                    text,
                    android.text.TextPaint(paint),
                    930f,
                    android.text.TextUtils.TruncateAt.END,
                )
                .toString(),
            70f,
            y,
            paint,
        )
    }
    line("XMP.", 130f, 70f)
    line("${data.first}  /  ${data.until}", 205f, 34f, 0xffbbbbbb.toInt())
    line(durationText(data.total), 365f, 106f)
    line("Главный исполнитель", 825f, 38f, 0xffff2941.toInt())
    line(data.bestArtist ?: "—", 910f, 72f)
    line("На первом месте", 1040f, 38f, 0xffff2941.toInt())
    line(data.tracks.firstOrNull()?.key ?: "—", 1120f, 55f)
    line("Прослушиваний · ${data.rows.size}", 1260f, 42f)
    requireNotNull(vm.c.contentResolver.openOutputStream(uri, "wt")).use {
        check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
    }
    bitmap.recycle()
}
