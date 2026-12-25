@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.exempale.xmp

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import coil.compose.AsyncImage
import io.exempale.provider.Remote
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

private val radioClock = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())
private val localZone get() = ZoneId.systemDefault()
private val dayLabel = DateTimeFormatter.ofPattern("d MMM")

/** Окно суток на устройстве: московские дата/час запроса и точные границы мгновений. */
private fun dayWindow(day: java.time.LocalDate): Triple<String, java.time.Instant, java.time.Instant> {
    val start = day.atStartOfDay(localZone).toInstant()
    val m = start.atZone(MSK)
    return Triple(m.toLocalDate().toString(), start, start.plus(java.time.Duration.ofHours(24)))
}

private fun hourWindow(
    day: java.time.LocalDate,
    hour: Int,
): Triple<String, Int, Pair<java.time.Instant, java.time.Instant>> {
    val start = day.atTime(hour, 0).atZone(localZone).toInstant()
    val m = start.atZone(MSK)
    return Triple(m.toLocalDate().toString(), m.hour, start to start.plusSeconds(3600))
}

/** Часы эфира суток на устройстве: локальный час к числу треков. */
private suspend fun localBuckets(station: Broadcast, day: java.time.LocalDate): List<Pair<Int, Int>> {
    val (date, start, end) = dayWindow(day)
    val counts = mutableMapOf<Int, Int>()
    for ((h, count) in medvedHours(station, date)) {
        val at = java.time.LocalDate.parse(date).atTime(h, 0).atZone(MSK).toInstant()
        if (at >= start && at < end) counts.merge(at.atZone(localZone).hour, count, Int::plus)
    }
    return counts.entries.sortedBy { it.key }.map { it.key to it.value }
}

internal data class AirState(val song: AirSong? = null, val failed: Boolean = false)

@Composable
internal fun radioNow(station: Broadcast, enabled: Boolean): AirState {
    val owner = LocalLifecycleOwner.current
    var state by remember(station, enabled) { mutableStateOf(AirState()) }
    LaunchedEffect(station, enabled, owner) {
        if (enabled)
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    state =
                        try {
                            AirState(medved(station.nowPath).airSong())
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            AirState(failed = true)
                        }
                    delay(20000)
                }
            }
    }
    return state
}

@Composable
internal fun RadioScreen(
    vm: Model,
    player: Player?,
    id: String,
    playing: Boolean,
    podcasts: Boolean,
    air: AirState,
    station: Broadcast,
    select: (Broadcast?) -> Unit,
) {
    val now = air.song
    var history by remember { mutableStateOf<List<AirSong>?>(null) }
    var shows by remember { mutableStateOf<List<Episode>?>(null) }
    var error by remember(podcasts) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var lookup by remember { mutableStateOf<AirSong?>(null) }
    var episodeChoices by remember { mutableStateOf<List<Episode>?>(null) }
    var choices by remember { mutableStateOf<List<Remote>?>(null) }
    val library by vm.songs.collectAsState()
    val transfers by vm.transfers.collectAsState()
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, podcasts, retry, now.takeUnless { podcasts }) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                try {
                    if (podcasts) shows = medved("podcasts").shows()
                    else {

                        history = medved("${station.historyPath}&limit=51").airHistory(now)
                    }
                    error = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = true
                }
                if (!podcasts) delay(if (error) 20000 else 120000)
            } while (!podcasts)
        }
    }
    LaunchedEffect(lookup) {
        val song = lookup ?: return@LaunchedEffect
        try {
            vm.radioHistory(song) { episodeChoices = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            vm.notice.value = "Не удалось получить аудио MEDVED RADIO"
        } finally {
            if (lookup == song) lookup = null
        }
    }
    var archiveDay by remember { mutableStateOf<java.time.LocalDate?>(null) }
    var buckets by remember { mutableStateOf<List<Pair<Int, Int>>?>(null) }
    var archiveHour by remember { mutableStateOf<Int?>(null) }
    var archive by remember { mutableStateOf<List<AirSong>?>(null) }
    var archiveFailed by remember { mutableStateOf(false) }
    var archiveRetry by remember { mutableIntStateOf(0) }
    var picker by remember { mutableStateOf(false) }
    LaunchedEffect(archiveDay, archiveRetry) {
        val day = archiveDay ?: return@LaunchedEffect
        buckets = null
        archive = null
        archiveHour = null
        archiveFailed = false
        try {
            val list = localBuckets(station, day)
            buckets = list
            val limit =
                if (day == java.time.LocalDate.now(localZone)) java.time.LocalTime.now(localZone).hour + 1
                else 24
            archiveHour = list.lastOrNull { it.first < limit }?.first
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            archiveFailed = true
        }
    }
    LaunchedEffect(archiveDay, archiveHour, archiveRetry) {
        val day = archiveDay ?: return@LaunchedEffect
        val hour = archiveHour ?: return@LaunchedEffect
        archive = null
        archiveFailed = false
        try {
            val (d, h, window) = hourWindow(day, hour)
            archive =
                medvedDay(station, d, h).filter { s ->
                    s.at != null && s.at >= window.first && s.at < window.second
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            archiveFailed = true
        }
    }
    if (picker) {
        val state =
            androidx.compose.material3.rememberDatePickerState(
                initialSelectedDateMillis =
                    (archiveDay ?: java.time.LocalDate.now(localZone)).toEpochDay() * 86400000,
                selectableDates =
                    object : androidx.compose.material3.SelectableDates {
                        override fun isSelectableDate(utcTimeMillis: Long) =
                            utcTimeMillis <=
                                java.time.LocalDate.now(localZone).toEpochDay() * 86400000 +
                                    86399999
                    },
            )
        androidx.compose.material3.DatePickerDialog(
            onDismissRequest = { picker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        picker = false
                        state.selectedDateMillis?.let {
                            archiveDay =
                                java.time.Instant.ofEpochMilli(it).atZone(localZone).toLocalDate()
                        }
                    }
                ) { Text("Выбрать", color = Red) }
            },
            dismissButton = {
                TextButton(onClick = { picker = false }) { Text("Отмена", color = Ink) }
            },
        ) { androidx.compose.material3.DatePicker(state) }
    }
    episodeChoices?.let { episodes ->
        AlertDialog(
            onDismissRequest = { episodeChoices = null },
            containerColor = Panel,
            title = { Text("Выпуск за эту дату пока недоступен") },
            text = {
                LazyColumn {
                    items(episodes, key = { it.id }) { ep ->
                        RadioRow(ep.name, ep.date + "  ·  " + ep.length, ep.art, id == ep.id && playing, false) {
                            episodeChoices = null
                            if (id == ep.id) vm.toggle() else vm.radioPlay(ep)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { episodeChoices = null }) { Text("Закрыть", color = Red) }
            },
        )
    }
    choices?.let { rows ->
        AlertDialog(
            onDismissRequest = { choices = null },
            containerColor = Panel,
            title = { Text("Сохранить полную версию из Яндекс Музыки") },
            text = {
                if (rows.isEmpty()) Text("Совпадений нет")
                else
                    LazyColumn {
                        items(rows) { r ->
                            RadioRow(r.title, r.artist, r.cover, false, false) {
                                choices = null
                                vm.radioSave(r)
                            }
                        }
                    }
            },
            confirmButton = {
                TextButton(onClick = { choices = null }) { Text("Закрыть", color = Red) }
            },
        )
    }
    val active = shows?.find { it.id == id }
    key(podcasts) {
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 14.dp),
        ) {
            item {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Image(
                        painterResource(R.drawable.medved),
                        "XMP × MEDVED RADIO",
                        Modifier.widthIn(max = 430.dp)
                            .fillMaxWidth()
                            .aspectRatio(1.86f)
                            .clip(RoundedCornerShape(22.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
                Row(Modifier.fillMaxWidth().background(Panel, CircleShape).padding(4.dp)) {
                    listOf("Medved", "Zoomer 18+", "Подкасты").forEachIndexed { i, label ->
                        val choice = Broadcast.entries.getOrNull(i)
                        val selected = if (podcasts) choice == null else station == choice
                        Box(
                            Modifier.weight(1f)
                                .clip(CircleShape)
                                .background(if (selected) Red else Color.Transparent)
                                .clickable {
                                    lookup = null
                                    select(choice)
                                }
                                .height(42.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                label,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) Color.White else Ink,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
            if (!podcasts) {
                item {
                    Column(
                        Modifier.fillMaxWidth()
                            .background(Panel, RoundedCornerShape(22.dp))
                            .padding(14.dp)
                    ) {
                        Text(
                            "●   " + station.title.uppercase() + " · ЭФИР",
                            color = Red,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 2.sp,
                        )
                        RadioRow(
                            now?.title ?: station.title,
                            now?.artist ?: "Слушать онлайн",
                            now?.art,
                            id == station.mediaId && playing,
                            false,
                            favorite = now?.takeUnless { it.isShow }?.let { song -> { vm.radioLike(song) { choices = it } } },
                            liked = now?.let { vm.radioLiked(it, library) } == true,
                        ) {
                            lookup = null
                            if (id == station.mediaId && playing) vm.toggle() else vm.radioPlay(null, station)
                        }
                    }
                    if (air.failed)
                        Text("Название трека временно недоступно", color = Ink, fontSize = 12.sp)
                }
                item {
                    RadioHeading("История эфира")
                    Text(
                        "Любой день и час · Время на устройстве",
                        fontSize = 12.sp,
                        color = Ink,
                    )
                    Spacer(Modifier.height(10.dp))
                    val today = java.time.LocalDate.now(localZone)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DayChip("Сегодня", archiveDay == today) { archiveDay = today }
                        DayChip("Вчера", archiveDay == today.minusDays(1)) {
                            archiveDay = today.minusDays(1)
                        }
                        DayChip(
                            archiveDay?.takeUnless { it == today || it == today.minusDays(1) }
                                ?.format(dayLabel)
                                ?: "Выбрать дату",
                            archiveDay != null &&
                                archiveDay != today &&
                                archiveDay != today.minusDays(1),
                        ) { picker = true }
                    }
                }
                if (archiveDay != null && buckets == null && !archiveFailed)
                    item {
                        LinearProgressIndicator(
                            Modifier.fillMaxWidth().padding(vertical = 16.dp),
                            color = Red,
                        )
                    }
                buckets
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { hours ->
                        item {
                            LazyRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                items(hours) { (hour, count) ->
                                    DayChip(
                                        "%02d:00".format(hour),
                                        archiveHour == hour,
                                        enabled = count > 0,
                                    ) { archiveHour = hour }
                                }
                            }
                        }
                    }
                if (archiveDay != null && archiveHour != null && archive == null && !archiveFailed)
                    item {
                        LinearProgressIndicator(
                            Modifier.fillMaxWidth().padding(vertical = 16.dp),
                            color = Red,
                        )
                    }
                if (archiveFailed)
                    item {
                        Text(
                            "Не удалось загрузить · Повторить",
                            Modifier.clickable { archiveRetry++ }.padding(vertical = 12.dp),
                            color = Red,
                        )
                    }
                if (archiveHour != null && archive?.isEmpty() == true)
                    item {
                        Text(
                            "В этот час эфир молчал",
                            Modifier.padding(vertical = 12.dp),
                            color = Ink,
                        )
                    }
                items(archive.orEmpty()) { song ->
                    RadioRow(
                        song.title,
                        listOfNotNull(song.at?.let { radioClock.format(it) }, song.artist)
                            .joinToString("  ·  "),
                        song.art,
                        id == "stream-medved-track-${song.stationId}" && playing,
                        lookup == song,
                        favorite = if (song.isShow) null else ({ vm.radioLike(song) { choices = it } }),
                        liked = vm.radioLiked(song, library),
                    ) {
                        if (id == "stream-medved-track-${song.stationId}") vm.toggle() else lookup = song
                    }
                }
                item {
                    RadioHeading("Звучало недавно")
                    Text(
                        "Время на устройстве · Демо с MEDVED RADIO",
                        fontSize = 12.sp,
                        color = Ink,
                    )
                }
            } else if (active != null && player != null) {
                item { EpisodeControls(active, player, playing) { vm.toggle() } }
            }
            if (error)
                item {
                    Text(
                        "Не удалось обновить · Повторить",
                        Modifier.clickable { retry++ }.padding(vertical = 16.dp),
                        color = Red,
                    )
                }
            val data = if (podcasts) shows else history
            if (data == null && !error)
                item {
                    LinearProgressIndicator(
                        Modifier.fillMaxWidth().padding(vertical = 16.dp),
                        color = Red,
                    )
                }
            if (data?.isEmpty() == true)
                item { Text("Пока нет записей", Modifier.padding(vertical = 16.dp), color = Ink) }
            if (!podcasts) {
                items(history.orEmpty()) { song ->
                    RadioRow(
                        song.title,
                        listOfNotNull(song.at?.let { radioClock.format(it) }, song.artist)
                            .joinToString("  ·  "),
                        song.art,
                        id == "stream-medved-track-${song.stationId}" && playing,
                        lookup == song,
                        favorite = if (song.isShow) null else ({ vm.radioLike(song) { choices = it } }),
                        liked = vm.radioLiked(song, library),
                    ) {
                        if (id == "stream-medved-track-${song.stationId}") vm.toggle() else lookup = song
                    }
                }
            } else {
                shows
                    .orEmpty()
                    .groupBy { it.show }
                    .forEach { (show, episodes) ->
                        item { RadioHeading(show) }
                        items(episodes, key = { it.id }) { ep ->
                            Column {
                                val task = transfers.find { it.id == ep.id }
                                val downloaded =
                                    remember(ep.id, task?.state) { vm.podcastLocal(ep) != null }
                                RadioRow(
                                    ep.name,
                                    ep.date + "  ·  " + ep.length,
                                    ep.art,
                                    id == ep.id && playing,
                                    false,
                                    extra = {
                                        EpisodeDownload(
                                            task,
                                            downloaded,
                                            onDownload = { vm.podcastDownload(ep) },
                                            onRemove = { vm.podcastRemove(ep) },
                                        )
                                    },
                                ) {
                                    if (id == ep.id) vm.toggle() else vm.radioPlay(ep)
                                }
                                if (ep.description.isNotBlank()) {
                                    var open by remember { mutableStateOf(false) }
                                    Text(
                                        if (open) "Свернуть  ↑" else "Описание выпуска  ↓",
                                        Modifier.clickable { open = !open }
                                            .padding(start = 64.dp, bottom = 12.dp, top = 4.dp),
                                        fontSize = 13.sp,
                                        color = Ink,
                                    )
                                    if (open)
                                        Text(
                                            ep.description,
                                            Modifier.padding(10.dp),
                                            fontSize = 14.sp,
                                        )
                                }
                            }
                        }
                    }
            }
        }
    }
}

@Composable
private fun RadioHeading(label: String) {
    Text(
        label,
        Modifier.padding(top = 16.dp, bottom = 6.dp),
        fontSize = 21.sp,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun DayChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    action: () -> Unit,
) {
    Box(
        Modifier.clip(CircleShape)
            .background(if (selected) Red else Panel)
            .clickable(enabled = enabled, onClick = action)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color =
                if (selected) Color.White else Ink.copy(alpha = if (enabled) 1f else 0.35f),
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun RadioRow(
    title: String,
    subtitle: String,
    art: String?,
    pause: Boolean,
    busy: Boolean,
    favorite: (() -> Unit)? = null,
    liked: Boolean = false,
    extra: (@Composable () -> Unit)? = null,
    action: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = action)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(52.dp).clip(RoundedCornerShape(13.dp)).background(Color(0xff242424)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Radio, null, tint = Ink)
            if (art != null)
                AsyncImage(art, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
            )
            Text(
                subtitle,
                color = Ink,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        extra?.invoke()
        if (favorite != null) HeartButton(liked, favorite)
        Box(
            Modifier.size(40.dp).background(Red.copy(alpha = .14f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (busy)
                CircularProgressIndicator(Modifier.size(20.dp), color = Red, strokeWidth = 2.dp)
            else
                Icon(
                    if (pause) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    if (pause) "Пауза" else "Слушать",
                    tint = Red,
                )
        }
    }
}

@Composable
private fun EpisodeDownload(
    task: DownloadTask?,
    downloaded: Boolean,
    onDownload: () -> Unit,
    onRemove: () -> Unit,
) {
    val active = task != null && task.state !in setOf("Готово", "Ошибка")
    Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
        when {
            active ->
                CircularProgressIndicator(Modifier.size(18.dp), color = Red, strokeWidth = 2.dp)
            else ->
                IconButton(onClick = if (downloaded) onRemove else onDownload) {
                    Icon(
                        if (downloaded) Icons.Outlined.DownloadDone else Icons.Outlined.Download,
                        if (downloaded) "Удалить загрузку" else "Скачать выпуск",
                        tint = if (downloaded) Red else Ink,
                    )
                }
        }
    }
}

@Composable
private fun EpisodeControls(ep: Episode, p: Player, playing: Boolean, toggle: () -> Unit) {
    var time by remember(ep.id) { mutableStateOf(p.displayTime(ep.ms)) }
    var drag by remember(ep.id) { mutableStateOf<Float?>(null) }
    LaunchedEffect(ep.id, p) {
        while (isActive && p.currentMediaItem?.mediaId == ep.id) {
            time = p.displayTime(ep.ms)
            delay(250)
        }
    }
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(20.dp)).padding(14.dp)) {
        Text(ep.name, fontWeight = FontWeight.Bold)
        PlaybackScrubber(p, time, drag) { drag = it }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                clock(drag?.let { (it * time.duration).toLong() } ?: time.position),
                color = Ink,
                fontSize = 12.sp,
            )
            fun skip(ms: Long) {
                if (p.currentMediaItem?.mediaId == ep.id && time.duration > 0)
                    p.seekTo((p.currentPosition + ms).coerceIn(0L, time.duration - 1))
            }
            TextButton(onClick = { skip(-15000) }) { Text("−15", color = Color.White) }
            IconButton(onClick = toggle, modifier = Modifier.background(Red, CircleShape)) {
                Icon(
                    if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    "Пуск / пауза",
                )
            }
            TextButton(onClick = { skip(15000) }) { Text("+15", color = Color.White) }
            Text(
                if (time.duration > 0) clock(time.duration) else "—",
                color = Ink,
                fontSize = 12.sp,
            )
        }
    }
}
